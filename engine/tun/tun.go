// Package tun takes the phone's traffic from the VPN, and sends every connection out on the network the splitter
// picks, bound to that network.
package tun

import (
	"errors"
	"io"
	"log"
	"net"
	"os"
	"reflect"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
	"unsafe"

	"github.com/xjasonlyu/tun2socks/v2/core"
	"github.com/xjasonlyu/tun2socks/v2/core/adapter"
	"github.com/xjasonlyu/tun2socks/v2/core/device/fdbased"
	"github.com/xjasonlyu/tun2socks/v2/core/option"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/stack"

	"github.com/nisar87/netmerge-android/engine/dnsblock"
	"github.com/nisar87/netmerge-android/engine/events"
	"github.com/nisar87/netmerge-android/engine/split"
)

// The VPN's own DNS server addresses (what Android gives apps as their DNS). They exist only inside the engine:
// questions to them are answered by the block list or sent on to a real DNS server. Being inside the VPN, they do
// not answer encrypted DNS (port 853), so Android's "Private DNS: automatic" falls back to plain DNS, which the
// block list can see.
var (
	VirtualDNS4 = net.IPv4(10, 111, 0, 53).To4()
	VirtualDNS6 = net.ParseIP("fd6e:6d65:7267::53")
	upstreamDNS = []net.IP{net.IPv4(1, 1, 1, 1).To4(), net.IPv4(8, 8, 8, 8).To4()}
	// upstreamDNS6: the same servers on IPv6, for when no network takes IPv4 (a mobile network with IPv6 alone and
	// no 464XLAT: IPv4 questions would have nowhere to go)
	upstreamDNS6 = []net.IP{net.ParseIP("2606:4700:4700::1111"), net.ParseIP("2001:4860:4860::8888")}
)

// keepHidingV6: how long IPv6 stays hidden after the last network without IPv6 left. Wi-Fi is often lost and back a
// second later; showing IPv6 again for that second sent the apps' new connections, which keep IPv6 addresses for
// minutes, to mobile data alone.
const keepHidingV6 = 15 * time.Minute

// local: an address of a home or office network (private, link-local), reached only through Wi-Fi.
func local(ip net.IP) bool {
	return (ip.IsPrivate() || ip.IsLinkLocalUnicast()) && !isVirtualDNS(ip)
}

func isVirtualDNS(ip net.IP) bool { return ip.Equal(VirtualDNS4) || ip.Equal(VirtualDNS6) }

// Engine is one running VPN.
type Engine struct {
	Split split.Splitter
	stack *stack.Stack
	dev   interface{ Close() }
	stop  chan struct{}
	fd    int // the VPN's file descriptor (see closeTun)
	once  sync.Once
	fails atomic.Int64

	// Block answers DNS questions for blocked names (ads, trackers); always set, off until switched on.
	Block *dnsblock.Blocker
	dnsN  atomic.Uint32 // which upstream DNS server next

	connMu sync.Mutex
	conns  map[net.Conn]int64 // open outgoing connections and the network handle each is bound to
	// live: the handles of the networks in use now (under connMu; nil: not told yet, every handle is taken). A dial
	// that began on a network just before it left ends after SetNets closed that network's connections: without this
	// its connection was kept, bound to a network that is gone, and the app waited on it.
	live  map[int64]bool
	drops atomic.Int64
	// hideV6: a network without IPv6 is in use (often Wi-Fi), so apps are told names have no IPv6 addresses. A
	// connection to an IPv6 address can only go to a network with IPv6: with mobile data the only one, most of
	// the traffic (big sites are on IPv6) went to mobile data next to faster Wi-Fi (seen on a Galaxy S26 Ultra:
	// 1139 connections on mobile, 121 on Wi-Fi, while the splitter gave each about half).
	hideV6 atomic.Bool
	v4only time.Time // when a network without IPv6 was last in use (under hideMu)
	hideMu sync.Mutex
	// v6hidden: IPv6 lookups answered "no addresses" while hideV6 is on. Counted here, not with the connections
	// that failed: it is intended, and once a minute it filled the "connections that failed" line in reports.
	v6hidden atomic.Int64
	began    time.Time
	// dialing: app TCP connections waiting for their outgoing connection (see startDial)
	dialing atomic.Int32
	// netsSaid: the networks last written to the log; Android often tells the same networks several times within a
	// second, and each was logged (five identical "networks now" lines in a row in reports)
	netsSaid string
}

