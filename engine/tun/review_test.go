package tun

import (
	"net"
	"strings"
	"testing"
	"time"

	"github.com/xjasonlyu/tun2socks/v2/core/adapter"

	"github.com/nisar87/netmerge-android/engine/events"
	"github.com/nisar87/netmerge-android/engine/split"
)

// Tests for the beta.26 and beta.27 engine changes (PR #49, #50): home network addresses, IPv6 hiding with its
// 15 minutes, the DNS server choice, and the DNS fallback.

// Home and office network addresses (private, link-local) are local; public ones, the carriers' shared range
// (100.64/10, not a home network) and the VPN's own DNS addresses are not.
func TestLocalAddresses(t *testing.T) {
	for _, a := range []string{"192.168.1.1", "10.0.0.5", "172.16.3.4", "172.31.255.254", "169.254.10.1", "fe80::1", "fd12:3456::1", "fc00::5"} {
		if !local(net.ParseIP(a)) {
			t.Errorf("%s is not local", a)
		}
	}
	for _, a := range []string{"8.8.8.8", "1.1.1.1", "100.64.0.1", "172.32.0.1", "11.0.0.1", "2606:4700:4700::1111", "127.0.0.1", "::1", "224.0.0.251",
		VirtualDNS4.String(), VirtualDNS6.String()} {
		if local(net.ParseIP(a)) {
			t.Errorf("%s is local", a)
		}
	}
}

// ownPrivateIP: an address of this computer that counts as local (private), to connect to in the tests.
func ownPrivateIP(t *testing.T) net.IP {
	addrs, _ := net.InterfaceAddrs()
	for _, a := range addrs {
		if n, ok := a.(*net.IPNet); ok && n.IP.To4() != nil && local(n.IP) {
			return n.IP.To4()
		}
	}
	t.Skip("this computer has no private IPv4 address")
	return nil
}

// A connection to a home network address goes to Wi-Fi only, even when mobile data has by far the largest share,
// and is not tried on mobile data when Wi-Fi refuses it. Without Wi-Fi in the merge it goes by share.
func TestHomeNetworkAddressesGoToWifiOnly(t *testing.T) {
	ip := ownPrivateIP(t)
	e := &Engine{conns: map[net.Conn]int64{}}
	e.Split.SetNets([]split.Net{{Name: "wifi", Handle: 1, V4: true}, {Name: "mobile", Handle: 2, V4: true}})
	wrx, _, _ := e.Split.Counter("wifi")
	mrx, _, _ := e.Split.Counter("mobile")
	for i := 0; i < 25; i++ { // mobile 8 MB/s, Wi-Fi 2 MB/s: mobile gets most new connections
		wrx.Add(2_000_000)
		mrx.Add(8_000_000)
		e.Split.Tick(1)
	}
	l, err := net.Listen("tcp", net.JoinHostPort(ip.String(), "0"))
	if err != nil {
		t.Skip(err)
	}
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			c.Close()
		}
	}()
	port := l.Addr().(*net.TCPAddr).Port
	for i := 0; i < 20; i++ {
		c, n, err := e.dial("tcp", ip, port)
		if err != nil {
			t.Fatal(err)
		}
		if n.Name != "wifi" {
			t.Fatalf("a home network address went to %s", n.Name)
		}
		e.untrack(c)
		c.Close()
	}
	l.Close()
	// refused on Wi-Fi: not tried on mobile data
	events.Flush("x")
	events.Drain()
	for i := 0; i < 3; i++ {
		if _, _, err := e.dial("tcp", ip, port); err == nil {
			t.Fatal("dial worked on a closed port")
		}
	}
	events.Flush("connections that failed (last minute)")
	log := events.Drain()
	if strings.Contains(log, "tcp.mobile.") || !strings.Contains(log, "tcp.wifi.refused=3") {
		t.Fatalf("a home network address was tried on mobile data, or not on Wi-Fi: %q", log)
	}
	// public addresses still go by share (most to mobile)
	got := map[string]int{}
	for i := 0; i < 100; i++ {
		if n, ok := e.Split.Pick(false); ok {
			got[n.Name]++
		}
	}
	if got["mobile"] < 60 {
		t.Fatalf("shares %v, want most on mobile", got)
	}
	// without Wi-Fi in the merge a home address still has a way out
	e.Split.SetNets([]split.Net{{Name: "mobile", Handle: 2, V4: true}})
	l2, err := net.Listen("tcp", net.JoinHostPort(ip.String(), "0"))
	if err != nil {
		t.Skip(err)
	}
	defer l2.Close()
	go func() {
		c, err := l2.Accept()
		if err == nil {
			c.Close()
		}
	}()
	c, n, err := e.dial("tcp", ip, l2.Addr().(*net.TCPAddr).Port)
	if err != nil || n.Name != "mobile" {
		t.Fatalf("without Wi-Fi a home address got %v %v", n.Name, err)
	}
	e.untrack(c)
	c.Close()
}

