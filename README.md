<p align="center">
  <img src="docs/images/icon.png" width="96" height="96" alt="TorTube icon" />
</p>

<h1 align="center">TorTube</h1>

<p align="center">
  <strong>Server-free P2P torrent search and instant Direct Play streaming on Android, powered by a native Rust BitTorrent engine and built-in mpv player.</strong>
</p>

<p align="center">
  <a href="https://github.com/karmugilen/TorTube/releases/latest"><img src="https://img.shields.io/github/v/release/karmugilen/TorTube?style=flat-square&color=E5B946" alt="Latest release"></a>
  <a href="https://github.com/karmugilen/TorTube/releases"><img src="https://img.shields.io/github/downloads/karmugilen/TorTube/total?style=flat-square&color=success" alt="Downloads"></a>
  <a href="https://github.com/karmugilen/TorTube/stargazers"><img src="https://img.shields.io/github/stars/karmugilen/TorTube?style=flat-square&color=yellow" alt="GitHub stars"></a>
  <a href="https://developer.android.com"><img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 8.0+"></a>
  <a href="engine-rs"><img src="https://img.shields.io/badge/Engine-Rust-B7410E?style=flat-square&logo=rust&logoColor=white" alt="Rust engine"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT%20%2B%20MPL--2.0-blue.svg?style=flat-square" alt="License: MIT, engine MPL-2.0"></a>
</p>

<p align="center">
  <a href="#why-tortube">Why TorTube</a> ·
  <a href="#features">Features</a> ·
  <a href="#under-the-hood">Under the hood</a> ·
  <a href="#building-from-source">Build</a> ·
  <a href="#faq">FAQ</a>
</p>

<p align="center">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" width="19%" alt="Community Search: P2P search with resolution, codec, and seed counts" />
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.png" width="19%" alt="Manual Add: paste a magnet link or open a .torrent file when community search is off" />
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3.png" width="19%" alt="History: Direct Play resume and local library" />
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/4.png" width="19%" alt="Built-in player: Direct Play from RAM in mpv" />
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/5.png" width="19%" alt="Settings: opt-in or opt-out of community search anytime" />
</p>
<p align="center">
  <sub>Community Search · Manual Add · History · Built-in Player · Settings<br>
  Shown with <i>Big Buck Bunny</i> (&copy; Blender Foundation, CC BY 3.0).</sub>
</p>

---

## Why TorTube

- **Opt-in community search, zero central servers.** No backend catalog and no built-in web scrapers. Turn on Community search to find torrents shared by other users and share yours back, or turn it off anytime in Settings to add magnet links and `.torrent` files manually.
- **Peak seed counts & video clarity.** While videos play, TorTube probes real resolution (`4K`, `1080p`, `720p`), codec (`H.265`, `H.264`, `AV1`), HDR, audio languages, subtitles, and live seed counts, keeping the highest seed count seen across peers.
- **100 MB rolling catalog.** Lightweight text entries let each device hold up to 100 MB of catalog history (~200,000+ entries), automatically removing the oldest entries when full.
- **Watch immediately with Direct Play.** Tap any result, paste a magnet, or open a `.torrent` file to stream straight from a bounded RAM cache in the built-in `mpv` player with no full download required.
- **Seeking that keeps up.** Jump anywhere in a video and the Rust engine fetches the new playhead first, hedges slow blocks to faster peers, and pulls MP4/MKV keyframes ahead.
- **Phones, tablets, and Android TV.** Adaptive layouts, split-screen tablet player, D-pad Leanback navigation, and Material 3 AMOLED design.
- **Private by design.** No ads, no accounts, no analytics, and no central tracking. Mesh search uses a daily-rotating ephemeral ID and anonymous search frames so relays cannot build a per-device history.
- **GitHub release checker.** Checks GitHub Releases on launch (and manually in Settings → About) and opens the release page when a new version is available.

---

## Features

### Community Search & P2P Mesh (v2)
- **Opt-in / Opt-out anytime:** Choose at first launch or toggle **Community search** in Settings → Network. When off, search is disabled and replaced with a clean **Add torrent manually** screen.
- **Server-free P2P discovery:** Devices connect across Wi-Fi and mobile networks (4G/5G CGNAT) over sharded WebTorrent WSS rooms, direct encrypted WebRTC DataChannels, LAN direct mesh boost on the same Wi-Fi, DHT, UDP/TCP, and local discovery.
- **Fast on-disk catalog & delta sync:** Stores up to 100 MB (~200,000+ entries) in an on-disk SQLite FTS4 database with Bloom + Zstd delta sync, 20-byte digest fast-path, and XOR-sharded eviction so peers collectively retain a wider catalog.
- **Search privacy:** Daily-rotating ephemeral mesh IDs and anonymous search frames keep public relays from correlating searches to a device.
- **Rich media badges:** Displays probed resolution (`4K`, `1080p`, `720p`), codec (`H.265`, `H.264`, `AV1`, `VP9`), `HDR`, audio languages, subtitles, and peak seed counts (`▲`).
- **Hide / Report:** Hide any result locally and block its hash from your relay.
- **Battery-aware mesh:** Adaptive background governor and bounded wake locks keep battery use low; stopping from the notification cleanly closes the app and restores the mesh on reopen.