// Start runs the engine on the VPN's file descriptor.
func Start(fd int, mtu int, nets []split.Net) (*Engine, error) {
	return StartWith(fd, mtu, nets, dnsblock.New())
}

// StartWith is Start with a block list that outlives one engine (the list is loaded once, not at every start).
func StartWith(fd int, mtu int, nets []split.Net, block *dnsblock.Blocker) (*Engine, error) {
	e := &Engine{stop: make(chan struct{}), conns: map[net.Conn]int64{}, Block: block, fd: fd, began: time.Now()}
	e.Split.Note = func(s string) { events.Addf("splitter %s", s) }
	e.Split.SetNets(nets)
	e.setHideV6(nets)
	e.netsSaid = describe(nets)
	e.live = handles(nets)
	dev, err := fdbased.Open(strconv.Itoa(fd), uint32(mtu), 0)
	if err != nil {
		events.Addf("engine: the VPN device could not be opened: %v", err)
		return nil, err
	}
	st, err := core.CreateStack(&core.Config{LinkEndpoint: dev, TransportHandler: e, Options: []option.Option{
		// What an app sends (uploads) waits in the engine's own TCP stack until it goes out. 1 MB per connection
		// (the default) let an app "send" many MB in the first second while nothing had left the phone yet: a
		// speed test showed a big false spike. 256 KB is still plenty on the phone's own (fast) path to the engine.
		option.WithTCPReceiveBufferSize(appSendBuffer),
	}})
	if err != nil {
		events.Addf("engine: the network stack could not be made: %v", err)
		dev.Close()
		return nil, err
	}
	e.stack, e.dev = st, dev
	events.Addf("engine: up, mtu %d, networks %s", mtu, describe(nets))
	go e.learn()
	return e, nil
}

// Stop ends the engine and closes the VPN.
func (e *Engine) Stop() {
	e.once.Do(func() {
		events.Flush("connections that failed (last minute)")
		events.Addf("engine: down after %s; %d connections were open, %d failed, %d closed when their network left",
			events.Since(e.began), e.Open(), e.fails.Load(), e.drops.Load())
		close(e.stop)
		if e.stack != nil {
			// Destroy, not only Close: it also removes the NIC, which stops the reader that waits on the VPN's file
			// descriptor. A reader left waiting keeps the VPN open after the descriptor is closed (the kernel keeps
			// the file while a poll waits on it).
			e.stack.Destroy()
		}
		if e.dev != nil {
			e.dev.Close()
		}
		closeTun(e.fd)
	})
}

// closeTun closes the VPN's file descriptor if it is still open. The device's Close leaves it open, and Android keeps
// the VPN up for as long as it is open: when the app paused merging (battery) but stayed running, every app's traffic
// went into a VPN that no engine read any more (seen on the emulator: the VPN was still up 20 s later). The number is
// closed only while it still is the tun device (/dev/net/tun, char 10:200), never a file that reused the number.
func closeTun(fd int) {
	var st syscall.Stat_t
	if fd < 0 || syscall.Fstat(fd, &st) != nil {
		return
	}
	if st.Mode&syscall.S_IFMT == syscall.S_IFCHR && uint64(st.Rdev) == 10<<8|200 {
		syscall.Close(fd)
	}
}

