package split

import (
	"fmt"
	"math"
	"testing"
	"time"
)

func picks(s *Splitter, n int, v6 bool) map[string]int {
	got := map[string]int{}
	for i := 0; i < n; i++ {
		if p, ok := s.Pick(v6); ok {
			got[p.Name]++
		}
	}
	return got
}

// Until speeds are known, both networks get the same share.
func TestEqualShareAtStart(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true, V6: true}})
	got := picks(&s, 100, false)
	if got["wifi"] != 50 || got["mobile"] != 50 {
		t.Fatalf("%v", got)
	}
}

// New connections follow the speed each network has shown: the phone's numbers, Wi-Fi ~64 Mbps, mobile ~17.
func TestShareFollowsLearnedSpeed(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wrx, _, _ := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	for i := 0; i < 10; i++ {
		wrx.Add(8_000_000)
		mrx.Add(2_150_000)
		s.Tick(1)
	}
	got := picks(&s, 1000, false)
	share := float64(got["mobile"]) / 1000
	if math.Abs(share-2.15/10.15) > 0.02 {
		t.Fatalf("mobile share %.3f, want about %.3f (%v)", share, 2.15/10.15, got)
	}
	for _, st := range s.Stats() {
		if st.Name == "wifi" && (st.Cap < 7.9e6 || st.Cap > 8.1e6) {
			t.Fatalf("learned %v", st)
		}
	}
}

// A network that goes quiet is not forgotten at once, but its share shrinks when another one proves faster.
func TestSlowedNetworkLosesShare(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wrx, _, _ := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	for i := 0; i < 5; i++ { // both equally fast
		wrx.Add(5_000_000)
		mrx.Add(5_000_000)
		s.Tick(1)
	}
	for i := 0; i < 60; i++ { // mobile drops to a tenth
		wrx.Add(5_000_000)
		mrx.Add(500_000)
		s.Tick(1)
	}
	got := picks(&s, 1000, false)
	if got["mobile"] > 250 {
		t.Fatalf("a much slower mobile line still gets %v", got)
	}
}

// IPv6 addresses go only to networks that have IPv6 (on the test phone: mobile only). None: no network.
func TestIPv6OnlyWhereAvailable(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true, V6: true}})
	got := picks(&s, 50, true)
	if got["mobile"] != 50 || got["wifi"] != 0 {
		t.Fatalf("%v", got)
	}
	s.SetNets([]Net{{Name: "wifi", V4: true}})
	if _, ok := s.Pick(true); ok {
		t.Fatal("an IPv6 address was given to a network without IPv6")
	}
}

// When a network leaves and comes back, the others keep what was learned about them.
func TestSetNetsKeepsLearning(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wrx, _, _ := s.Counter("wifi")
	wrx.Add(9_000_000)
	s.Tick(1)
	s.SetNets([]Net{{Name: "wifi", V4: true}})
	if p, _ := s.Pick(false); p.Name != "wifi" {
		t.Fatal(p)
	}
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	for _, st := range s.Stats() {
		if st.Name == "wifi" && st.Cap < 8e6 {
			t.Fatalf("Wi-Fi's learned speed was lost: %v", st)
		}
	}
}

// A network that joins next to a fast, busy one gets a fair share of new connections at first.
func TestJoiningNetworkGetsAFairStart(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}})
	wrx, _, _ := s.Counter("wifi")
	for i := 0; i < 10; i++ {
		wrx.Add(12_000_000)
		s.Tick(1)
	}
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	got := picks(&s, 100, false)
	if got["mobile"] < 40 {
		t.Fatalf("mobile got only %d of 100 new connections: %v", got["mobile"], got)
	}
}

