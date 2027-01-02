# NetMerge for Android

Uses Wi-Fi and mobile data at the same time on an Android phone, the way NetMerge merges a PC's connections. The app
runs a VPN on the phone that catches every app's traffic; each **new connection** goes out on Wi-Fi or mobile data,
more of them on the faster one. Downloads, app stores, browsers and streaming open many connections and get faster;
one single connection still uses one network.

**Status: public beta, close to its first full release** ([latest release](https://github.com/nisar87/netmerge-android/releases);
install the APK from there; NetMerge offers each new version itself, also with a notification). Not on Google Play. Android 10 or newer; targets Android 16 and
supports 16 KB memory pages (both needed for Google Play). Tested on ten real phone models: Galaxy S26 Ultra (every
feature, real mobile data), and in Firebase Test Lab a Galaxy S22, Galaxy A10, Pixel 8a, Pixel 10 Pro, Motorola razr plus 2024,
Oppo, Xiaomi 14, Sony Xperia 1 V and Nothing Phone (4a) (Android 10 to 16), plus virtual phones on Android 10 and 14. Measured on the Galaxy S26 Ultra: about +38% for downloads with many connections
when both networks are fast; a network dropping mid-download stalls it for under 1 s. Test by test:
[docs/test-results.md](docs/test-results.md); first measurements and costs: [docs/feasibility-results.md](docs/feasibility-results.md).

## Features

- **Merging:** each new connection goes out on Wi-Fi or mobile data, more of them on the faster one and on the one
  with room to spare; NetMerge learns each network's speed and how quickly it answers, and remembers it when Wi-Fi drops
  and comes back. A very slow mobile network, or one where connections keep failing, gets almost nothing, so web pages
  are not held up by it.
- **Dropouts:** when a network leaves, its connections close at once and apps carry on over the other one.
- **Fast download:** share a link to "Download with NetMerge" (or paste it on the Speed tab) and one big file comes
  over Wi-Fi and mobile data at the same time, in pieces, into Downloads; idle connections take over the back part of
  the slowest piece at the end, so a slow network does not hold up the finish. Follows the mobile data limits and the
  roaming setting; servers that do not allow pieces get a normal download on one network.
- **Home:** a speed dial with the combined download in the middle and a ring showing each network's share; download
  and upload shown apart; each network's own graph and share, and for mobile data its type (2G to 5G) and signal bars;
  upload, peak, downloaded, running time, mobile data and ads blocked today.
- **Home-screen widget** in three sizes (1x1, 2x1, 3x2): merging on or off with one tap, the speed now, each network's
  share and the mobile data used today and this month.
- **Speed test, built in:** Wi-Fi alone, mobile data alone, then both together, download and upload, with 16
  connections at once (enough to show what merging adds); says how much mobile data it used.
- **Mobile data under control:** only when it helps (let go after a quiet minute, back for big downloads); a daily
  limit and a monthly limit from your billing day, with notices at 75% and 90%; never while roaming unless allowed; a
  notice when merging has used a lot of mobile data without a limit set. While Wi-Fi is up, Android sees merging as Wi-Fi
  (not metered), so photo backup, Play Store updates and other Wi-Fi-only syncs run; part of such an upload may go over
  mobile data, within your limits.
- **Ad and tracker blocking:** block lists (HaGeZi) for every app while NetMerge is on; ads and trackers, a stronger
  list, malware and phishing; an allow list.
- **Battery guard:** merging pauses at a battery level you choose (apps keep the normal network) and starts again by
  itself once charged to a second level.
- **Works on more networks:** home network devices (printer, TV, router) are always reached over Wi-Fi; a DNS question
  with no answer in 1.5 s is asked again on the other network; IPv6-only mobile networks (464XLAT) are supported.
- **Apps left out of merging**, for apps that do not work with a VPN.
- **Starts by itself** after a restart with Android's Always-on VPN; a **quick settings tile**; a notification with the
  live speed; Home says why merging did not start when Android refused it.
- **Ready for other languages:** every text is in `strings.xml`, right-to-left layouts included; see
  [docs/translating.md](docs/translating.md). English only for now.
- **Your traffic is yours:** it goes straight out on your own networks, never through a server of ours; no account,
  no ads, no tracking.
- **Diagnostics** (a switch, on by default, on the welcome screen and in Settings), so bugs on other people's phones
  can be found and fixed: see [Diagnostics](#diagnostics).

## Screenshots

Version 0.2.0-beta.33 on an Android 15 emulator (a full-size phone), 25 December 2026. The emulator's two networks are
very fast and share one host, so its speeds are higher than a phone's; the status bar is fixed for the pictures. Taken
by `.github/workflows/screenshots.yml`.

| Home, merging | Each network | Home, off |
| --- | --- | --- |
| <img src="docs/screenshots/home-merging.png" width="240"> | <img src="docs/screenshots/home-networks.png" width="240"> | <img src="docs/screenshots/home-off.png" width="240"> |

| Speed test | Fast download | Ad blocking |
| --- | --- | --- |
| <img src="docs/screenshots/speed-test-result.png" width="240"> | <img src="docs/screenshots/fast-download.png" width="240"> | <img src="docs/screenshots/blocking.png" width="240"> |

| Settings | Data limits | Dark mode |
| --- | --- | --- |
| <img src="docs/screenshots/settings.png" width="240"> | <img src="docs/screenshots/settings-limits.png" width="240"> | <img src="docs/screenshots/home-merging-dark.png" width="240"> |

The home-screen widget at its three sizes (1x1, 2x1, 3x2):

<img src="docs/screenshots/widget-tiny.png" height="90"> <img src="docs/screenshots/widget-small.png" height="90"> <img src="docs/screenshots/widget-large.png" height="150">

More in [docs/screenshots](docs/screenshots): the welcome screen, the rest of the settings, battery, and dark mode.

### Video

An earlier version (0.2.0-beta.4) on a real Galaxy S26 Ultra, 14 November 2026, in a room with slow Wi-Fi (about
6–9 Mbps) and a weak mobile signal: what matters is both networks working at once. The screens have changed since
(above).

<img src="docs/media/netmerge-demo.gif" width="300" alt="Merging turned on, a download running over both networks, then each screen">

The full video, 48 seconds: [docs/media/netmerge-demo.mp4](docs/media/netmerge-demo.mp4).

## Diagnostics

With **Send diagnostics** on (the default; off in Settings or on the welcome screen), NetMerge sends a small report
every 6 hours or so, on Wi-Fi only (sent over Wi-Fi directly, also while merging):

- NetMerge's own event log: starts and stops, network changes, mobile data held or let go, battery pauses, and what
  each network carried (every 2 s while data moves, once a minute otherwise), with any IP address replaced by `<ip>`;
- its settings (apps left out and allowed sites as a count, not by name);
- the phone's make, model and Android version, NetMerge's version, and a random number made at install that tells one
  phone's reports from another's;
- after a crash: where in NetMerge it crashed, sent at the next start.

Never sent: the sites or apps you use, addresses, your traffic, your name or account, any phone identifier. Reports go
to the project's own Firebase database (`netmerge-app`), which the app may only add to: it cannot read anything back,
not even its own reports ([diagnostics/firestore.rules](diagnostics/firestore.rules)). Turning it off deletes a crash
report that has not gone out yet.

## What is in it

| Part | What it does |
| --- | --- |
| `engine/` (Go, built with gomobile) | The VPN's packet engine (tun2socks / gVisor) and the splitter that picks a network per connection (`split/`, unit-tested) |
| `app/` | The app: screens, settings, the VPN service, quick settings tile, widget, fast download |
| `probe/` | A separate test app that behaves like any app (pages, downloads, battery and long-run tests) |
| `ci/` | What runs on the emulators for every change |

The splitter learns each network's speed from what it carries and how long it takes to answer a new connection, keeps
it while idle (and for 15 minutes after the network leaves), gives a network that has not shown its speed a fair chance
(for 20 s at most), and gives a network far slower than the fastest, far slower to answer, or where connections keep
failing, only a trickle of new connections. A network busy with downloads gets fewer new connections than an idle one as
fast. Only connections that keep receiving data count when judging a network slow, not quiet ones (push, chat). DNS
questions go to the best network first, and again to the other one when unanswered. When a network leaves, its
connections are reset at once so apps reconnect on the one that works.

## How it is tested

Latest results, test by test: **[docs/test-results.md](docs/test-results.md)**.

1. `go test ./split ./tun ./dnsblock` for the engine.
2. Every change runs on Android emulators (API 34 and 35) with Wi-Fi and mobile data: both networks, merged pages and
   downloads, Wi-Fi switched off mid-download, mobile data on demand, daily limit, roaming, apps left out, battery
   guard, the tile, the widget, ad blocking, the speed test, fast download (also with slow mobile data), home network
   addresses, no IP address in the log, the release build, and the engine's 16 KB page alignment.
3. Firebase Test Lab runs the app on real phones of other makers (Samsung, Google, Motorola, Oppo, Xiaomi) and virtual
   ones, weekly and by hand (`.github/workflows/testlab.yml`).
4. A real phone (Galaxy S26 Ultra, Android 17) runs every feature over adb: speed, dropouts, battery guard, ad
   blocking, restart with Always-on VPN, hours-long runs.

Releases are signed with the private release key (kept in the repository's encrypted secrets; see
`.github/workflows/release.yml`), so each beta installs over the last one with settings kept. Test builds from CI are
signed with a public test key (`app/test-signing.jks`): a phone with a test build must uninstall it once before
installing a release.