// SetNets updates the networks. Connections on a network that left (or came back as a new network, with a new
// handle) are closed at once: their packets can no longer go anywhere, and without this an app waits a minute or more
// for a dead connection before it opens a new one (which then goes to a network that works).
func (e *Engine) SetNets(nets []split.Net) {
	defer e.recoverPanic("networks")
	e.Split.SetNets(nets)
	e.setHideV6(nets)
	live := handles(nets)
	e.connMu.Lock()
	e.live = live
	var dead []net.Conn
	for c, h := range e.conns {
		if !live[h] {
			dead = append(dead, c)
			// forgotten at once, not when its relay ends: networks often change several times within a second
			// (Wi-Fi lost, back, checked), and each change closed and counted the same connections again (seen in
			// a report: "5 connections closed" six times and 38 drops for about 13 connections)
			delete(e.conns, c)
		}
	}
	d := describe(nets)
	same := d == e.netsSaid
	e.netsSaid = d
	e.connMu.Unlock()
	for _, c := range dead {
		_ = c.Close()
	}
	e.drops.Add(int64(len(dead)))
	if same && len(dead) == 0 {
		return
	}
	events.Addf("engine: networks now %s; %d connections closed (their network left)", d, len(dead))
}

func handles(nets []split.Net) map[int64]bool {
	live := map[int64]bool{}
	for _, n := range nets {
		live[n.Handle] = true
	}
	return live
}

// setHideV6 hides IPv6 addresses from apps while any network in use has IPv4 but no IPv6: then every connection is
// to an IPv4 address and can go to any network, by the splitter's shares.
func (e *Engine) setHideV6(nets []split.Net) {
	if len(nets) == 0 {
		// no network for a moment (Wi-Fi lost, mobile data not up yet): nothing to decide. Showing IPv6 again for
		// those 1-2 s let apps keep IPv6 addresses they then could not reach on Wi-Fi alone (reports, 30 December:
		// every Wi-Fi blip, then many connections failing with no IPv6 network)
		return
	}
	// only when every network takes IPv4 (a mobile network with IPv6 alone would then get nothing)
	hide, allV4 := false, true
	for _, n := range nets {
		if n.V4 && !n.V6 {
			hide = true
		}
		if !n.V4 {
			allV4 = false
		}
	}
	e.hideMu.Lock() // the whole decision: SetNets and the once-a-second check (learn) both call this
	defer e.hideMu.Unlock()
	why := "a network without IPv6 is in use"
	if hide {
		e.v4only = time.Now()
	} else if !e.v4only.IsZero() && time.Since(e.v4only) < keepHidingV6 {
		hide = true // the network without IPv6 left a moment ago: it is likely back soon (see keepHidingV6)
		why = "a network without IPv6 left lately"
	}
	hide = hide && allV4
	if e.hideV6.Swap(hide) != hide {
		if hide {
			events.Addf("dns: IPv6 addresses hidden from apps (%s: %s), so every connection can use any network", why, describe(nets))
		} else {
			events.Addf("dns: IPv6 addresses shown to apps again (%s)", describe(nets))
		}
	}
}

// describe: "wifi(v4,v6) mobile(v4)" (no addresses).
func describe(nets []split.Net) string {
	if len(nets) == 0 {
		return "none"
	}
	var b strings.Builder
	for i, n := range nets {
		if i > 0 {
			b.WriteByte(' ')
		}
		b.WriteString(n.Name + "(")
		var k []string
		if n.V4 {
			k = append(k, "v4")
		}
		if n.V6 {
			k = append(k, "v6")
		}
		b.WriteString(strings.Join(k, ",") + ")")
	}
	return b.String()
}

// reason: a failed connection's cause in a word, for the counts in the log.
func reason(err error) string {
	var ne net.Error
	switch {
	case err == nil:
		return "none"
	case errors.As(err, &ne) && ne.Timeout():
		return "timeout"
	case errors.Is(err, syscall.ECONNREFUSED):
		return "refused"
	case errors.Is(err, syscall.ENETUNREACH):
		return "netunreachable"
	case errors.Is(err, syscall.EHOSTUNREACH):
		return "hostunreachable"
	case errors.Is(err, syscall.EACCES), errors.Is(err, syscall.EPERM):
		return "notallowed"
	case errors.Is(err, os.ErrDeadlineExceeded):
		return "timeout"
	case strings.Contains(err.Error(), "bind"):
		return "bind"
	}
	return "other"
}