// A pause does not erase what was learned: after a minute of nothing, the faster network still gets more.
func TestIdleKeepsLearnedSpeeds(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wrx, _, _ := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	for i := 0; i < 10; i++ {
		wrx.Add(8_000_000)
		mrx.Add(2_000_000)
		s.Tick(1)
	}
	for i := 0; i < 60; i++ {
		s.Tick(1) // idle
	}
	got := picks(&s, 1000, false)
	share := float64(got["mobile"]) / 1000
	if share < 0.15 || share > 0.25 {
		t.Fatalf("mobile share after a pause %.2f, want about 0.2: %v", share, got)
	}
}

// A network far slower than the other gets only a trickle of new connections.
func TestVerySlowNetworkGetsATrickle(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wrx, _, _ := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	for i := 0; i < 120; i++ {
		wrx.Add(8_000_000)
		mrx.Add(130_000) // about 1 Mbps
		s.Tick(1)
	}
	got := picks(&s, 1000, false)
	if got["mobile"] > 50 || got["mobile"] < 10 {
		t.Fatalf("very slow mobile got %d of 1000 new connections, want a trickle (about 30): %v", got["mobile"], got)
	}
}

// A network that has not carried anything yet gets a fair chance (a fifth), however fast the other one is.
func TestUnmeasuredNetworkIsNotTrickled(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	mrx, _, _ := s.Counter("mobile")
	for i := 0; i < 5; i++ {
		mrx.Add(30_000_000)
		s.Tick(1)
	}
	got := picks(&s, 1000, false)
	if got["wifi"] < 150 {
		t.Fatalf("unmeasured Wi-Fi got only %d of 1000: %v", got["wifi"], got)
	}
}

// A network that takes far longer to answer than the other gets only a trickle at once, before it has carried
// anything: web pages are many small connections and each one would wait for it (seen on a phone: very slow mobile
// data, a website did not open at all while merging).
func TestSlowToAnswerGetsATrickle(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	for i := 0; i < 5; i++ {
		s.Answered("wifi", 30*time.Millisecond)
		s.Answered("mobile", 900*time.Millisecond)
	}
	got := picks(&s, 1000, false)
	if got["mobile"] > 50 {
		t.Fatalf("slow-to-answer mobile got %d of 1000 new connections, want a trickle: %v", got["mobile"], got)
	}
	// both answer about as quickly: no trickle
	var q Splitter
	q.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	for i := 0; i < 5; i++ {
		q.Answered("wifi", 40*time.Millisecond)
		q.Answered("mobile", 70*time.Millisecond)
	}
	if got := picks(&q, 100, false); got["mobile"] < 40 {
		t.Fatalf("mobile answering in 70 ms next to 40 ms was cut: %v", got)
	}
}

// A network that joins next to a busy fast one, then carries almost nothing while its connections stay open, loses
// its share within seconds (it used to keep the fast network's speed forever: below 32 KB/s nothing was learned).
func TestVerySlowBusyNetworkLosesShareQuickly(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}})
	wrx, _, _ := s.Counter("wifi")
	for i := 0; i < 5; i++ {
		wrx.Add(6_000_000)
		s.Tick(1)
	}
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wrx, _, _ = s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	// three connections on mobile receiving a little every second: they want data and get almost none
	f1, f2, f3 := s.Flow("mobile"), s.Flow("mobile"), s.Flow("mobile")
	for i := 0; i < 30; i++ {
		wrx.Add(6_000_000)
		mrx.Add(4_000) // about 32 kbps
		f1.Got()
		f2.Got()
		f3.Got()
		s.Tick(1)
	}
	got := picks(&s, 1000, false)
	if got["mobile"] > 50 {
		t.Fatalf("very slow busy mobile got %d of 1000 after 30 s: %v", got["mobile"], got)
	}
}

// While every network is quiet (open connections, no data), nothing is judged slow.
func TestQuietOpenConnectionsAreNotSlow(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wrx, _, wact := s.Counter("wifi")
	mrx, _, mact := s.Counter("mobile")
	for i := 0; i < 10; i++ {
		wrx.Add(8_000_000)
		mrx.Add(4_000_000)
		s.Tick(1)
	}
	wact.Add(5)
	mact.Add(5)
	for i := 0; i < 60; i++ {
		s.Tick(1)
	}
	got := picks(&s, 1000, false)
	share := float64(got["mobile"]) / 1000
	if share < 0.28 || share > 0.38 {
		t.Fatalf("mobile share after a quiet minute %.2f, want about 0.33: %v", share, got)
	}
}

