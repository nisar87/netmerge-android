package split

import (
	"math"
	"strings"
	"testing"
	"time"
)

// Edge cases of the beta.26 splitter changes (PR #49): per-connection flows, load-aware weights, networks that leave
// and come back.

// learnBoth: Wi-Fi at w bytes/s and mobile at m bytes/s for n seconds.
func learnBoth(s *Splitter, w, m int64, n int) {
	wrx, _, _ := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	for i := 0; i < n; i++ {
		wrx.Add(w)
		mrx.Add(m)
		s.Tick(1)
	}
}

func lineOf(s *Splitter, name string) *line {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, l := range s.lines {
		if l.Name == name {
			return l
		}
	}
	return nil
}

// Connections registered on a network that then leaves: their relays may still call Got and Done (the engine closes
// them, but the relay ends later). Nothing breaks, and when the network comes back their data does not count as
// load on it (it is a new line with no connections).
func TestFlowsOfANetworkThatLeftDoNotLoadItWhenBack(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	learnBoth(&s, 4_000_000, 4_000_000, 25)
	before := shareOf(&s, "wifi")
	old := []*Flow{s.Flow("wifi"), s.Flow("wifi"), s.Flow("wifi")}
	s.SetNets([]Net{{Name: "mobile", V4: true}})
	for _, f := range old {
		f.Got()
	}
	s.Tick(1)
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	for i := 0; i < 3; i++ {
		for _, f := range old {
			f.Got() // the old relays are still ending
		}
		s.Tick(1)
	}
	if l := lineOf(&s, "wifi"); l == nil || len(l.flows) != 0 || l.recv != 0 {
		t.Fatalf("the returning Wi-Fi holds the old connections: %+v", l)
	}
	if after := shareOf(&s, "wifi"); math.Abs(after-before) > 0.02 {
		t.Fatalf("Wi-Fi share %.2f before, %.2f after it came back with its old connections still ending", before, after)
	}
	for _, f := range old {
		s.Done(f)
	}
	s.Done(nil)
	(*Flow)(nil).Got()
}

// Done after the networks changed (the network stayed): the connection is forgotten, so it no longer counts as load.
func TestDoneAfterSetNetsForgetsTheConnection(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	learnBoth(&s, 4_000_000, 4_000_000, 25)
	fs := []*Flow{s.Flow("mobile"), s.Flow("mobile"), s.Flow("mobile"), s.Flow("mobile")}
	// Android tells the networks again (a new handle for mobile, same name): the line and its connections stay
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", Handle: 7, V4: true}})
	if l := lineOf(&s, "mobile"); len(l.flows) != 4 {
		t.Fatalf("mobile lost its connections when the networks were told again: %d", len(l.flows))
	}
	for _, f := range fs {
		s.Done(f)
	}
	learnBoth(&s, 4_000_000, 4_000_000, 1)
	for _, f := range fs {
		f.Got() // a late Got after Done
	}
	learnBoth(&s, 4_000_000, 4_000_000, 1)
	if l := lineOf(&s, "mobile"); len(l.flows) != 0 || l.recv != 0 {
		t.Fatalf("connections done still count: flows %d, receiving %d", len(l.flows), l.recv)
	}
	if sh := shareOf(&s, "wifi"); math.Abs(sh-0.5) > 0.02 {
		t.Fatalf("Wi-Fi share %.2f, want 0.5 (both as fast, none busy)", sh)
	}
}

// What was learned comes back within keepGone, every time the network leaves (the wait starts again at each
// leaving), and is forgotten after keepGone.
func TestGoneNetworkKeptThenExpires(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	learnBoth(&s, 8_000_000, 1_000_000, 25)
	capOf := func() float64 { return lineOf(&s, "wifi").cap }
	learned := capOf()
	only := []Net{{Name: "mobile", V4: true}}
	both := []Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}}
	for round := 0; round < 3; round++ { // gone 800 s three times: each is within keepGone
		s.SetNets(only)
		for i := 0; i < 800; i++ {
			s.Tick(1)
		}
		s.SetNets(both)
		if c := capOf(); c != learned {
			t.Fatalf("round %d: Wi-Fi back after 800 s has speed %.0f, want what it learned (%.0f)", round, c, learned)
		}
		if lineOf(&s, "wifi").learning() {
			t.Fatalf("round %d: Wi-Fi back after 800 s is learning again", round)
		}
	}
	// the gone list does not hold a network that is back
	if len(s.gone) != 0 {
		t.Fatalf("gone holds %d networks while both are up", len(s.gone))
	}
	s.SetNets(only)
	for i := 0; i < int(keepGone)+1; i++ {
		s.Tick(1)
	}
	if len(s.gone) != 0 {
		t.Fatalf("Wi-Fi still kept %d s after it left", int(keepGone)+1)
	}
	s.SetNets(both)
	if c := capOf(); c == learned {
		t.Fatal("Wi-Fi gone for longer than keepGone kept its speed")
	}
	if !lineOf(&s, "wifi").learning() {
		t.Fatal("Wi-Fi gone for longer than keepGone is not learning again")
	}
}

