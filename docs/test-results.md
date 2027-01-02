# Test results

Where NetMerge for Android stands, test by test. Real-phone tests as of 13 November 2026 (0.2.0 beta); emulator and
engine tests as of 25 December 2026 (0.2.0-beta.33, the newest release on GitHub). Features added since 25 December
(fast download, the widget, the monthly limit, the new settings) have passed the emulator tests below and are being
watched in diagnostics before the first full release.

| Where | What | Result |
| --- | --- | --- |
| Galaxy S26 Ultra, Android 17 (the owner's phone, over adb) | Every feature, real Wi-Fi and real mobile data | All pass after the fixes below |
| Firebase Test Lab, 9 real phones of other makers + 2 virtual | Start, VPN, pages through it, stop, screens | All pass (Galaxy A10 after a fix) |
| Android emulators, API 34 and 35 | Full suite on every change | All pass |
| Unit tests (Go engine) | Splitter, DNS blocking | All pass |

## On a real phone: Galaxy S26 Ultra, Android 17

Run from a PC over adb (scripts in `E:\NetMerge\tools\jobs` on the test PC), 12–13 November 2026.

| Test | Result |
| --- | --- |
| Clean install of the release build (R8, 15 MB arm64) | Pass |
| Start, stop, 20 fast start/stop in a row | Pass |
| Speed, Wi-Fi alone / mobile alone / merged (20 s, 16 connections) | Wi-Fi 56–63 Mbps, mobile 13–14 Mbps, merged 61–65 Mbps (slow mobile that night; +38% earlier with fast mobile) |
| Upload: what the app shows against what really left | Peak 74 Mbps shown, 68 Mbps real (the false spike is gone) |
| Wi-Fi off 15 s during a download | Longest stall 0.4 s |
| Mobile data off 15 s during a download | Longest stall 0.5 s |
| Wi-Fi off and on 6 times in 2 minutes | Longest stall 0.5 s |
| Mobile data off and on 4 times | Longest stall 0.3 s |
| Both off, airplane mode on and off | Pages open again |
| Screen off, Doze, system kills background apps | Merging continues |
| App force-stopped | VPN closes, internet works (no dead VPN) |
| Mobile data only when it helps | Let go after a quiet minute, back for downloads |
| Daily limit | Stops mobile data, pages keep working |
| Apps left out of merging | Their traffic bypasses NetMerge |
| Battery guard (level set over adb) | Paused at 20% (VPN closed, internet works), still paused at 40%, back at 55% |
| Ad blocking: lists, blocking on/off | Ad names blocked, normal sites open; off undoes it |
| Ads in Chrome (cnn.com) | 144 of 352 look-ups blocked, page loads |
| Private DNS set to a fixed provider | Pages work (blocking cannot work then: Android's limit) |
| Restart with Always-on VPN | NetMerge starts by itself, pages work through it |
| Quick settings tile, tapped on the panel | Starts and stops merging |
| 30 rounds of web pages, 64 connections at once, YouTube 60 s, IPv6 | All pass |
| 10 minutes of normal use | No failed page; no memory or connection leak (heap about 33 MB) |
| Rotation and app switching while merging | No crash, merging continues |
| Built-in speed test | Wi-Fi, mobile and both together measured |
| Web pages with very slow mobile data, merged against Wi-Fi alone | First 4 pages slower while NetMerge learns, then as fast as Wi-Fi alone (1.4–1.6 s) |
| Screens in light, dark and the largest font | Correct |
| 3 hours of use (11 November) | No leaks |

## On other phones: Firebase Test Lab

Project `netmerge-tests`, workflow `.github/workflows/testlab.yml` (weekly and by hand). The phones there have Wi-Fi
only, so the test (`probe/.../DeviceSmokeTest.kt`) checks the app, not merging: NetMerge opens, Android's VPN question
is answered, the VPN comes up, pages open through it, each screen is photographed, merging stops, pages still open.

| Phone | Android | Result |
| --- | --- | --- |
| Samsung Galaxy S22 (SC-51C) | 16 | Pass |
| Google Pixel 8a | 15 | Pass |
| Motorola razr plus 2024 | 14 | Pass |
| Oppo CPH2195 | 13 | Pass |
| Virtual phone | 10 | Pass |
| Virtual phone | 14 | Pass |
| Xiaomi 14 | 15 | Pass (13 November; the first run failed in the test, not the app: HyperOS blocked the test app from opening NetMerge, so the test now opens it the way a person does) |
| Google Pixel 10 Pro | 16 | Pass (14 November) |
| Sony Xperia 1 V | 14 | Pass (14 November) |
| Nothing Phone (4a) | 16 | Pass (14 November) |
| Samsung Galaxy A10 (32-bit Android) | 10 | Pass (15 November; on 14 November merging could not start: no engine for 32-bit ARM, fixed in 0.2.0-beta.5) |
| OnePlus 11 5G | 14 | Not run: no phone free in Test Lab within an hour, twice |

## Emulators, on every change

`ci/emulator.sh` on API 34 and 35 with Wi-Fi and mobile data: both networks up, connections on each network, a merged
download, Wi-Fi dropped mid-download (fails on a stall of 5 s or more), mobile data on demand, daily limit, roaming (when
the emulator can fake it), apps left out, battery guard, the tile, ad blocking, the speed test, the release build (one
VPN service only), screenshots. The engine library's 16 KB page alignment is checked on every build.

Added in December: fast download (`ci/fastdownload.sh`: Wi-Fi alone against both networks, file size, both networks
used, a slow mobile network not holding up the end, no link or file name in the log), the widget (`ci/widget.sh` and
`WidgetTest`: registered, its button starts and stops merging, every size and state at normal and double font size),
the review checks (`ci/review.sh`: stats lines thinned while idle, daily limit notice, home network addresses only on
Wi-Fi, the VPN permission refused, Android's metered state), privacy (`ci/privacy.sh` and `PrivacyTest`: no IP address in
the log), the Check summary (`CheckSummaryTest`) and the billing month (`MonthlyLimitTest`). Engine tests cover quiet
connections, load, failure counting, a network coming back, the IPv6 hiding, the DNS retry, 8 KB DNS buffers and resets.

On the emulator, fast download with both networks ran at 148–355 Mbps against 81–168 Mbps on Wi-Fi alone; with mobile
data held at 8 Mbps it finished in 6.5–13.5 s instead of about 30 s. Both emulator networks share the same host, so a
phone gains less.

Screenshots for the README come from `.github/workflows/screenshots.yml` (a full-size emulator, light and dark).

## Bugs the tests found (all fixed)

| Bug | Found by | Fix |
| --- | --- | --- |
| After a restart with Always-on VPN the phone had no internet | Phone test | A leftover test VPN service was removed from the release |
| Pause for the battery left a VPN that carried nothing | Emulator | The engine closes the VPN fully when it stops |
| Very slow mobile data: websites did not open while merging | The owner, on the phone | Slow-to-answer and slow-but-busy networks get a trickle; DNS goes to the best network |
| First fix too eager: Wi-Fi cut when mobile answered quicker | Phone test | Judged after 3 answers, 4x and 0.3 s slower; never the proven fastest network |
| Mobile data coming back on demand got almost no connections | Emulator | Failed connections no longer count as slow answers |
| The tile could stop merging but not start it | Phone test | Falls back to the app's screen |
| False speed spike during uploads | The owner, on the phone | Upload buffering limited; speed over real elapsed time |
| Speed test: mobile data not woken in time; mobile data used over-counted | Phone test | Waits up to 30 s more; counts only mobile bytes |
| Home said to turn on mobile data that was only asleep | Phone test | Reads the phone's mobile data setting |
| Each stop was logged (and reported) twice | Diagnostics | A stop followed by the service's end is logged once |
| With a large font the dial's numbers overlapped; title, tab names and a button were cut | The owner, on a Galaxy S25 Ultra | Dial text sized from the dial; header stacks; emulator screenshots at 130% font and 115% screen zoom on every change |
| A test build could not be updated to a release | The owner | Expected: different keys. Release notes say to uninstall a test build once |
| On a Galaxy A10 (32-bit Android 10) merging could not start: no engine for its processor type | Test Lab, 14 November | The engine is built for armeabi-v7a too; CI checks all three types; a missing engine says so instead of failing silently |
| When Wi-Fi left and came back within a second, the same connections were closed and counted again (38 drops for about 13) | Diagnostics, 18 November | A closed connection is forgotten at once; an engine test changes networks five times in a row |
| Wi-Fi cut to a trickle stayed there for hours next to slower mobile data: it only got long quiet connections, so it never showed it was fast again | Diagnostics, 26 November | A network at a trickle gets a 15 s second chance after 30 s, then after 1, 2, 4 ... up to 10 min while it stays slow; the same networks told again are logged once |
| "Low on memory" was logged about 20 times in 3 minutes on a Galaxy A7 2018, burying the rest of the log; a speed test's Wi-Fi failed with "Binding socket ... EPERM" and the log could not say why | Diagnostics, 27 November | One memory line per level change or 10 min, with the count and NetMerge's own memory (ci/memory.sh); a bind failure in the speed test logs what Android says about that network |
| Wi-Fi was lost and back a second later every few minutes for over 3 hours of merging (488 connections closed); the log could not say why | Diagnostics, 28 November | Not a NetMerge bug as far as known; since beta.14 a lost network logs how long it was up, its last signal strength and whether the screen was on. That showed (1 December, beta.16): always with the screen off and a strong signal (about -30 dBm), up 4 to 15 minutes each time, while the night before Wi-Fi stayed up 8 hours, so the phone or router, not weak reception. Since beta.17 the log also says the Wi-Fi band and standard ("on 5 GHz"), to see whether the router moves the phone between bands. It does not (10 December, beta.19: lost every 6 to 10 minutes, always 5 GHz Wi-Fi 6, -38 to -46 dBm, screen off); since beta.20 the lost line also says whether the phone was in Doze or power saving |
| With Wi-Fi without IPv6, every minute the log had a "connections that failed" line for IPv6 lookups NetMerge answers on purpose (since beta.15), so real failures were harder to see | Diagnostics, 1 December | Counted in the engine stats ("v6hidden") instead; an engine test checks it is never logged as a failure |
| Leaving the Ad blocking screen while "Update lists now" was still downloading: the new lists were saved but not loaded until the next start | Diagnostics, 7 December | Downloading and loading the lists finishes even after the screen is left, and only one download runs at a time; the log says when an update was asked from the screen (beta.18) |
| The speed test said "upload failed: SocketTimeoutException" and 0.0 up on slow uplinks: upload requests of 256 KB on 8 connections never finished within the test | Diagnostics, 8 December (two phones, every test) | Requests start at 64 KB; the server gets 20 s to answer; uploads under way at the end get up to 6 s more and count, over the time they took. The emulator cannot slow its uplink (its network speed setting did not reach Wi-Fi), so this is checked by the next diagnostics; ci/speedtest.sh checks fast lines still measure. A test stopped before any result now logs why instead of an empty line |
| A connection that failed on the network NetMerge picked was often never tried on the other one: the app waited 5 s and got a failure while the other network worked ("tcp.allfailed" with failures on one network only, most such minutes in a month of reports) | Diagnostics, 10 December | A failed connection is tried on every other network, best first, before the app is told; an engine test checks both networks are tried |
| When an app opened thousands of connections that timed out on both networks (about 5400 in one minute), each waited up to 10 s holding memory: the engine's heap went from 29 MB to 391 MB, 686 goroutines | Diagnostics, 13 December (one phone) | At most 256 app connections wait for their dial at once; more are refused at once and counted as "tcp.busy"; the stats show how many are waiting ("dialing"); an engine test checks the limit |
| A network answering new connections at about 4 times the quickest one's time went between a trickle and a full share every few seconds to minutes ("slow to answer" / "full share" many times an hour), so its share of new connections swung between about 40% and 3% | Diagnostics, 14 December (two phones) | A network judged slow to answer gets its share back only when it answers in under 3 times the quickest one's time (and less than 0.2 s slower); an engine test checks it does not flap |
| A much slower network went between a trickle and a full share about every minute: a quiet spell after its second chance left it at the share the chance lent it, and that counted as a success, so the waits between chances started over at 30 s | Diagnostics, 15 December (one phone) | Only seconds in which a network carries data count towards a good spell; an engine test checks the waits keep growing through quiet spells |
| Each time mobile data came back after a drop, Wi-Fi was cut to a trickle for about 30 s: it was judged "much slower" than mobile's guessed starting speed (1 MB/s), not its measured one | Diagnostics, 16 December (one phone) | Only networks that have shown their speed count as the fastest; an engine test checks a returning network's guess does not trickle the other |
| A network at about 15% of the fastest one's speed went between "much slower" (a trickle) and a full share every 2 to 4 seconds, 16 times in two minutes | Diagnostics, 23 December (one phone) | A network judged much slower gets its share back only when it reaches 20% of the fastest one's speed; an engine test checks it does not flap |

| Fast, idle Wi-Fi was cut to a trickle next to a download on mobile data: its quiet open connections (push, chat) counted as wanting data and getting none | Network review, 25 December | Only connections receiving data 3 seconds in a row count; an engine test checks the case |
| Wi-Fi lost for a second came back as a new network and had to learn its speed again | Network review, 25 December | What was learned is kept for 15 minutes; an engine test |
| A Wi-Fi blip showed IPv6 again for a moment, so apps' new connections went to mobile data alone | Network review, 25 December | IPv6 stays hidden 15 minutes after the last network without it left |
| Diagnostics reports were never sent while merging: Android counted NetMerge's own VPN as metered | Network review, 25 December | Sent straight over Wi-Fi; the VPN is metered only while mobile data is part of the merge |
| Photo upload (set to Wi-Fi only) never ran while merging: with "only when it helps" on, NetMerge told Android the connection was always metered | The owner, 2 January 2027 | While Wi-Fi is up, Android is told the VPN is Wi-Fi (beta.36); `ci/review.sh` checks it with both settings |
| The log held only about 10 minutes of merging: a 700-byte stats line every 2 s | Network review, 25 December | Stats only when something changed (once a minute otherwise), 1 MB files |
| A network at 5% of the other's speed got 26% of new connections when both were busy | Tests, 25 December | Load counts for a trickle too; an engine test |
| IPv6 stayed hidden until the next network change, not 15 minutes | Tests, 25 December | Checked every second while hidden; an engine test |
| At a Wi-Fi blip with no network for 1-2 s, IPv6 was shown to apps, which then failed to reach IPv6 addresses on Wi-Fi alone | Diagnostics, 28-30 December (beta.34) | No networks changes nothing (beta.35); an engine test |
| Mobile data, held while Wi-Fi was gone, was let go the moment Wi-Fi came back, closing the connections apps had just opened on it | Diagnostics, 28-30 December (beta.34) | The quiet minute starts when Wi-Fi is back (beta.35) |

## Not tested yet

- Roaming abroad on a real phone (the emulator cannot fake it).
- Battery cost on demand against always on (needs about 80 minutes unplugged).
- Phones from people other than the owner (the closed test before Google Play).