### Built-in Player & Direct Play
- **Direct Play from RAM:** Streams directly from a bounded RAM cache plus a small verified startup cache so large videos play smoothly without filling device storage.
- **Built-in `mpv` + FFmpeg player:**
  - Buffered-range seek bar with seek-first prefetching and Ambient Mode header glow.
  - Touch gestures: swipe left for brightness, right for volume, sideways to seek, double-tap to skip, hold for 2× and slide for 0.25×–4× speed.
  - Audio & subtitle track picker, aspect ratio modes (Best fit, Crop, Stretch, 16:9, 4:3), rotation lock, Picture-in-Picture, and episode next/previous.
  - Audio focus & media controls: pauses automatically on calls or unplugged headphones/Bluetooth, responds to headset and lock-screen controls, and matches the display refresh rate seamlessly on Android 11+.
  - Built from source as LGPL libraries; versions and licenses in [NOTICE.md](NOTICE.md).
- **Predictive instant-start & continuity:** Prefetches the opening of top results and auto-saves your exact playback position every 20 seconds (10 seconds in PiP), with Android Baseline Profiles for faster startup and smoother scrolling.

### Modern BitTorrent Engine (`engine-rs`)
- Native Rust engine supporting BitTorrent v1 & v2 (BEP 52), BEP 55 hole punching over IPv4 & IPv6, WebTorrent, WebSeeds (`url-list`), DHT, PEX, LSD, uTP, and MSE/PE encryption.
- Live swarm insights: offline DB-IP world map of peer countries, piece heat grid, and protocol breakdown.

---

## Under the hood

```
┌─────────────────────────────────────────────────────────────┐
│                TorTube Android App (Kotlin)                 │
│   Jetpack Compose · Material 3 · Phone / Tablet / TV UI     │
│   Built-in mpv Player · Direct Play · Watch History         │
├─────────────────────────────────────────────────────────────┤
│             Server-Free P2P Mesh v2 (Text-Only)             │
│   Sharded WSS Rooms · Direct WebRTC DataChannels            │
│   DHT / UDP / TCP / LSD · 100 MB Rolling LRU Catalog        │
├──────────────────────────────┬──────────────────────────────┤
│                              │ in-process JNI               │
│                Torrent Engine (Rust, engine-rs)             │
│   wt-types → wt-meta → wt-wire / wt-discovery → wt-core     │
│                      → wt-engine (libengine.so)             │
│   TCP · uTP · WebRTC · DHT · PEX · LSD · BEP 55 · BEP 52    │
└──────────────────────────────┴──────────────────────────────┘
```

- **App (`android/app`, `android/core`):** Owns the Material 3 Compose UI, P2P mesh coordinator (`kar.tortube.mesh`), search (`kar.tortube.search`), foreground service, and built-in `mpv` player.
- **Rust Engine (`engine-rs`):** In-process JNI shared library (`libengine.so`) with playhead-first scheduling, seek hedging, and BitTorrent 2.0 leaf-hash verification.

### How the P2P Mesh works

```
                 Public WSS Relays (signaling only — no catalog stored)
              ┌──────────────────────────────────────────────────────────┐
              │  openwebtorrent.com · webtorrent.dev · novage.com.ua     │
              └───────────────▲──────────────────────────▲───────────────┘
                              │ WebRTC offer / answer    │
                              │ (works across 4G/5G NAT) │
                              │                          │
      ┌───────────────────────┴────────┐        ┌────────┴───────────────────────┐
      │          Phone A               │        │          Phone B               │
      │  + Add to Mesh / Plays video   │◄══════►│  Direct encrypted WebRTC       │
      │                                │ Bloom  │  DataChannel (text cards only) │
      │  Local catalog.db (SQLite FTS4)│ + Zstd │                                │
      │  (≤100 MB · ~200k cards)       │  Sync  │  Local catalog.db (SQLite FTS4)│
      └───────────────▲────────────────┘        └────────────────▲───────────────┘
                      │                                          │
                      │         Direct WebRTC / LAN / DHT        │
                      └──────────────────┐    ┌──────────────────┘
                                         ▼    ▼
                           ┌──────────────────────────────┐
                           │          Phone C             │
                           │  Searches "big buck bunny"   │
                           │  1. Instant local FTS4 hit   │
                           │  2. Parallel peer search     │
                           │  3. Dedupe by infoHash,      │
                           │     keep peak seed count     │
                           │  4. Save & relay to others   │
                           └──────────────────────────────┘
```