// DNS and the like go on the best network first: quick to answer, then fast.
func TestRankedPutsTheQuickNetworkFirst(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "mobile", V4: true}, {Name: "wifi", V4: true}})
	for i := 0; i < 3; i++ {
		s.Answered("wifi", 30*time.Millisecond)
		s.Answered("mobile", 1200*time.Millisecond)
	}
	r := s.Ranked(false)
	if len(r) != 2 || r[0].Name != "wifi" {
		t.Fatalf("ranked %v, want wifi first", r)
	}
}

// The phone's case: Wi-Fi answering its first connections in 0.27 s next to mobile at 0.09 s is not cut (both are
// fine for pages); nor are two answers enough to judge.
func TestModeratelySlowerAnswerIsNotCut(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	for i := 0; i < 5; i++ {
		s.Answered("wifi", 270*time.Millisecond)
		s.Answered("mobile", 88*time.Millisecond)
	}
	if got := picks(&s, 100, false); got["wifi"] < 40 {
		t.Fatalf("Wi-Fi answering in 0.27 s next to 0.09 s was cut: %v", got)
	}
	var f Splitter
	f.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	f.Answered("wifi", 30*time.Millisecond)
	f.Answered("mobile", 2*time.Second)
	if got := picks(&f, 100, false); got["mobile"] < 40 {
		t.Fatalf("one slow answer was enough to cut mobile: %v", got)
	}
}

// A network proven the fastest by what it carried keeps its share even when it is slow to answer.
func TestProvenFastestKeepsShareWhenSlowToAnswer(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wrx, _, _ := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	for i := 0; i < 10; i++ {
		wrx.Add(8_000_000)
		mrx.Add(2_000_000)
		s.Tick(1)
	}
	for i := 0; i < 5; i++ {
		s.Answered("wifi", 900*time.Millisecond)
		s.Answered("mobile", 50*time.Millisecond)
	}
	if got := picks(&s, 1000, false); got["wifi"] < 600 {
		t.Fatalf("fastest Wi-Fi lost its share for answering slowly: %v", got)
	}
}

// The log is told when a network's treatment changes (learning, full share, trickle), once per change.
func TestNoteTellsTreatmentChanges(t *testing.T) {
	var s Splitter
	var notes []string
	s.Note = func(m string) { notes = append(notes, m) }
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wrx, _, _ := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	s.Tick(1)
	if len(notes) != 2 {
		t.Fatalf("first tick: %q", notes)
	}
	for i := 0; i < 30; i++ {
		wrx.Add(8_000_000)
		mrx.Add(100_000)
		s.Tick(1)
	}
	joined := ""
	for _, n := range notes {
		joined += n + "\n"
	}
	if !contains(joined, "wifi: full share") || !contains(joined, "mobile: trickle: much slower") {
		t.Fatalf("notes:\n%s", joined)
	}
	before := len(notes)
	s.Tick(1)
	if len(notes) != before {
		t.Fatalf("a tick without change added notes: %q", notes[before:])
	}
}

func shareOf(s *Splitter, name string) float64 {
	for _, st := range s.Stats() {
		if st.Name == name {
			return st.Share
		}
	}
	return -1
}

