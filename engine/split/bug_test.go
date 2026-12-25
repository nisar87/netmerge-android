package split

import "testing"

// BUG (beta.26 load-aware weight): the load divisor cap/(1+0.5*receiving) applies only to a network at a full share;
// a trickle (fastest/32) ignores load. With BOTH networks equally busy, the much slower network's share grows with
// the load instead of staying a trickle.
func TestTrickleStaysATrickleWhenBothAreEquallyBusy(t *testing.T) {
	var s Splitter
	s.SetNets([]Net{{Name: "wifi", V4: true}, {Name: "mobile", V4: true}})
	{
		wrx, _, _ := s.Counter("wifi")
		mrx, _, _ := s.Counter("mobile")
		for i := 0; i < 25; i++ {
			wrx.Add(8_000_000)
			mrx.Add(400_000)
			s.Tick(1)
		}
	} // mobile at 5% of Wi-Fi: a trickle
	var fs []*Flow
	for i := 0; i < 20; i++ {
		fs = append(fs, s.Flow("wifi"), s.Flow("mobile"))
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
	// 20 receiving connections on each: Wi-Fi 8/11 = 0.73 MB/s, mobile's trickle 0.25 (unchanged by its own load)
	if sh := shareOf(&s, "mobile"); sh > 1.0/16 {
		t.Fatalf("much slower mobile share %.2f with both networks equally busy, want a trickle (about 1/33)", sh)
	}
}