- **Zero central catalog:** WSS trackers only pass WebRTC handshake signals. Every card (title, magnet, probed resolution/codec/audio/subs, peak seeds) lives on peers' devices in an on-disk SQLite FTS4 catalog (`catalog.db`) synced over WebRTC using 20-byte digests and Bloom + Zstd deltas.
- **Self-sustaining gossip:** Adding a torrent (`+ Add to Mesh`) or playing a video gossips its card to online peers, so it stays searchable even after the original device goes offline.
- **Distributed resilience:** Every phone caches up to **100 MB** locally; once full, XOR-sharded eviction keeps overlapping slices across peers so the collective mesh holds far more than any single device.

More detail: [Direct Play](docs/DIRECT_PLAY.md) · [Signing](docs/SIGNING.md) · [Privacy](PRIVACY.md)

---

## Building from source

**Requirements**
- Linux and Git
- Rust via `rustup` with target `aarch64-linux-android` (and `x86_64-linux-android` for emulator builds)
- Android SDK (platforms 34 and 36, build-tools 34+) and NDK **28.2.13676358**
- Java 21
- For building native player libraries from scratch: `meson`, `ninja`, `pkg-config`, `autoconf`, `automake`, `libtool`

**Debug build**

```bash
cd android
JAVA_HOME=/usr/lib/jvm/java-21-openjdk \
  ANDROID_HOME=$HOME/Android/Sdk \
  ANDROID_NDK_HOME=$HOME/Android/Sdk/ndk/28.2.13676358 \
  ./gradlew :app:assemblePublicDebug --no-daemon
adb install -r app/build/outputs/apk/public/debug/app-public-debug.apk
```

**Tests**

```bash
cd android && ./gradlew :app:testPublicDebugUnitTest :core:test --no-daemon -x buildRustEngine
cd engine-rs && cargo test --workspace
```

---

## FAQ

<details>
<summary><strong>Does TorTube require a central server?</strong></summary>

No. TorTube has no central catalog, web scrapers, or media servers. When you opt in to Community search, peers exchange torrent titles, magnet links, and media metadata directly over the P2P mesh.
</details>

<details>
<summary><strong>Can I use TorTube without Community search?</strong></summary>

Yes. You can opt out on first launch or turn off Community search anytime in Settings → Network. TorTube then works as a standalone magnet and `.torrent` Direct Play player.
</details>

<details>
<summary><strong>Will Direct Play fill up my storage?</strong></summary>

No. Direct Play streams from a bounded RAM cache and keeps only a small verified startup cache on disk. The P2P catalog is capped at 100 MB and automatically removes the oldest entries when full.
</details>

<details>
<summary><strong>Does it collect any data?</strong></summary>

No. There are no ads, accounts, analytics, or crash reporters. Peer country lookup uses an offline database bundled inside the app. See [PRIVACY.md](PRIVACY.md).
</details>

<details>
<summary><strong>Which devices are supported?</strong></summary>

Phones, tablets, and Android TV devices running Android 8.0 (API 26) or newer.
</details>

<details>
<summary><strong>Is it legal?</strong></summary>

BitTorrent and peer-to-peer streaming are legal technologies used to distribute open films, Linux distributions, games, and datasets. Use TorTube only with content you have the right to stream or share.
</details>

---

## What’s new

Full release notes are on [GitHub Releases](https://github.com/karmugilen/TorTube/releases).

- **1.0.6**: Rotating daily mesh ID and anonymous search frames, updated TorTube Privacy Policy, seamless refresh-rate matching (Android 11+), audio focus / headphone unplug / MediaSession controls, predictive instant-start, auto-resume every 20s, LAN direct mesh boost, Android Baseline Profile, adaptive battery governor, and smoother UI performance.
- **1.0.5**: Bloom + Zstd delta sync, 20-byte digest fast-path, XOR-sharded 100 MB eviction, and zero-duplicate gossip.
- **1.0.4**: On-disk SQLite FTS4 catalog (`catalog.db`) for low RAM use at ~200,000+ entries.
- **1.0.3**: Stopping from the mesh notification cleanly stops and closes the app; reopening restores the mesh and notification.

---

## Legal

Use TorTube only with content you have the right to stream or share. Screenshots use the open Creative Commons film *Big Buck Bunny* (&copy; Blender Foundation, [CC BY 3.0](https://creativecommons.org/licenses/by/3.0/)).

## Credits & License

TorTube is built on [Torrent Player](https://github.com/karmugilen/torrent-player).

- App code: [MIT License](LICENSE).
- Torrent engine (`engine-rs/`): [Mozilla Public License 2.0](engine-rs/LICENSE), derived from [anacrolix/torrent](https://github.com/anacrolix/torrent); see [engine-rs/NOTICE.md](engine-rs/NOTICE.md).
- Built-in player: `mpv` and `FFmpeg` built from source as LGPL-2.1 shared libraries by [android/mpv/build.sh](android/mpv/build.sh). Full third-party notices are in [NOTICE.md](NOTICE.md).