// trickledWifi: Wi-Fi was as fast as mobile data, then for 20 s a download on it got only 2 KB a second (a stalled
// link) while mobile data moved 700 KB/s: it is cut to a trickle. (A quiet connection that receives nothing no
// longer does this: see TestQuietWifiNextToBusyMobileKeepsShare.)
func trickledWifi(t *testing.T) (s *Splitter, wrx, mrx interface{ Add(int64) int64 }) {
	s = &Splitter{}
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	w, _, _ := s.Counter("wifi")
	m, _, _ := s.Counter("mobile")
	for i := 0; i < 25; i++ {
		w.Add(1_000_000)
		m.Add(1_000_000)
		s.Tick(1)
	}
	f := s.Flow("wifi")
	for i := 0; i < 20; i++ {
		m.Add(700_000)
		w.Add(2_000)
		f.Got()
		s.Tick(1)
	}
	s.Done(f)
	if sh := shareOf(s, "wifi"); sh > 0.05 {
		t.Fatalf("setup: quiet Wi-Fi not cut to a trickle, share %.2f", sh)
	}
	return s, w, m
}

// A network at a trickle gets a second chance after a while, and keeps its share when it shows it is fast (seen on a
// phone: Wi-Fi stayed at a trickle for hours next to slower mobile data; it only ever got long quiet connections).
func TestTrickledNetworkGetsASecondChance(t *testing.T) {
	s, wrx, mrx := trickledWifi(t)
	var notes []string
	s.Note = func(m string) { notes = append(notes, m) }
	chance := -1
	for i := 0; i < 60 && chance < 0; i++ {
		mrx.Add(700_000)
		s.Tick(1)
		if shareOf(s, "wifi") > 0.2 {
			chance = i
		}
	}
	if chance < 0 {
		t.Fatalf("Wi-Fi at a trickle got no second chance within a minute")
	}
	for i := 0; i < 120; i++ { // given connections, it now carries 2 MB/s
		wrx.Add(2_000_000)
		mrx.Add(700_000)
		s.Tick(1)
	}
	if sh := shareOf(s, "wifi"); sh < 0.6 {
		t.Fatalf("Wi-Fi proved fast in its second chance but has a share of %.2f", sh)
	}
	joined := ""
	for _, n := range notes {
		joined += n + "\n"
	}
	if !contains(joined, "wifi: second chance") {
		t.Fatalf("notes:\n%s", joined)
	}
}

// A network that really is far slower goes back to a trickle after each second chance, and the chances become rare.
func TestSlowNetworkSecondChancesBackOff(t *testing.T) {
	s, wrx, mrx := trickledWifi(t)
	fair := 0
	f := s.Flow("wifi")         // a download on Wi-Fi that gets almost nothing
	for i := 0; i < 1800; i++ { // half an hour: Wi-Fi carries 1 KB/s whatever it is given
		wrx.Add(1_000)
		f.Got()
		mrx.Add(700_000)
		s.Tick(1)
		if shareOf(s, "wifi") > 0.1 {
			fair++
		}
	}
	if fair > 180 {
		t.Fatalf("slow Wi-Fi had a fair share for %d of 1800 s, want under a tenth", fair)
	}
	if fair == 0 {
		t.Fatalf("slow Wi-Fi never got a second chance")
	}
	if sh := shareOf(s, "wifi"); sh > 0.05 {
		t.Fatalf("slow Wi-Fi ends with a share of %.2f", sh)
	}
}

func contains(s, sub string) bool {
	for i := 0; i+len(sub) <= len(s); i++ {
		if s[i:i+len(sub)] == sub {
			return true
		}
	}
	return false
}

