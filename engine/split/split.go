// Package split decides which network each new connection uses. It is the same idea as NetMerge's dispatcher on
// Windows: every network gets new connections in proportion to the speed it has shown, so a faster network carries
// more, and a network that becomes slow gets fewer. Only the standard library is used, so it is tested anywhere.
package split

import (
	"fmt"
	"math"
	"sort"
	"sync"
	"sync/atomic"
	"time"
)

// Net is one network the phone can use (Wi-Fi, mobile data).
type Net struct {
	Name   string `json:"name"`
	Handle int64  `json:"handle"` // Android's network handle, used to bind a socket to this network
	V4     bool   `json:"v4"`
	V6     bool   `json:"v6"`
}

// Stat is what the app shows and the tests check.
type Stat struct {
	Name   string  `json:"name"`
	Rx     int64   `json:"rx"`
	Tx     int64   `json:"tx"`
	Active int64   `json:"active"`
	Conns  int64   `json:"conns"`   // connections given to this network so far
	V6     int64   `json:"v6conns"` // of them, to IPv6 addresses (only networks with IPv6 can take those)
	Cap    float64 `json:"cap"`     // learned speed, bytes per second
	Share  float64 `json:"share"`   // share of new connections it gets now
	RTT    float64 `json:"rtt"`     // how long it takes to answer a new connection (s, smoothed; 0: not known yet)
}

type line struct {
	Net
	rx, tx, active, conns atomic.Int64
	v6conns               atomic.Int64
	cap                   float64 // learned capacity (bytes/s): highest recent rate, slowly forgotten
	lastRx                int64
	cur                   float64            // smooth weighted round robin state
	rtt                   float64            // smoothed time to open a connection (s); 0 until the first one
	answers               int                // connections opened (for rtt)
	busy                  float64            // seconds it had connections receiving data (judging a slow network needs no 2 MB)
	flows                 map[*Flow]struct{} // its connections' receiving sides (see Flow)
	mode                  string             // how it is treated now (see modeOf), for the log
	// A network cut to a trickle for being much slower gets few new connections, often only long quiet ones (push
	// messages), so it rarely shows that it got faster: seen on a phone, Wi-Fi stayed at a trickle for hours next to
	// slower mobile data. So now and then it gets a second chance: grace seconds with a fair share, in which it is not
	// judged slow. Each chance that fails doubles the wait for the next one (retry), up to retryMax.
	trickled float64 // seconds in a row at a trickle for being much slower
	retry    float64 // seconds at a trickle before the next second chance (0: retryFirst)
	grace    float64 // seconds left of a second chance
	good     float64 // seconds at a full share carrying data (after goodFor, a later trickle starts again at retryFirst)
	rate     float64 // bytes per second it received at the last tick
	// slowAns: it was judged slow to answer at the last tick. It then has to answer clearly quicker (slowAnswerLeave)
	// before it gets its share back: with one bar for both ways, a network answering at about 4× the quickest went
	// between a trickle and a full share every few seconds (seen on two phones, many times an hour).
	slowAns bool
	// slowSpd: it was judged much slower at the last tick. It then has to reach slowPartLeave of the fastest before it
	// gets its share back: with one bar for both ways, Wi-Fi at about 15% of mobile's speed went between a trickle
	// and a full share every 2 to 4 seconds (seen on a phone, 16 times in two minutes).
	slowSpd bool
	gone    float64 // seconds since it left (while in Splitter.gone)
	back    bool    // came back after leaving: what it learned before counts (it is not learning again)
	recv    int     // its connections that received data at the last tick
	// failed, opened: connections that could not be opened on it although another network opened them (so the
	// address was reachable), and connections it opened; both fade (half in failHalf seconds). A network where many
	// fail gets few new connections for a while (see failing): each failure cost the app up to 5 s.
	failed, opened float64
	failNoted      bool // failing was told to Note
}