// recoverPanic keeps a mistake in one connection from ending the whole app (a Go panic would), and logs it.
func (e *Engine) recoverPanic(where string) {
	if r := recover(); r != nil {
		st := string(debug.Stack())
		if len(st) > 3000 {
			st = st[:3000]
		}
		events.Addf("engine: PANIC in %s: %v | %s", where, r, strings.ReplaceAll(st, "\n", " | "))
	}
}

// Open: outgoing connections open now.
func (e *Engine) Open() int {
	e.connMu.Lock()
	defer e.connMu.Unlock()
	return len(e.conns)
}

// Drops: connections closed because their network left.
func (e *Engine) Drops() int64 { return e.drops.Load() }

// track adds an outgoing connection; false (and the connection closed) when its network left while it was being
// opened (see Engine.live).
func (e *Engine) track(c net.Conn, handle int64) bool {
	e.connMu.Lock()
	ok := e.live == nil || e.live[handle]
	if ok {
		e.conns[c] = handle
	}
	e.connMu.Unlock()
	if !ok {
		_ = c.Close()
	}
	return ok
}

func (e *Engine) untrack(c net.Conn) {
	e.connMu.Lock()
	delete(e.conns, c)
	e.connMu.Unlock()
}

// Fails: connections that could not be opened on any network.
func (e *Engine) Fails() int64 { return e.fails.Load() }

// V6Hidden returns how many IPv6 lookups were answered "no addresses" because a network without IPv6 is in use.
func (e *Engine) V6Hidden() int64 { return e.v6hidden.Load() }

func (e *Engine) learn() {
	defer e.recoverPanic("learn")
	t := time.NewTicker(time.Second)
	defer t.Stop()
	last := time.Now()
	n := 0
	for {
		select {
		case <-e.stop:
			return
		case now := <-t.C:
			e.Split.Tick(now.Sub(last).Seconds())
			last = now
			if e.hideV6.Load() {
				// kept hidden after a network without IPv6 left: shown again once keepHidingV6 has passed, also
				// when the networks do not change again (before, it stayed hidden until the next change)
				e.setHideV6(e.Split.Nets())
			}
			if n++; n%60 == 0 {
				events.Flush("connections that failed (last minute)")
			}
		}
	}
}

func dest(id stack.TransportEndpointID) (net.IP, int) {
	return net.IP(id.LocalAddress.AsSlice()), int(id.LocalPort)
}

// dial opens a connection to the destination on the network the splitter picks; if that fails, on each of the
// others in turn (best first). (It used to ask the splitter again up to 4 times: with one network at a large share it
// answered the same network each time, so a failure there never tried the other one; in reports most minutes with
// "tcp.allfailed" had failures on one network only.)
func (e *Engine) dial(proto string, ip net.IP, port int) (net.Conn, split.Net, error) {
	v6 := ip.To4() == nil
	addr := net.JoinHostPort(ip.String(), strconv.Itoa(port))
	var order []split.Net
	if local(ip) {
		// the home network (a printer, a TV, the router's page): only Wi-Fi reaches it. Sent by share, about half of
		// these went to mobile data, where the address is someone else's or nobody's, and failed after 5 s.
		for _, r := range e.Split.Ranked(v6) {
			if r.Name == "wifi" {
				order = append(order, r)
			}
		}
	}
	if len(order) == 0 {
		if n, ok := e.Split.Pick(v6); ok {
			order = append(order, n)
			for _, r := range e.Split.Ranked(v6) {
				if r.Name != n.Name {
					order = append(order, r)
				}
			}
		}
	}
	var lastErr error
	var failedOn []string // networks where this connection failed for the network's sake (see Splitter.Failed)
	for _, n := range order {
		// 5 s: a working network answers far sooner; a network that is going away should not hold the app long,
		// the next try goes to another network.
		d := net.Dialer{Timeout: 5 * time.Second, Control: control(proto, n.Handle)}
		t0 := time.Now()
		c, err := d.Dial(proto, addr)
		if err == nil && !e.track(c, n.Handle) {
			events.Count(proto + "." + n.Name + ".left")
			lastErr = errNetworkLeft
			continue
		}
		if err == nil {
			if proto == "tcp" {
				e.Split.Answered(n.Name, time.Since(t0))
				// counted only now that another network reached the address: when every network fails, the
				// address (a server that is down) is at fault, not the networks
				for _, f := range failedOn {
					e.Split.Failed(f)
				}
			}
			return c, n, nil
		}
		if r := reason(err); r != "refused" { // refused: the server answered, the network works
			failedOn = append(failedOn, n.Name)
		}
		// (a failed connection is not counted as a slow answer: right after a network comes back its first few fail,
		// and counting them cut a working network to a trickle for good; the next try goes to another network
		// anyway. Splitter.Failed is different: it needs several failures, and they fade within a minute or so.)
		events.Count(proto + "." + n.Name + "." + reason(err))
		lastErr = err
	}
	e.fails.Add(1)
	if len(order) == 0 {
		events.Count(proto + ".nonetwork" + map[bool]string{true: "6", false: "4"}[v6])
	} else {
		events.Count(proto + ".allfailed")
	}
	if lastErr == nil {
		lastErr = errNoNetwork
	}
	return nil, split.Net{}, lastErr
}