// A network judged slow to answer keeps its trickle while it answers at about the bar, and gets its share back only
// when it answers clearly quicker (seen on two phones: mobile data answering at about 4× Wi-Fi's time went between a
// trickle and a full share every few seconds).
func TestSlowToAnswerDoesNotFlap(t *testing.T) {
	var s Splitter
	var notes []string
	s.Note = func(m string) { notes = append(notes, m) }
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	for i := 0; i < 5; i++ {
		s.Answered("wifi", 200*time.Millisecond)
		s.Answered("mobile", time.Second)
	}
	s.Tick(1)
	mobile := s.lines[1]
	if !mobile.slowAns {
		t.Fatalf("mobile answering in 1 s next to 0.2 s not judged slow: %q", notes)
	}
	// it answers at 3.75× now: below the bar to be judged slow, but not clearly quicker
	mobile.rtt = 0.75
	for i := 0; i < 5; i++ {
		s.Tick(1)
	}
	if !mobile.slowAns || shareOf(&s, "mobile") > 0.1 {
		t.Fatalf("mobile at 3.75× the quickest got its share back: share %.2f, notes %q", shareOf(&s, "mobile"), notes)
	}
	// clearly quicker: its share is back
	mobile.rtt = 0.5
	s.Tick(1)
	if mobile.slowAns || shareOf(&s, "mobile") < 0.3 {
		t.Fatalf("mobile at 2.5× the quickest still cut: share %.2f, notes %q", shareOf(&s, "mobile"), notes)
	}
	// and at 3.75× again it keeps it
	mobile.rtt = 0.75
	s.Tick(1)
	if mobile.slowAns {
		t.Fatalf("mobile at 3.75× cut again: %q", notes)
	}
	n := 0
	for _, m := range notes {
		if contains(m, "mobile: ") {
			n++
		}
	}
	if n != 2 { // trickle, then its share back
		t.Fatalf("mobile's treatment changed %d times, want 2: %q", n, notes)
	}
}

// A second chance that a quiet spell leaves unjudged is not a success: the network kept the share the chance lent it
// only because nothing moved, so the waits between chances keep growing (seen on a phone: slow mobile data went
// between a trickle and a full share about every minute, and each quiet minute at its lent share started the waits
// over at 30 s).
func TestQuietSpellAfterSecondChanceKeepsBackOff(t *testing.T) {
	s, wrx, mrx := trickledWifi(t)
	chances := 0
	s.Note = func(m string) {
		if contains(m, "wifi: second chance") {
			chances++
		}
	}
	for i := 0; i < 1800; i++ {
		if i%120 < 70 { // a quiet spell: mobile data moves 60 KB/s, Wi-Fi nothing
			mrx.Add(60_000)
		} else { // busy: Wi-Fi still carries only 1 KB/s
			wrx.Add(1_000)
			mrx.Add(700_000)
		}
		s.Tick(1)
	}
	if chances > 8 {
		t.Fatalf("slow Wi-Fi got %d second chances in half an hour, want the waits to keep growing (at most 8)", chances)
	}
	if chances == 0 {
		t.Fatalf("slow Wi-Fi never got a second chance")
	}
}

// A network that comes back is not "the fastest" by its guessed speed: the other network, measured slower than that
// guess, keeps its share (seen on a phone: each time mobile data came back, Wi-Fi measured at 54 KB/s was cut to a
// trickle next to mobile's guessed 1024 KB/s, until a second chance 30 s later).
func TestReturningNetworksGuessDoesNotTrickleOthers(t *testing.T) {
	s := &Splitter{}
	var notes []string
	s.Note = func(m string) { notes = append(notes, m) }
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wrx, _, _ := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	for i := 0; i < 300; i++ { // both learned at about 60 KB/s
		wrx.Add(60_000)
		mrx.Add(60_000)
		s.Tick(1)
	}
	s.SetNets([]Net{{Name: "wifi", V4: true}}) // mobile lost
	s.Tick(1)
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}}) // and back
	notes = nil
	s.Tick(1)
	for _, n := range notes {
		if contains(n, "wifi: trickle") {
			t.Fatalf("Wi-Fi cut to a trickle by the returning network's guessed speed: %q", notes)
		}
	}
	if sh := shareOf(s, "wifi"); sh < 0.04 {
		t.Fatalf("Wi-Fi share %.3f next to a network still learning", sh)
	}
	// once mobile shows it really is far faster, Wi-Fi is cut to a trickle as before
	mrx2, _, _ := s.Counter("mobile")
	for i := 0; i < 25; i++ {
		wrx.Add(40_000)
		mrx2.Add(3_000_000)
		s.Tick(1)
	}
	if !contains(fmt.Sprint(notes), "wifi: trickle: much slower") {
		t.Fatalf("Wi-Fi not trickled once mobile was measured far faster: %q", notes)
	}
}