// IPv6 stays hidden for keepHidingV6 after the last network without IPv6 left (also if Wi-Fi comes back with IPv6
// meanwhile), then it is shown again at the next change of networks. Never hidden when a network has no IPv4.
func TestHideV6KeepsHidingAfterAWifiBlip(t *testing.T) {
	e := &Engine{conns: map[net.Conn]int64{}}
	wifi4 := split.Net{Name: "wifi", Handle: 1, V4: true}
	wifi46 := split.Net{Name: "wifi", Handle: 3, V4: true, V6: true}
	mobile46 := split.Net{Name: "mobile", Handle: 2, V4: true, V6: true}
	e.SetNets([]split.Net{wifi4, mobile46})
	if !e.hideV6.Load() {
		t.Fatal("not hidden with Wi-Fi without IPv6")
	}
	e.SetNets([]split.Net{mobile46})
	if !e.hideV6.Load() {
		t.Fatal("shown again the moment Wi-Fi left")
	}
	e.SetNets([]split.Net{wifi46, mobile46})
	if !e.hideV6.Load() {
		t.Fatal("shown again within keepHidingV6 (Wi-Fi back with IPv6)")
	}
	e.hideMu.Lock()
	e.v4only = time.Now().Add(-keepHidingV6 - time.Second)
	e.hideMu.Unlock()
	events.Drain()
	e.SetNets([]split.Net{mobile46})
	if e.hideV6.Load() {
		t.Fatal("still hidden after keepHidingV6")
	}
	if log := events.Drain(); !strings.Contains(log, "IPv6 addresses shown to apps again") {
		t.Fatalf("not logged: %q", log)
	}
	// IPv6-only mobile data (no IPv4, no 464XLAT) next to Wi-Fi without IPv6: hiding would leave it nothing
	e2 := &Engine{conns: map[net.Conn]int64{}}
	e2.SetNets([]split.Net{wifi4, {Name: "mobile", Handle: 2, V6: true}})
	if e2.hideV6.Load() {
		t.Fatal("hidden while mobile data has IPv6 only")
	}
	// the same with 464XLAT (the app counts its IPv4 as IPv4): hidden, both take IPv4
	e3 := &Engine{conns: map[net.Conn]int64{}}
	e3.SetNets([]split.Net{wifi4, {Name: "mobile", Handle: 2, V4: true, V6: true}})
	if !e3.hideV6.Load() {
		t.Fatal("not hidden with 464XLAT mobile data next to Wi-Fi without IPv6")
	}
}

// The real DNS server: IPv4 servers in turn while a network takes IPv4, IPv6 servers when none does (IPv6-only
// mobile data without 464XLAT).
func TestUpstreamDNSChoice(t *testing.T) {
	in := func(ip net.IP, list []net.IP) bool {
		for _, l := range list {
			if l.Equal(ip) {
				return true
			}
		}
		return false
	}
	e := &Engine{conns: map[net.Conn]int64{}}
	e.Split.SetNets([]split.Net{{Name: "wifi", Handle: 1, V4: true}, {Name: "mobile", Handle: 2, V4: true, V6: true}})
	seen := map[string]bool{}
	for i := 0; i < 4; i++ {
		ip := e.upstream()
		if !in(ip, upstreamDNS) {
			t.Fatalf("%v with IPv4 networks", ip)
		}
		seen[ip.String()] = true
	}
	if len(seen) != 2 {
		t.Fatalf("servers not taken in turn: %v", seen)
	}
	e.Split.SetNets([]split.Net{{Name: "mobile", Handle: 2, V6: true}})
	for i := 0; i < 4; i++ {
		if ip := e.upstream(); !in(ip, upstreamDNS6) {
			t.Fatalf("%v with only an IPv6 network", ip)
		}
	}
	e.Split.SetNets(nil)
	if ip := e.upstream(); !in(ip, upstreamDNS) {
		t.Fatalf("%v with no network", ip)
	}
}