var errNoNetwork = &net.AddrError{Err: "no network can reach this address"}

var errNetworkLeft = errors.New("the network left while the connection was opened")

// dialRanked opens a connection on the best network (Splitter.Ranked), or the next if that fails.
func (e *Engine) dialRanked(proto string, ip net.IP, port int) (net.Conn, split.Net, error) {
	addr := net.JoinHostPort(ip.String(), strconv.Itoa(port))
	var lastErr error = errNoNetwork
	for _, n := range e.Split.Ranked(ip.To4() == nil) {
		d := net.Dialer{Timeout: 5 * time.Second, Control: control(proto, n.Handle)}
		c, err := d.Dial(proto, addr)
		if err == nil && !e.track(c, n.Handle) {
			events.Count("dns." + n.Name + ".left")
			lastErr = errNetworkLeft
			continue
		}
		if err == nil {
			return c, n, nil
		}
		events.Count("dns." + n.Name + "." + reason(err))
		lastErr = err
	}
	e.fails.Add(1)
	events.Count("dns.allfailed")
	return nil, split.Net{}, lastErr
}

// maxDialing: how many app TCP connections may wait for their outgoing connection at once. The engine's stack has
// already accepted each (the app thinks it is connected and starts sending into its 256 KB buffer), so every waiting
// one holds memory until its dial ends, up to 5 s per network. In a report an app opened about 5400 connections in
// a minute that timed out on both networks: 686 goroutines and the heap went from 29 MB to 391 MB, and the user
// stopped NetMerge a minute later. Normal use has a few dozen at most (a dial takes well under a second).
var maxDialing int32 = 256

// startDial says whether an app's TCP connection may dial now; past maxDialing it is closed at once (counted as
// "tcp.busy"), and the app tries again later. The caller lowers e.dialing when its dial ends.
func (e *Engine) startDial() bool {
	if e.dialing.Add(1) > maxDialing {
		e.dialing.Add(-1)
		e.fails.Add(1)
		events.Count("tcp.busy")
		return false
	}
	return true
}

// Dialing: app TCP connections waiting for their outgoing connection now.
func (e *Engine) Dialing() int32 { return e.dialing.Load() }

// HandleTCP and HandleUDP are called from the stack's packet loop: they must return at once.
func (e *Engine) HandleTCP(c adapter.TCPConn) { go e.relayTCP(c) }

// HandleUDP: see HandleTCP.
func (e *Engine) HandleUDP(c adapter.UDPConn) { go e.relayUDP(c) }