// A network judged much slower keeps its trickle while its speed hovers about the bar, and gets its share back only
// when it is clearly faster (seen on a phone: Wi-Fi at about 15% of mobile's speed went between a trickle and a full
// share every 2 to 4 seconds).
func TestMuchSlowerDoesNotFlap(t *testing.T) {
	var s Splitter
	var notes []string
	s.Note = func(m string) { notes = append(notes, m) }
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wifi, mobile := s.lines[0], s.lines[1]
	for _, l := range s.lines {
		l.busy = judged + 1 // both have shown their speed
	}
	mobile.cap = 600 << 10
	wifi.cap = 80 << 10
	s.Tick(1)
	if !wifi.slowSpd {
		t.Fatalf("wifi at 13%% of mobile's speed not judged much slower: %q", notes)
	}
	// about the bar: 16% then 14%, back and forth
	for i := 0; i < 10; i++ {
		mobile.cap = 600 << 10
		if i%2 == 0 {
			wifi.cap = 96 << 10
		} else {
			wifi.cap = 84 << 10
		}
		s.Tick(1)
		if !wifi.slowSpd || shareOf(&s, "wifi") > 0.1 {
			t.Fatalf("wifi at %.0f%% of mobile's speed got its share back: share %.2f, notes %q",
				100*wifi.cap/mobile.cap, shareOf(&s, "wifi"), notes)
		}
	}
	// clearly faster: its share is back, and at 16% it keeps it
	mobile.cap, wifi.cap = 600<<10, 150<<10
	s.Tick(1)
	if wifi.slowSpd || shareOf(&s, "wifi") < 0.15 {
		t.Fatalf("wifi at 25%% of mobile's speed still cut: share %.2f, notes %q", shareOf(&s, "wifi"), notes)
	}
	mobile.cap, wifi.cap = 600<<10, 96<<10
	s.Tick(1)
	if wifi.slowSpd {
		t.Fatalf("wifi at 16%% cut again: %q", notes)
	}
	n := 0
	for _, m := range notes {
		if contains(m, "wifi: trickle") || contains(m, "wifi: full share") {
			n++
		}
	}
	if n != 2 { // trickle, then its share back
		t.Fatalf("wifi's treatment changed %d times, want 2: %q", n, notes)
	}
}

// Review, 25 December: fast Wi-Fi holding only quiet connections (push, chat) next to a big download on mobile data
// was judged slow and cut to a trickle; a quiet connection now says nothing about a network's speed.
func TestQuietWifiNextToBusyMobileKeepsShare(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wrx, _, wact := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	for i := 0; i < 25; i++ { // learned: Wi-Fi 8 MB/s, mobile 2 MB/s
		wrx.Add(8_000_000)
		mrx.Add(2_000_000)
		s.Tick(1)
	}
	wact.Add(4) // four quiet connections stay open on Wi-Fi
	quiet := []*Flow{s.Flow("wifi"), s.Flow("wifi"), s.Flow("wifi"), s.Flow("wifi")}
	dl := s.Flow("mobile")
	for i := 0; i < 120; i++ {
		mrx.Add(2_000_000) // a download on mobile
		dl.Got()
		if i%30 == 0 {
			wrx.Add(200) // a keep-alive now and then
			quiet[0].Got()
		}
		s.Tick(1)
	}
	if sh := shareOf(&s, "wifi"); sh < 0.6 {
		t.Fatalf("quiet fast Wi-Fi share %.2f next to a download on slower mobile, want most new connections", sh)
	}
}

