package tun

import (
	"net"
	"testing"
	"time"

	"github.com/nisar87/netmerge-android/engine/split"
)

// BUG (beta.26, keepHidingV6): setHideV6 runs only when the networks change (Start, SetNets). After Wi-Fi without
// IPv6 leaves, IPv6 stays hidden not for 15 minutes but until the next change of networks, however long that is.
func TestIPv6ShownAgainAfterKeepHidingWithoutANetworkChange(t *testing.T) {
	e := &Engine{conns: map[net.Conn]int64{}, stop: make(chan struct{})}
	mobile46 := split.Net{Name: "mobile", Handle: 2, V4: true, V6: true}
	e.SetNets([]split.Net{{Name: "wifi", Handle: 1, V4: true}, mobile46})
	e.SetNets([]split.Net{mobile46}) // Wi-Fi left; hidden for keepHidingV6
	e.hideMu.Lock()
	e.v4only = time.Now().Add(-keepHidingV6 - time.Second) // ... which has passed
	e.hideMu.Unlock()
	go e.learn() // the engine's once-a-second loop
	defer close(e.stop)
	time.Sleep(2500 * time.Millisecond)
	if e.hideV6.Load() {
		t.Fatal("IPv6 still hidden from apps more than keepHidingV6 after the last network without IPv6 left")
	}
}