// relayTCP relays one TCP connection of an app.
func (e *Engine) relayTCP(c adapter.TCPConn) {
	defer e.recoverPanic("tcp")
	defer c.Close()
	ip, port := dest(c.ID())
	if isVirtualDNS(ip) {
		if port != 53 {
			return // encrypted DNS (853) is refused: Android then uses plain DNS, which can be filtered
		}
		ip = e.upstream()
	}
	if !e.startDial() {
		return
	}
	out, n, err := e.dial("tcp", ip, port)
	e.dialing.Add(-1)
	if err != nil {
		return
	}
	defer func() { e.untrack(out); out.Close() }()
	rx, tx, active := e.Split.Counter(n.Name)
	active.Add(1)
	defer active.Add(-1)
	flow := e.Split.Flow(n.Name) // tells the splitter whether this connection wants data now
	defer e.Split.Done(flow)
	done := make(chan struct{}, 2)
	go func() { copyCount(out, c, tx, nil); closeWrite(out); done <- struct{}{} }()
	go func() {
		if err := copyCount(c, out, rx, flow); err != nil {
			// the outgoing connection failed (its network left and SetNets closed it, the server reset it, a
			// timeout): the app gets a reset, not a normal end. With a normal end (FIN) a cut download could look
			// complete, and the app's side stayed half open until the app itself closed it.
			resetApp(c)
		} else {
			closeWrite(c)
		}
		done <- struct{}{}
	}()
	<-done
	<-done
}

// resetApp closes an app's TCP connection with a reset (RST): SO_LINGER with a zero timeout on the engine's own
// socket, then Close. The endpoint is not reachable through tun2socks' connection type, so it is found by
// reflection; should that ever fail (a newer tun2socks), the connection is closed normally.
func resetApp(c net.Conn) {
	if ep := endpointOf(c); ep != nil {
		ep.SocketOptions().SetLinger(tcpip.LingerOption{Enabled: true, Timeout: 0})
	}
	_ = c.Close()
}

// endpointOf finds the gVisor endpoint of an app's TCP connection: a *gonet.TCPConn, or a struct that embeds one
// (tun2socks' tcpConn). nil when it cannot be found.
func endpointOf(c net.Conn) (ep tcpip.Endpoint) {
	defer func() {
		if recover() != nil {
			ep = nil
		}
	}()
	g, ok := c.(*gonet.TCPConn)
	if !ok {
		v := reflect.ValueOf(c)
		if v.Kind() != reflect.Pointer || v.IsNil() || v.Elem().Kind() != reflect.Struct {
			return nil
		}
		f := v.Elem().FieldByName("TCPConn")
		if !f.IsValid() || !f.CanInterface() {
			return nil
		}
		if g, ok = f.Interface().(*gonet.TCPConn); !ok || g == nil {
			return nil
		}
	}
	f := reflect.ValueOf(g).Elem().FieldByName("ep")
	if !f.IsValid() || f.Type() != reflect.TypeOf((*tcpip.Endpoint)(nil)).Elem() {
		return nil
	}
	return *(*tcpip.Endpoint)(unsafe.Pointer(f.UnsafeAddr()))
}

// hideV6Answer answers an IPv6 (AAAA) question with "no addresses" while a network without IPv6 is in use, and
// counts it (in the stats, not with the connections that failed).
func (e *Engine) hideV6Answer(q []byte) ([]byte, bool) {
	if !e.hideV6.Load() {
		return nil, false
	}
	ans, ok := dnsblock.Empty(q, 28)
	if ok {
		e.v6hidden.Add(1)
	}
	return ans, ok
}

// upstream: the real DNS server for the next question to the VPN's own DNS address (taking turns).
func (e *Engine) upstream() net.IP {
	list := upstreamDNS
	if len(e.Split.Ranked(false)) == 0 && len(e.Split.Ranked(true)) > 0 {
		list = upstreamDNS6
	}
	return list[int(e.dnsN.Add(1))%len(list)]
}

