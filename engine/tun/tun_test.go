package tun

import (
	"net"
	"strings"
	"testing"

	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/waiter"

	"github.com/nisar87/netmerge-android/engine/events"
	"github.com/nisar87/netmerge-android/engine/split"
)

// Networks often change several times within a second (Wi-Fi lost, back, checked). A connection on a network that
// left is closed and counted once, however many changes follow before its relay ends.
func TestSetNetsClosesEachConnectionOnce(t *testing.T) {
	e := &Engine{conns: map[net.Conn]int64{}}
	wifi, wifiPeer := net.Pipe()
	defer wifiPeer.Close()
	mobile, mobilePeer := net.Pipe()
	defer mobilePeer.Close()
	defer mobile.Close()
	e.track(wifi, 1)
	e.track(mobile, 2)

	onlyMobile := []split.Net{{Name: "mobile", Handle: 2, V4: true}}
	for i := 0; i < 4; i++ {
		e.SetNets(onlyMobile)
	}
	e.SetNets([]split.Net{{Name: "wifi", Handle: 3, V4: true}, {Name: "mobile", Handle: 2, V4: true}})
	if got := e.Drops(); got != 1 {
		t.Fatalf("drops = %d, want 1 (the Wi-Fi connection, counted once)", got)
	}
	if got := e.Open(); got != 1 {
		t.Fatalf("open = %d, want 1 (the mobile connection)", got)
	}
	if _, err := wifi.Write([]byte("x")); err == nil {
		t.Fatal("the Wi-Fi connection was not closed")
	}
	e.untrack(wifi) // its relay ends later: nothing changes
	if got := e.Open(); got != 1 {
		t.Fatalf("open after the relay ended = %d, want 1", got)
	}
}

// The same networks told again (Android does that several times within a second) are logged once.
func TestSameNetworksAreLoggedOnce(t *testing.T) {
	e := &Engine{conns: map[net.Conn]int64{}}
	events.Drain()
	both := []split.Net{{Name: "wifi", Handle: 1, V4: true, V6: true}, {Name: "mobile", Handle: 2, V4: true}}
	for i := 0; i < 5; i++ {
		e.SetNets(both)
	}
	e.SetNets(both[1:])
	e.SetNets(both[1:])
	e.SetNets(both)
	log := events.Drain()
	if n := strings.Count(log, "networks now"); n != 3 {
		t.Fatalf("%d lines, want 3 (both, mobile, both):\n%s", n, log)
	}
}

// IPv6 lookups answered "no addresses" (a network without IPv6 in use) are intended: counted in the stats, never in
// the "connections that failed" line (reports had a dns.ipv6hidden line there every minute).
func TestHiddenIPv6IsNotAFailure(t *testing.T) {
	e := &Engine{conns: map[net.Conn]int64{}}
	events.Flush("x")
	events.Drain()
	q := func(qtype byte) []byte {
		b := []byte{0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0}
		b = append(b, 7, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 3, 'c', 'o', 'm', 0)
		return append(b, 0, qtype, 0, 1)
	}
	if _, ok := e.hideV6Answer(q(28)); ok {
		t.Fatal("answered while IPv6 is not hidden")
	}
	e.hideV6.Store(true)
	if _, ok := e.hideV6Answer(q(1)); ok {
		t.Fatal("an IPv4 (A) question was answered")
	}
	ans, ok := e.hideV6Answer(q(28))
	if !ok || len(ans) < 12 || ans[0] != 0x12 || ans[1] != 0x34 {
		t.Fatalf("AAAA not answered: %v %x", ok, ans)
	}
	if got := e.V6Hidden(); got != 1 {
		t.Fatalf("V6Hidden = %d, want 1", got)
	}
	events.Flush("connections that failed (last minute)")
	if log := events.Drain(); log != "" {
		t.Fatalf("logged as failed: %q", log)
	}
}

// A connection that fails on the network the splitter picked is tried on every other network before the app is told
// it failed, even when the picked network has by far the largest share (it used to ask the splitter again, which
// answered the same network: reports had "tcp.allfailed" with failures on one network only).
func TestFailedDialTriesEveryNetwork(t *testing.T) {
	e := &Engine{conns: map[net.Conn]int64{}}
	e.Split.SetNets([]split.Net{{Name: "wifi", Handle: 1, V4: true}, {Name: "mobile", Handle: 2, V4: true}})
	// a port nothing listens on: refused on every network (tests use the normal route for both)
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := l.Addr().(*net.TCPAddr).Port
	l.Close()
	events.Flush("x")
	events.Drain()
	for i := 0; i < 6; i++ {
		if _, _, err := e.dial("tcp", net.ParseIP("127.0.0.1"), port); err == nil {
			t.Fatal("dial worked")
		}
	}
	events.Flush("connections that failed (last minute)")
	log := events.Drain()
	for _, want := range []string{"tcp.wifi.refused=6", "tcp.mobile.refused=6", "tcp.allfailed=6"} {
		if !strings.Contains(log, want) {
			t.Fatalf("%s not in %q", want, log)
		}
	}
}