// Splitter hands out networks to new connections.
type Splitter struct {
	mu    sync.Mutex
	lines []*line
	// gone: networks that left lately, by name, with what was learned about them: Wi-Fi is often lost and back a
	// second later (seen on phones every 4 to 15 minutes), and it came back as a new network that had to learn its
	// speed again (and started at the other network's speed or 1 MB/s).
	gone map[string]*line
	// Note, when set, is told when a network's treatment changes (full share, trickle and why), for the app's log.
	Note func(string)
}

const (
	startCap = 1 << 20 // assume 1 MB/s until a network shows what it can do
	minCap   = 8 << 10
	// forget: per second of use, a speed seen once fades (half in about 35 s of traffic) unless seen again. While a
	// network carries (almost) nothing nothing is forgotten: idle says nothing about its speed, and forgetting then
	// made every network look the same after a pause.
	forget  = 0.98
	idleBps = 32 << 10
	// slowForget: a network that has connections open but carries far less than its learned speed is slow, not idle;
	// its speed falls quickly (a very slow mobile network below idleBps was never forgotten: it kept a share of new
	// connections it could not serve, and web pages waited for it).
	slowForget = 0.85
	// slowAnswer: a network that takes this many times as long as the quickest to answer a new connection (and at
	// least slowAnswerMin longer) gets only a trickle: web pages are many small connections and wait for each.
	// (3× and 0.15 s was too eager: on a phone, Wi-Fi answering its first few connections in 0.27 s next to mobile at
	// 0.09 s was cut to a trickle, though it was the faster network for pages)
	slowAnswer    = 4.0
	slowAnswerMin = 0.3
	// slowAnswerLeave, slowAnswerLeaveMin: the bar a network judged slow to answer must get under to be judged quick
	// enough again (see line.slowAns)
	slowAnswerLeave    = 3.0
	slowAnswerLeaveMin = 0.2
	answersNeeded      = 3 // answers seen before a network is judged by them
	// judged: seconds of open connections after which a network's speed counts as known even without 2 MB
	judged = 20.0
	// slowPart: a network slower than this part of the fastest gets only a trickle of new connections (1 in
	// trickle), enough to notice when it gets faster. With a full share it only delays downloads: their last pieces
	// wait for it (seen on the phone with mobile data at about 1 Mbps next to 60 Mbps Wi-Fi).
	slowPart = 0.15
	// slowPartLeave: the part of the fastest a network judged much slower must reach to get its share back (see
	// line.slowSpd)
	slowPartLeave = 0.2
	trickle       = 32
	// second chances for a network at a trickle for being much slower (see line.trickled)
	// recvRun: seconds in a row a connection must receive data to count as wanting data now. Quiet open
	// connections (push messages, chat, keep-alive) receive now and then; a download on a slow network receives
	// every second. Only the second kind says a network is slow: with every open connection counted, fast Wi-Fi
	// holding only quiet connections next to a download on mobile data was judged slow and cut to a trickle
	// (review, 25 December: 4x faster Wi-Fi got 7% of new connections for 15 minutes).
	recvRun = 3
	// keepGone: seconds what was learned about a network that left is kept, should it come back
	keepGone   = 900.0
	retryFirst = 30.0
	retryMax   = 600.0
	graceFor   = 15.0
	goodFor    = 60.0
	// failHalf: seconds in which half of the counted failures and openings are forgotten; failMin: failures that must
	// be counted (and be more than the openings) before a network is judged failing; failMax: the most counted, so
	// it gets its share back within about 80 s of the last failure
	failHalf = 30.0
	failMin  = 4.0
	failMax  = 20.0
)

// Flow is one connection's receiving side on one network: the relay calls Got when data arrives, and the splitter
// learns from it whether the network's connections want data now (see recvRun).
type Flow struct {
	seen atomic.Bool
	run  int // ticks in a row with data (under the splitter's lock)
}