// relayDNS handles one app's DNS flow: questions for blocked names are answered here; the rest go to the DNS
// server (the real one when the app asked the VPN's own address).
func (e *Engine) relayDNS(c adapter.UDPConn, ip net.IP) {
	defer e.recoverPanic("dns")
	defer c.Close()
	virtual := isVirtualDNS(ip)
	if virtual {
		ip = e.upstream()
	}
	const idle = 10 * time.Second
	var out net.Conn
	var outNet string
	var tx *atomic.Int64
	var answers atomic.Int64 // answers from the server, to tell a question left unanswered (see dnsFallback)
	done := make(chan struct{})
	defer func() {
		if out != nil {
			out.Close()
			<-done
			e.untrack(out)
		}
	}()
	buf := make([]byte, dnsBuf)
	for {
		_ = c.SetReadDeadline(time.Now().Add(idle))
		k, err := c.Read(buf)
		if err != nil {
			return
		}
		if ans, ok := e.Block.Answer(buf[:k]); ok {
			if _, err := c.Write(ans); err != nil {
				return
			}
			continue
		}
		if ans, ok := e.hideV6Answer(buf[:k]); ok {
			if _, err := c.Write(ans); err != nil {
				return
			}
			continue
		}
		if out == nil {
			// DNS goes on the best network (quick to answer), never by share: every page waits for its lookups
			o, n, err := e.dialRanked("udp", ip, 53)
			if err != nil {
				return
			}
			out, outNet = o, n.Name
			rx, t, active := e.Split.Counter(n.Name)
			tx = t
			active.Add(1)
			go func() {
				defer close(done)
				defer active.Add(-1)
				b := make([]byte, dnsBuf)
				for {
					_ = out.SetReadDeadline(time.Now().Add(idle))
					k, err := readAnswer(out, b)
					if err != nil {
						break
					}
					answers.Add(1)
					if _, err := c.Write(b[:k]); err != nil {
						break
					}
					rx.Add(int64(k))
				}
				c.Close() // the server went quiet: end the flow (the app asks again on a new one)
			}()
		}
		if _, err := out.Write(buf[:k]); err != nil {
			return
		}
		tx.Add(int64(k))
		if virtual {
			// no answer soon: ask the other server on another network once (a DNS server or a network that stops
			// answering otherwise left every page waiting until the app gave up, 5 s or more)
			q, before, first := append([]byte(nil), buf[:k]...), answers.Load(), ip
			time.AfterFunc(dnsWait, func() {
				if answers.Load() == before {
					e.dnsFallback(c, q, first, outNet)
				}
			})
		}
	}
}

// dnsBuf: the buffer for one DNS message (question or answer) over UDP. It was 64 KB, twice per DNS flow and once
// more per retried question: with Android's resolver opening a new flow for almost every lookup, a busy page held
// several MB in DNS buffers alone. Answers over UDP are as big as the asking app's EDNS size allows, and 1.1.1.1 and
// 8.8.8.8 answer at most 1232 to 1400 bytes over UDP (bigger ones come with the TC bit, asking for TCP); 8 KB leaves
// plenty of room. An answer that still fills the buffer is marked truncated (see readAnswer), never cut silently.
const dnsBuf = 8 << 10

// readAnswer reads one DNS answer into b. An answer that fills b may have been cut (a UDP read drops what does not
// fit): it gets the TC (truncated) bit, as a DNS server sets it on an answer too big for UDP, and the app's resolver
// asks again over TCP, which is relayed whole.
func readAnswer(c net.Conn, b []byte) (int, error) {
	k, err := c.Read(b)
	if err == nil && k == len(b) && k > 2 {
		b[2] |= 0x02
	}
	return k, err
}

// dnsWait: how long a DNS question waits for its answer before it is asked again elsewhere. Answers come in well
// under 100 ms on a working network.
const dnsWait = 1500 * time.Millisecond

// dnsFallback asks a DNS question again, of the other server and on another network than the first try when there
// is one, and gives the app the answer (the app takes the first answer it gets and ignores a second).
func (e *Engine) dnsFallback(c adapter.UDPConn, q []byte, first net.IP, firstNet string) {
	defer e.recoverPanic("dns")
	list := upstreamDNS
	if first.To4() == nil {
		list = upstreamDNS6
	}
	server := list[0]
	if server.Equal(first) {
		server = list[1]
	}
	nets := e.Split.Ranked(server.To4() == nil)
	for i, n := range nets { // another network first
		if n.Name == firstNet && i < len(nets)-1 {
			nets = append(append(nets[:i:i], nets[i+1:]...), n)
			break
		}
	}
	events.Count("dns.retried")
	addr := net.JoinHostPort(server.String(), "53")
	for _, n := range nets {
		d := net.Dialer{Timeout: 2 * time.Second, Control: control("udp", n.Handle)}
		out, err := d.Dial("udp", addr)
		if err != nil || !e.track(out, n.Handle) {
			continue
		}
		ok := func() bool {
			defer func() { e.untrack(out); out.Close() }()
			if _, err := out.Write(q); err != nil {
				return false
			}
			_ = out.SetReadDeadline(time.Now().Add(3 * time.Second))
			b := make([]byte, dnsBuf)
			k, err := readAnswer(out, b)
			if err != nil {
				return false
			}
			_, _ = c.Write(b[:k])
			return true
		}()
		if ok {
			events.Count("dns.retried.answered." + n.Name)
			return
		}
	}
}