// A network busy with downloads gets fewer new connections than an idle one as fast.
func TestBusyNetworkGetsFewerNewConnections(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wrx, _, _ := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	for i := 0; i < 25; i++ { // both 4 MB/s
		wrx.Add(4_000_000)
		mrx.Add(4_000_000)
		s.Tick(1)
	}
	fs := []*Flow{s.Flow("mobile"), s.Flow("mobile"), s.Flow("mobile"), s.Flow("mobile")}
	for i := 0; i < 5; i++ {
		mrx.Add(4_000_000)
		for _, f := range fs {
			f.Got()
		}
		s.Tick(1)
	}
	if sh := shareOf(&s, "wifi"); sh < 0.6 {
		t.Fatalf("idle Wi-Fi share %.2f next to mobile busy with 4 downloads, want more than half", sh)
	}
}

// Wi-Fi lost and back a second later keeps what was learned about it (it came back as a new network at the
// other's speed, with a fair share, and had to learn again).
func TestNetworkBackAfterABlipKeepsWhatWasLearned(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	wrx, _, _ := s.Counter("wifi")
	mrx, _, _ := s.Counter("mobile")
	for i := 0; i < 25; i++ {
		wrx.Add(8_000_000)
		mrx.Add(1_000_000)
		s.Tick(1)
	}
	before := shareOf(&s, "wifi")
	s.SetNets([]Net{{Name: "mobile", V4: true}})
	s.Tick(1)
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	after := shareOf(&s, "wifi")
	if math.Abs(after-before) > 0.02 {
		t.Fatalf("Wi-Fi share %.2f before the blip, %.2f after", before, after)
	}
	// after keepGone it is a new network again
	s.SetNets([]Net{{Name: "mobile", V4: true}})
	for i := 0; i < int(keepGone)+2; i++ {
		s.Tick(1)
	}
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	for _, st := range s.Stats() {
		if st.Name == "wifi" && st.Cap == 8_000_000 {
			t.Fatal("Wi-Fi gone for longer than keepGone still has its old speed")
		}
	}
}

// A network where connections fail (and the other network then opens them) gets only a trickle of new connections
// for a while, and its full share back once the failures are forgotten. It is ranked last for DNS and retries.
func TestFailingNetworkGetsFewerConnectionsForAWhile(t *testing.T) {
	var s Splitter
	var notes []string
	s.Note = func(n string) { notes = append(notes, n) }
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	for i := 0; i < 5; i++ {
		s.Answered("mobile", 50*time.Millisecond)
		s.Answered("wifi", 50*time.Millisecond)
	}
	for i := 0; i < 2; i++ { // a failure or two among good openings: nothing changes
		s.Failed("wifi")
	}
	s.Tick(1)
	if got := picks(&s, 100, false); got["wifi"] < 45 {
		t.Fatalf("two failures cut Wi-Fi: %v", got)
	}
	for i := 0; i < 10; i++ {
		s.Failed("wifi")
	}
	s.Tick(1)
	if got := picks(&s, 330, false); got["wifi"] > 15 {
		t.Fatalf("Wi-Fi with many failed connections still gets %v", got)
	}
	if r := s.Ranked(false); r[0].Name != "mobile" {
		t.Fatalf("ranked %v, want mobile first", r)
	}
	if len(notes) == 0 || !contains(notes[len(notes)-1], "wifi: fewer new connections") {
		t.Fatalf("not noted: %v", notes)
	}
	for i := 0; i < 120; i++ { // two quiet minutes: the failures are forgotten
		s.Tick(1)
	}
	if got := picks(&s, 100, false); got["wifi"] < 45 {
		t.Fatalf("Wi-Fi did not get its share back: %v", got)
	}
	if !contains(notes[len(notes)-1], "wifi: connections open on it again") {
		t.Fatalf("recovery not noted: %v", notes)
	}
}

// With every network failing, none is cut (there is nowhere better to send connections).
func TestAllNetworksFailingKeepTheirShares(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	for i := 0; i < 10; i++ {
		s.Failed("wifi")
		s.Failed("mobile")
	}
	if got := picks(&s, 100, false); got["wifi"] != 50 || got["mobile"] != 50 {
		t.Fatalf("%v", got)
	}
}