// fakeApp is the app's side of a DNS flow: what the engine writes to it.
type fakeApp struct {
	adapter.UDPConn // only Write is used
	got             chan []byte
}

func (a *fakeApp) Write(b []byte) (int, error) {
	a.got <- append([]byte(nil), b...)
	return len(b), nil
}

// A DNS question left unanswered is asked of the other server, on the other network first, and the answer reaches
// the app. (Needs port 53 on 127.0.0.2: skipped where that cannot be opened.)
func TestDNSFallbackAsksTheOtherServerOnTheOtherNetwork(t *testing.T) {
	pc, err := net.ListenPacket("udp", "127.0.0.2:53")
	if err != nil {
		t.Skip("port 53 cannot be opened here:", err)
	}
	defer pc.Close()
	go func() {
		b := make([]byte, 512)
		for {
			k, from, err := pc.ReadFrom(b)
			if err != nil {
				return
			}
			ans := append([]byte(nil), b[:k]...)
			if ans[0] == 0xee { // a big answer (more than the engine's DNS buffer)
				ans = append(ans, make([]byte, 9000)...)
			}
			ans[2] |= 0x80 // a response
			_, _ = pc.WriteTo(ans, from)
		}
	}()
	old := upstreamDNS
	upstreamDNS = []net.IP{net.IPv4(127, 0, 0, 1).To4(), net.IPv4(127, 0, 0, 2).To4()}
	defer func() { upstreamDNS = old }()
	e := &Engine{conns: map[net.Conn]int64{}}
	e.Split.SetNets([]split.Net{{Name: "wifi", Handle: 1, V4: true}, {Name: "mobile", Handle: 2, V4: true}})
	app := &fakeApp{got: make(chan []byte, 4)}
	q := []byte{0xab, 0xcd, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0, 1, 'x', 0, 0, 1, 0, 1}
	events.Flush("x")
	events.Drain()
	e.dnsFallback(app, q, upstreamDNS[0], "wifi")
	select {
	case a := <-app.got:
		if a[0] != 0xab || a[1] != 0xcd || a[2]&0x80 == 0 {
			t.Fatalf("answer %x", a)
		}
	default:
		t.Fatal("the app got no answer")
	}
	if e.Open() != 0 {
		t.Fatalf("%d connections left open", e.Open())
	}
	events.Flush("connections that failed (last minute)")
	log := events.Drain()
	if !strings.Contains(log, "dns.retried=1") || !strings.Contains(log, "dns.retried.answered.mobile=1") {
		t.Fatalf("not retried on the other network: %q", log)
	}
	// a real UDP answer bigger than the buffer (#53): what fits reaches the app, marked truncated (TC)
	big := append([]byte{0xee}, q[1:]...)
	e.dnsFallback(app, big, upstreamDNS[0], "wifi")
	select {
	case a := <-app.got:
		if len(a) != dnsBuf || a[2]&0x02 == 0 || a[0] != 0xee {
			t.Fatalf("big answer: %d bytes, flags %#x; want %d bytes with TC", len(a), a[2], dnsBuf)
		}
	default:
		t.Fatal("the app got no answer to the big question")
	}
}

// Reports, 30 December: Wi-Fi without IPv6 lost for a second with mobile data let go, so no network at all for 1-2 s.
// IPv6 was shown to apps in that gap, they kept IPv6 addresses, and then failed to reach them on Wi-Fi alone.
func TestHideV6NotShownWhileNoNetwork(t *testing.T) {
	e := &Engine{conns: map[net.Conn]int64{}}
	wifi4 := split.Net{Name: "wifi", Handle: 1, V4: true}
	e.SetNets([]split.Net{wifi4})
	if !e.hideV6.Load() {
		t.Fatal("not hidden with Wi-Fi without IPv6")
	}
	events.Drain()
	e.SetNets(nil) // the blip
	if !e.hideV6.Load() {
		t.Fatal("IPv6 shown to apps while there was no network")
	}
	e.SetNets([]split.Net{{Name: "mobile", Handle: 2, V4: true, V6: true}}) // mobile data comes up first
	if !e.hideV6.Load() {
		t.Fatal("IPv6 shown while Wi-Fi without IPv6 is likely back soon")
	}
	if log := events.Drain(); strings.Contains(log, "shown to apps again") {
		t.Fatalf("shown during the blip: %q", log)
	}
	e.SetNets([]split.Net{wifi4}) // Wi-Fi back
	if !e.hideV6.Load() {
		t.Fatal("not hidden with Wi-Fi without IPv6 back")
	}
}