// relayUDP relays one UDP flow (DNS, QUIC, calls) on one network for its whole life.
func (e *Engine) relayUDP(c adapter.UDPConn) {
	defer e.recoverPanic("udp")
	ip, port := dest(c.ID())
	if port == 53 {
		e.relayDNS(c, ip)
		return
	}
	defer c.Close()
	out, n, err := e.dial("udp", ip, port)
	if err != nil {
		return
	}
	defer func() { e.untrack(out); out.Close() }()
	rx, tx, active := e.Split.Counter(n.Name)
	active.Add(1)
	defer active.Add(-1)
	flow := e.Split.Flow(n.Name)
	defer e.Split.Done(flow)
	idle := 60 * time.Second
	done := make(chan struct{}, 2)
	go func() { copyPackets(out, c, tx, idle, nil); done <- struct{}{} }()
	go func() { copyPackets(c, out, rx, idle, flow); done <- struct{}{} }()
	<-done
	c.Close()
	out.Close()
	<-done
}

// copyCount copies src to dst until either ends. It returns src's error when src failed (not a normal end, and not
// dst failing: that is the other direction's to tell).
func copyCount(dst io.Writer, src io.Reader, n *atomic.Int64, flow *split.Flow) error {
	buf := make([]byte, 32<<10)
	for {
		k, err := src.Read(buf)
		if k > 0 {
			if _, werr := dst.Write(buf[:k]); werr != nil {
				return nil
			}
			n.Add(int64(k))
			flow.Got()
		}
		if err == io.EOF {
			return nil
		}
		if err != nil {
			return err
		}
	}
}

func copyPackets(dst net.Conn, src net.Conn, n *atomic.Int64, idle time.Duration, flow *split.Flow) {
	buf := make([]byte, 64<<10)
	for {
		_ = src.SetReadDeadline(time.Now().Add(idle))
		k, err := src.Read(buf)
		if err != nil {
			return
		}
		if _, err := dst.Write(buf[:k]); err != nil {
			return
		}
		n.Add(int64(k))
		flow.Got()
	}
}

func closeWrite(c net.Conn) {
	if cw, ok := c.(interface{ CloseWrite() error }); ok {
		_ = cw.CloseWrite()
	} else {
		_ = c.Close()
	}
}

func init() { log.SetFlags(0) }

// appSendBuffer: how much of an app's upload the engine's stack holds per connection (see Start).
const appSendBuffer = 256 << 10

// notSentLowat: the most that may wait unsent in a socket's own buffer. Without it Android lets several MB wait
// per connection, and an app's upload looks done long before it has left the phone (TCP_NOTSENT_LOWAT keeps what
// is already on its way unlimited, so speed does not suffer).
const notSentLowat = 128 << 10

// control prepares each outgoing socket: bound to its network, and for TCP a limit on unsent data.
func control(proto string, handle int64) func(network, address string, c syscall.RawConn) error {
	bind := bindToNetwork(handle)
	return func(network, address string, c syscall.RawConn) error {
		if bind != nil {
			if err := bind(network, address, c); err != nil {
				return err
			}
		}
		if proto == "tcp" {
			_ = c.Control(func(fd uintptr) {
				_ = syscall.SetsockoptInt(int(fd), syscall.IPPROTO_TCP, 25 /* TCP_NOTSENT_LOWAT */, notSentLowat)
			})
		}
		return nil
	}
}