// A network that left while it was still learning comes back learning (its guessed speed is not taken as known):
// it gets at least a fifth of new connections and does not set the bar ("fastest") for the others.
func TestLearningNetworkComesBackLearning(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "mobile", V4: true}})
	mrx, _, _ := s.Counter("mobile")
	for i := 0; i < 25; i++ {
		mrx.Add(3_000_000)
		s.Tick(1)
	}
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}}) // Wi-Fi joins, guessed at mobile's speed
	s.Tick(1)                                                              // and leaves at once, having carried nothing
	s.SetNets([]Net{{Name: "mobile", V4: true}})
	s.Tick(1)
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	w := lineOf(&s, "wifi")
	if w.back || !w.learning() {
		t.Fatalf("Wi-Fi left while learning and came back as known (back=%v)", w.back)
	}
	if sh := shareOf(&s, "wifi"); sh < 0.2 {
		t.Fatalf("learning Wi-Fi share %.2f, want at least a fifth", sh)
	}
	// a known network back after a blip is not learning
	learnBoth(&s, 6_000_000, 3_000_000, 25)
	s.SetNets([]Net{{Name: "mobile", V4: true}})
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	if w := lineOf(&s, "wifi"); !w.back || w.learning() {
		t.Fatal("Wi-Fi known before a blip came back learning")
	}
}

// A network back after a blip keeps its treatment: the log is not told "(was new)" for it again.
func TestNetworkBackAfterABlipIsNotNotedAsNew(t *testing.T) {
	var s Splitter
	var notes []string
	s.Note = func(n string) { notes = append(notes, n) }
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	learnBoth(&s, 6_000_000, 3_000_000, 25)
	notes = nil
	s.SetNets([]Net{{Name: "mobile", V4: true}})
	s.Tick(1)
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	learnBoth(&s, 6_000_000, 3_000_000, 3)
	for _, n := range notes {
		if strings.HasPrefix(n, "wifi:") && strings.Contains(n, "was new") {
			t.Fatalf("Wi-Fi back after a blip noted as new: %q", notes)
		}
	}
}

// Only a connection receiving recvRun seconds in a row wants data: one receiving two seconds out of three (a chat, a
// stream in bursts) never makes fast Wi-Fi look slow; one receiving every second on a stalled link does.
func TestWantingNeedsDataEverySecond(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	learnBoth(&s, 8_000_000, 2_000_000, 25)
	wrx, _, _ := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	f := s.Flow("wifi")
	for i := 0; i < 120; i++ {
		mrx.Add(2_000_000)
		if i%3 != 2 {
			wrx.Add(2_000)
			f.Got()
		}
		s.Tick(1)
	}
	if sh := shareOf(&s, "wifi"); sh < 0.6 {
		t.Fatalf("Wi-Fi with a connection receiving 2 s of 3 has share %.2f, want most", sh)
	}
	// the same link stalled with a download receiving a little every second: judged slow
	for i := 0; i < 40; i++ {
		mrx.Add(2_000_000)
		wrx.Add(2_000)
		f.Got()
		s.Tick(1)
	}
	if sh := shareOf(&s, "wifi"); sh > 0.2 {
		t.Fatalf("Wi-Fi stalled under a download every second still has share %.2f", sh)
	}
}