// Got marks that data arrived on the connection. Any goroutine; cheap.
func (f *Flow) Got() {
	if f != nil {
		f.seen.Store(true)
	}
}

// Flow registers a new connection's receiving side on a network; Done when the connection ends.
func (s *Splitter) Flow(name string) *Flow {
	s.mu.Lock()
	defer s.mu.Unlock()
	f := &Flow{}
	for _, l := range s.lines {
		if l.Name == name {
			if l.flows == nil {
				l.flows = map[*Flow]struct{}{}
			}
			l.flows[f] = struct{}{}
		}
	}
	return f
}

// Done forgets a connection's receiving side.
// Nets: the networks in use now.
func (s *Splitter) Nets() []Net {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]Net, len(s.lines))
	for i, l := range s.lines {
		out[i] = l.Net
	}
	return out
}

func (s *Splitter) Done(f *Flow) {
	if f == nil {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, l := range s.lines {
		delete(l.flows, f)
	}
}

// SetNets replaces the list of networks, keeping what was learned about networks that stay.
func (s *Splitter) SetNets(nets []Net) {
	s.mu.Lock()
	defer s.mu.Unlock()
	old := map[string]*line{}
	for _, l := range s.lines {
		old[l.Name] = l
	}
	var next []*line
	known, sum := 0, 0.0
	for _, n := range nets {
		if l, ok := old[n.Name]; ok {
			known++
			sum += l.cap
		}
	}
	stay := map[string]bool{}
	for _, n := range nets {
		stay[n.Name] = true
	}
	if s.gone == nil {
		s.gone = map[string]*line{}
	}
	for _, l := range s.lines {
		if !stay[l.Name] {
			l.gone = 0
			s.gone[l.Name] = l
		}
	}
	for _, n := range nets {
		if l, ok := old[n.Name]; ok {
			l.Net = n
			next = append(next, l)
			continue
		}
		if g, ok := s.gone[n.Name]; ok {
			// back within keepGone: what was learned comes back; counters and connections start afresh
			delete(s.gone, n.Name)
			next = append(next, &line{Net: n, cap: g.cap, rtt: g.rtt, answers: g.answers, busy: g.busy, mode: g.mode,
				retry: g.retry, trickled: g.trickled, slowAns: g.slowAns, slowSpd: g.slowSpd, back: !g.learning()})
			continue
		}
		// A network that joins while others are already busy starts as fast as their average: otherwise it would
		// get so few connections next to a fast network that it never shows what it can do. If it is slower, its
		// learned speed falls to what it really carries within about a minute.
		c := float64(startCap)
		if known > 0 && sum/float64(known) > c {
			c = sum / float64(known)
		}
		next = append(next, &line{Net: n, cap: c})
	}
	s.lines = next
}

// Tick is called once a second with the time since the last call: it learns each network's speed.
func (s *Splitter) Tick(seconds float64) {
	if seconds <= 0 {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	rates := make([]float64, len(s.lines))
	top := 0.0
	for i, l := range s.lines {
		rx := l.rx.Load()
		rates[i] = float64(rx-l.lastRx) / seconds
		l.lastRx = rx
		if rates[i] > top {
			top = rates[i]
		}
	}
	for name, g := range s.gone {
		g.gone += seconds
		if g.gone > keepGone {
			delete(s.gone, name)
		}
	}
	fade := math.Pow(0.5, seconds/failHalf)
	for _, l := range s.lines {
		l.failed *= fade
		l.opened *= fade
	}
	for i, l := range s.lines {
		rate := rates[i]
		l.rate = rate
		receiving, wanting := 0, 0
		for f := range l.flows {
			if f.seen.Swap(false) {
				f.run++
				receiving++
				if f.run >= recvRun {
					wanting++
				}
			} else {
				f.run = 0
			}
		}
		l.recv = receiving
		if receiving > 0 {
			l.busy += seconds
		}
		// slow, not idle: a connection on it has received data every second for a while (so it wants data now), and
		// it is far below its learned speed while another network moves data at the same time
		if wanting > 0 && l.busy > 3 && l.grace <= 0 && rate < l.cap/4 && top >= 4*idleBps && rate < top/4 {
			l.cap *= math.Pow(slowForget, seconds)
			if rate > l.cap {
				l.cap = rate
			}
			if l.cap < minCap {
				l.cap = minCap
			}
			continue
		}
		if rate < idleBps {
			continue
		}
		l.cap *= math.Pow(forget, seconds)
		if rate > l.cap {
			l.cap = rate
		}
		if l.cap < minCap {
			l.cap = minCap
		}
	}
	fastest, quickest := s.bests(false)
	for _, l := range s.lines {
		l.slowAns = l.slowToAnswer(quickest)
		l.slowSpd = !l.learning() && l.muchSlower(fastest)
	}
	s.secondChances(seconds)
	s.noteModes()
}

// secondChances gives a network that has been at a trickle for being much slower a fair share again for a while, so
// it can show that it got faster. Called with s.mu held.
func (s *Splitter) secondChances(seconds float64) {
	fastest, quickest := s.bests(false)
	for _, l := range s.lines {
		if l.grace > 0 {
			l.grace -= seconds
			if l.grace < 0 {
				l.grace = 0
			}
			continue
		}
		switch l.modeOf(fastest, quickest) {
		case "trickle: much slower":
			l.good = 0
			l.trickled += seconds
			if l.retry == 0 {
				l.retry = retryFirst
			}
			if l.trickled >= l.retry {
				l.trickled = 0
				l.retry = math.Min(2*l.retry, retryMax)
				l.grace = graceFor
				if l.cap < fastest/2 {
					l.cap = fastest / 2
				}
			}
		case "full share":
			l.trickled = 0
			// Only seconds in which it carried data count: in a quiet spell nothing is judged, so a network keeps the
			// speed a second chance lent it, and counting those seconds started the waits over after every quiet
			// minute (seen on a phone: slow mobile data got a second chance about every minute).
			if l.rate >= idleBps {
				l.good += seconds
			}
			if l.good >= goodFor {
				l.retry = 0
			}
		}
	}
}

// modeOf says how a network is treated now (the same tests as weight, for IPv4 connections).
func (l *line) modeOf(fastest, quickest float64) string {
	switch {
	case l.slowToAnswer(quickest) && !(l.rx.Load() > measured && l.cap >= fastest):
		return "trickle: slow to answer"
	case l.grace > 0:
		return "second chance"
	case l.learning():
		return "learning"
	case l.muchSlower(fastest):
		return "trickle: much slower"
	}
	return "full share"
}

// noteModes tells Note when a network's treatment changed. Called with s.mu held.
func (s *Splitter) noteModes() {
	if s.Note == nil {
		return
	}
	for _, l := range s.lines {
		if f := l.failing(); f != l.failNoted {
			l.failNoted = f
			if f {
				s.Note(fmt.Sprintf("%s: fewer new connections, many could not be opened on it (%.0f failed, %.0f opened lately)", l.Name, l.failed, l.opened))
			} else {
				s.Note(fmt.Sprintf("%s: connections open on it again", l.Name))
			}
		}
	}
	fastest, quickest := s.bests(false)
	for _, l := range s.lines {
		m := l.modeOf(fastest, quickest)
		if m != l.mode {
			s.Note(fmt.Sprintf("%s: %s (was %s; speed %.0f KB/s, answers in %.0f ms, fastest %.0f KB/s, quickest %.0f ms)",
				l.Name, m, orNew(l.mode), l.cap/1024, l.rtt*1000, fastest/1024, quickest*1000))
			l.mode = m
		}
	}
}

func orNew(m string) string {
	if m == "" {
		return "new"
	}
	return m
}

// Pick chooses the network for a new connection to an IPv6 (v6) or IPv4 address. ok is false when no network can
// reach that kind of address (an app then falls back to the other kind).
func (s *Splitter) Pick(v6 bool) (n Net, ok bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	var best *line
	total := 0.0
	fastest, quickest := s.bests(v6)
	pen := s.penalize(v6)
	for _, l := range s.lines {
		if (v6 && !l.V6) || (!v6 && !l.V4) {
			continue
		}
		w := l.share(fastest, quickest, pen)
		l.cur += w
		total += w
		if best == nil || l.cur > best.cur {
			best = l
		}
	}
	if best == nil {
		return Net{}, false
	}
	best.cur -= total
	best.conns.Add(1)
	if v6 {
		best.v6conns.Add(1)
	}
	return best.Net, true
}

// failing: many connections could not be opened on it lately, while another network opened them.
func (l *line) failing() bool {
	return l.failed >= failMin && l.failed > l.opened
}

// penalize: whether a failing network gets fewer connections now; only while another network for this kind of
// address is not failing (with all of them failing, the shares stay as they are).
func (s *Splitter) penalize(v6 bool) bool {
	for _, l := range s.lines {
		if ((v6 && l.V6) || (!v6 && l.V4)) && !l.failing() {
			return true
		}
	}
	return false
}

// share: weight, cut to a trickle of it while the network is failing (and pen says another one is not).
func (l *line) share(fastest, quickest float64, pen bool) float64 {
	w := l.weight(fastest, quickest)
	if pen && l.failing() {
		w /= trickle
	}
	return w
}

// measured: a network has carried enough to have shown its speed (before that it is never cut to a trickle).
const measured = 2 << 20

// learning: it has not shown its speed yet (its speed is only the guess it started with).
func (l *line) learning() bool {
	return !l.back && l.rx.Load() <= measured && l.busy < judged
}

// bests: the highest learned speed and the quickest answer time among the networks for this kind of address. A
// network still learning does not count for the fastest: its speed is a guess (1 MB/s or the others' average), and
// other networks were judged "much slower" than that guess (seen on a phone: each time mobile data came back, Wi-Fi
// at a measured 54 KB/s was cut to a trickle next to mobile's guessed 1024 KB/s).
func (s *Splitter) bests(v6 bool) (fastest, quickest float64) {
	for _, l := range s.lines {
		if (v6 && !l.V6) || (!v6 && !l.V4) {
			continue
		}
		if l.cap > fastest && !l.learning() {
			fastest = l.cap
		}
		if l.answers >= answersNeeded && (quickest == 0 || l.rtt < quickest) {
			quickest = l.rtt
		}
	}
	return
}

// muchSlower: its learned speed is far below the fastest network's. A network already judged much slower stays so
// until it reaches slowPartLeave of the fastest (see line.slowSpd).
func (l *line) muchSlower(fastest float64) bool {
	part := slowPart
	if l.slowSpd {
		part = slowPartLeave
	}
	return l.cap < part*fastest
}

// slowToAnswer: it takes far longer than the quickest network to open a connection. A network already judged slow
// to answer stays so until it answers clearly quicker (see line.slowAns).
func (l *line) slowToAnswer(quickest float64) bool {
	times, least := slowAnswer, slowAnswerMin
	if l.slowAns {
		times, least = slowAnswerLeave, slowAnswerLeaveMin
	}
	return l.answers >= answersNeeded && quickest > 0 && l.rtt > times*quickest && l.rtt-quickest > least
}

// weight is a network's share of new connections: its learned speed, or a trickle when it has shown that it is far
// slower than the fastest network, or far slower to answer.
func (l *line) weight(fastest, quickest float64) float64 {
	// what a new connection can expect on it: its weight shared with the connections receiving on it now. A network
	// busy with big downloads gets fewer new connections than an idle one as fast (connections differ hugely in size,
	// so where the few big ones landed decided most of the traffic). Half weight per receiving connection: they do
	// not all want its full speed. For every kind of weight, a trickle too: with both networks equally busy, a
	// trickle left unshared grew to a quarter of new connections (tests, 25 December).
	return l.baseWeight(fastest, quickest) / (1 + 0.5*float64(l.recv))
}

func (l *line) baseWeight(fastest, quickest float64) float64 {
	if l.slowToAnswer(quickest) && !(l.rx.Load() > measured && l.cap >= fastest) {
		// (a network proven the fastest by what it carried keeps its share however long it takes to answer)
		return fastest / trickle
	}
	if l.learning() {
		// not shown its speed yet: at least a fifth of new connections, so it gets the chance
		return math.Max(l.cap, fastest/4)
	}
	if l.muchSlower(fastest) {
		return fastest / trickle
	}
	return l.cap
}

// Answered records how long a network took to open a connection (TCP handshake): the time web pages wait on it.
func (s *Splitter) Answered(name string, d time.Duration) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, l := range s.lines {
		if l.Name == name {
			t := d.Seconds()
			l.answers++
			l.opened++
			if l.rtt == 0 {
				l.rtt = t
			} else {
				l.rtt = 0.7*l.rtt + 0.3*t
			}
		}
	}
}

// Failed records that a connection could not be opened on a network although another network then opened it (the
// address was reachable; the fault was this network's).
func (s *Splitter) Failed(name string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, l := range s.lines {
		if l.Name == name {
			l.failed = math.Min(l.failed+1, failMax)
		}
	}
}

// Ranked lists the networks for this kind of address, best first (quick to answer, then fast): for what must not
// wait on a slow network, such as DNS questions.
func (s *Splitter) Ranked(v6 bool) []Net {
	s.mu.Lock()
	defer s.mu.Unlock()
	fastest, quickest := s.bests(v6)
	pen := s.penalize(v6)
	var ls []*line
	for _, l := range s.lines {
		if (v6 && l.V6) || (!v6 && l.V4) {
			ls = append(ls, l)
		}
	}
	sort.SliceStable(ls, func(i, j int) bool {
		if pen {
			if fi, fj := ls[i].failing(), ls[j].failing(); fi != fj {
				return !fi
			}
		}
		si, sj := ls[i].slowToAnswer(quickest), ls[j].slowToAnswer(quickest)
		if si != sj {
			return !si
		}
		return ls[i].share(fastest, quickest, pen) > ls[j].share(fastest, quickest, pen)
	})
	out := make([]Net, len(ls))
	for i, l := range ls {
		out[i] = l.Net
	}
	return out
}

// Counter returns the byte and connection counters of a network, for the connection that was given to it.
func (s *Splitter) Counter(name string) (rx, tx, active *atomic.Int64) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, l := range s.lines {
		if l.Name == name {
			return &l.rx, &l.tx, &l.active
		}
	}
	var a, b, c atomic.Int64 // a network that left meanwhile: count into nothing
	return &a, &b, &c
}

// Stats reports every network.
func (s *Splitter) Stats() []Stat {
	s.mu.Lock()
	defer s.mu.Unlock()
	total, fastest, quickest := 0.0, 0.0, 0.0
	for _, l := range s.lines {
		if l.cap > fastest && !l.learning() {
			fastest = l.cap
		}
		if l.answers >= answersNeeded && (quickest == 0 || l.rtt < quickest) {
			quickest = l.rtt
		}
	}
	pen := s.penalize(false)
	for _, l := range s.lines {
		total += l.share(fastest, quickest, pen)
	}
	out := make([]Stat, 0, len(s.lines))
	for _, l := range s.lines {
		st := Stat{Name: l.Name, Rx: l.rx.Load(), Tx: l.tx.Load(), Active: l.active.Load(), Conns: l.conns.Load(), V6: l.v6conns.Load(), Cap: l.cap, RTT: l.rtt}
		if total > 0 {
			st.Share = l.share(fastest, quickest, pen) / total
		}
		out = append(out, st)
	}
	return out
}