// Past maxDialing app connections waiting for their dial, a new one is refused at once and counted as "tcp.busy"
// (a report had about 5400 connections in a minute timing out on both networks, and the heap went to 391 MB); one
// that ends frees its place.
func TestDialingIsLimited(t *testing.T) {
	old := maxDialing
	maxDialing = 3
	defer func() { maxDialing = old }()
	e := &Engine{conns: map[net.Conn]int64{}}
	events.Flush("x")
	events.Drain()
	for i := 0; i < 3; i++ {
		if !e.startDial() {
			t.Fatalf("dial %d refused below the limit", i)
		}
	}
	if e.startDial() || e.startDial() {
		t.Fatal("dial allowed past the limit")
	}
	if e.Dialing() != 3 || e.Fails() != 2 {
		t.Fatalf("dialing %d, fails %d", e.Dialing(), e.Fails())
	}
	e.dialing.Add(-1)
	if !e.startDial() {
		t.Fatal("a freed place was not used")
	}
	events.Flush("connections that failed (last minute)")
	if log := events.Drain(); !strings.Contains(log, "tcp.busy=2") {
		t.Fatalf("tcp.busy=2 not in %q", log)
	}
}

// A DNS answer that fills the buffer may have been cut: it is marked truncated (TC), so the app asks again over TCP.
// A normal answer is passed on as it came.
func TestDNSAnswerThatFillsTheBufferIsMarkedTruncated(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	small := make([]byte, 300)
	go func() { _, _ = a.Write(small) }()
	buf := make([]byte, dnsBuf)
	k, err := readAnswer(b, buf)
	if err != nil || k != 300 || buf[2]&0x02 != 0 {
		t.Fatalf("small answer: k=%d err=%v flags=%#x, want 300 bytes without TC", k, err, buf[2])
	}
	big := make([]byte, dnsBuf+500)
	go func() { _, _ = a.Write(big) }()
	k, err = readAnswer(b, buf)
	if err != nil || k != dnsBuf || buf[2]&0x02 == 0 {
		t.Fatalf("big answer: k=%d err=%v flags=%#x, want a full buffer with TC", k, err, buf[2])
	}
}

// A connection whose dial ended after its network left (SetNets already closed that network's connections) is
// closed at once, not kept bound to a network that is gone.
func TestConnectionOpenedAfterItsNetworkLeftIsClosed(t *testing.T) {
	e := &Engine{conns: map[net.Conn]int64{}}
	e.SetNets([]split.Net{{Name: "wifi", Handle: 1, V4: true}, {Name: "mobile", Handle: 2, V4: true}})
	e.SetNets([]split.Net{{Name: "mobile", Handle: 2, V4: true}}) // Wi-Fi left while a dial on it was under way
	late, latePeer := net.Pipe()
	defer latePeer.Close()
	if e.track(late, 1) {
		t.Fatal("a connection on the network that left was taken")
	}
	if _, err := late.Write([]byte("x")); err == nil {
		t.Fatal("the connection on the network that left was not closed")
	}
	ok, okPeer := net.Pipe()
	defer okPeer.Close()
	defer ok.Close()
	if !e.track(ok, 2) || e.Open() != 1 {
		t.Fatalf("a connection on mobile data was not taken (open %d)", e.Open())
	}
}

// appConn is shaped like tun2socks' tcpConn (a *gonet.TCPConn embedded, and the endpoint's ID).
type appConn struct {
	*gonet.TCPConn
	id int
}

// An app's connection whose outgoing side failed is reset: resetApp finds the gVisor endpoint inside tun2socks'
// connection type and asks for a reset on close (SO_LINGER 0). Anything else is closed normally.
func TestResetAppFindsTheEndpoint(t *testing.T) {
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol},
	})
	defer s.Destroy()
	var wq waiter.Queue
	ep, err := s.NewEndpoint(tcp.ProtocolNumber, ipv4.ProtocolNumber, &wq)
	if err != nil {
		t.Fatal(err)
	}
	c := &appConn{TCPConn: gonet.NewTCPConn(&wq, ep), id: 1}
	if got := endpointOf(c); got != ep {
		t.Fatalf("endpoint not found inside the connection: %v", got)
	}
	if got := endpointOf(c.TCPConn); got != ep {
		t.Fatalf("endpoint not found in a gonet connection: %v", got)
	}
	resetApp(c)
	if l := ep.SocketOptions().GetLinger(); !l.Enabled || l.Timeout != 0 {
		t.Fatalf("linger %+v, want enabled with no timeout (a reset)", l)
	}
	p, q := net.Pipe()
	defer q.Close()
	if endpointOf(p) != nil {
		t.Fatal("a pipe has no endpoint")
	}
	resetApp(p) // closed normally
	if _, err := p.Write([]byte("x")); err == nil {
		t.Fatal("the pipe was not closed")
	}
}