// The load-aware weight: each receiving connection lowers the share, a connection that stops receiving no longer
// counts, and an idle network's weight is its learned speed.
func TestWeightFollowsReceivingConnections(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	learnBoth(&s, 4_000_000, 4_000_000, 25)
	var fs []*Flow
	for i := 0; i < 6; i++ {
		fs = append(fs, s.Flow("wifi"))
	}
	wrx, _, _ := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	tick := func(receiving int) {
		wrx.Add(4_000_000)
		mrx.Add(4_000_000)
		for _, f := range fs[:receiving] {
			f.Got()
		}
		s.Tick(1)
	}
	tick(6)
	// wifi weight 4/(1+3) = 1, mobile 4: share 0.2
	if sh := shareOf(&s, "wifi"); math.Abs(sh-0.2) > 0.01 {
		t.Fatalf("Wi-Fi with 6 receiving connections share %.3f, want 0.2", sh)
	}
	tick(2) // 4/(1+1) = 2: share 1/3
	if sh := shareOf(&s, "wifi"); math.Abs(sh-1.0/3) > 0.01 {
		t.Fatalf("Wi-Fi with 2 receiving connections share %.3f, want 0.33", sh)
	}
	tick(0)
	if sh := shareOf(&s, "wifi"); math.Abs(sh-0.5) > 0.01 {
		t.Fatalf("Wi-Fi with no receiving connection share %.3f, want 0.5", sh)
	}
	// Pick follows the same weights
	tick(6)
	got := picks(&s, 1000, false)
	if math.Abs(float64(got["wifi"])/1000-0.2) > 0.02 {
		t.Fatalf("picks %v, want about 20%% Wi-Fi", got)
	}
}

// Many receiving connections on the fast network next to an idle much slower one: the slower one's trickle does not
// become most new connections while the fast network is not more loaded than the 32 connections a trickle allows.
func TestTrickleStaysSmallNextToABusyFastNetwork(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	learnBoth(&s, 8_000_000, 400_000, 25)
	if m := lineOf(&s, "mobile").modeOf(8_000_000, 0); m != "trickle: much slower" {
		t.Fatalf("mobile at 5%% of Wi-Fi is %q", m)
	}
	var fs []*Flow
	for i := 0; i < 10; i++ {
		fs = append(fs, s.Flow("wifi"))
	}
	wrx, _, _ := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	for i := 0; i < 5; i++ {
		wrx.Add(8_000_000)
		mrx.Add(400_000)
		for _, f := range fs {
			f.Got()
		}
		s.Tick(1)
	}
	// Wi-Fi 8/(1+5) = 1.33 MB/s per new connection, mobile's trickle 8/32 = 0.25: about 16%
	if sh := shareOf(&s, "mobile"); sh > 0.2 {
		t.Fatalf("much slower mobile share %.2f next to Wi-Fi with 10 downloads", sh)
	}
}

// Failure penalty (#53) edge cases: only among networks for the same kind of address; failures among many good
// openings do not count; a network that leaves and comes back starts without its failures; the penalty is gone
// within about 80 s at most (failures counted up to failMax).
func TestFailurePenaltyEdges(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true, V6: true}})
	for i := 0; i < 30; i++ {
		s.Failed("mobile")
	}
	s.Tick(1)
	if sh := shareOf(&s, "mobile"); sh > 0.05 {
		t.Fatalf("failing mobile share %.2f for IPv4", sh)
	}
	// for IPv6 mobile data is the only way: not cut
	if got := picks(&s, 10, true); got["mobile"] != 10 {
		t.Fatalf("IPv6 picks %v", got)
	}
	if r := s.Ranked(false); r[len(r)-1].Name != "mobile" {
		t.Fatalf("failing mobile not ranked last: %v", r)
	}
	// counted up to failMax: back within about 80 s (20 halves to below 4 in 3 half-lives of 30 s)
	n := 0
	for ; n < 200 && lineOf(&s, "mobile").failing(); n++ {
		s.Tick(1)
	}
	if n > 80 {
		t.Fatalf("still cut after %d s", n)
	}
	// many good openings: a few failures among them do not cut a network
	for i := 0; i < 20; i++ {
		s.Answered("wifi", 30*time.Millisecond)
	}
	for i := 0; i < 6; i++ {
		s.Failed("wifi")
	}
	s.Tick(1)
	if lineOf(&s, "wifi").failing() {
		t.Fatal("6 failures among 20 openings cut Wi-Fi")
	}
	// a network back after a blip starts without its failures
	for i := 0; i < 30; i++ {
		s.Failed("mobile")
	}
	s.Tick(1)
	s.SetNets([]Net{{Name: "wifi", V4: true}})
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true, V6: true}})
	if lineOf(&s, "mobile").failing() {
		t.Fatal("mobile back after a blip still counted as failing")
	}
	// Failed for a network that is not there: nothing happens
	s.Failed("ethernet")
}
