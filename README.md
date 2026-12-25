<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/readme/hero-dark.svg" />
    <img src="docs/images/readme/hero-light.svg" width="100%" alt="TorTube. Search together. Press play." />
  </picture>
</p>

<p align="center">
  <picture>
    <source media="(prefers-reduced-motion: reduce)" srcset="docs/images/readme/night.png" />
    <img src="docs/images/readme/night.gif" width="100%" alt="A night coast drawn in dots. The moon is a red play button, and lit houses and a boat pass light to each other." />
  </picture>
</p>

<p align="center">
  Search torrents with other people, with no server in the middle, and watch them right away.<br>
  For Android phones, tablets and TV. Free. Open source. No ads.
</p>

<p align="center">
  <a href="https://github.com/karmugilen/TorTube/releases/latest"><img src="https://raw.githubusercontent.com/Kunzisoft/Github-badge/main/get-it-on-github.png" height="60" alt="Get it on GitHub"></a>
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/karmugilen/TorTube"><img src="https://raw.githubusercontent.com/ImranR98/Obtainium/main/assets/graphics/badge_obtainium.png" height="60" alt="Get it on Obtainium"></a>
</p>

<p align="center">
  <a href="https://github.com/karmugilen/TorTube/releases"><img src="https://img.shields.io/github/v/release/karmugilen/TorTube?style=flat-square&labelColor=181717&color=181717" alt="Latest release"></a>
  <a href="https://github.com/karmugilen/TorTube/releases"><img src="https://img.shields.io/github/downloads/karmugilen/TorTube/total?style=flat-square&labelColor=181717&color=181717" alt="Downloads"></a>
  <a href="https://github.com/karmugilen/TorTube/stargazers"><img src="https://img.shields.io/github/stars/karmugilen/TorTube?style=flat-square&labelColor=181717&color=181717" alt="GitHub stars"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT%20%2B%20MPL--2.0-181717?style=flat-square&labelColor=181717&color=181717" alt="License: MIT, engine MPL-2.0"></a>
</p>

<p align="center">
  <a href="#why-tortube">Why TorTube</a> ·
  <a href="#how-search-works">How search works</a> ·
  <a href="#features">Features</a> ·
  <a href="#under-the-hood">Under the hood</a> ·
  <a href="#building-from-source">Build</a> ·
  <a href="#faq">FAQ</a>
</p>

<p align="center">
  <picture>
    <source media="(prefers-reduced-motion: reduce)" srcset="docs/images/readme/tour.png" />
    <img src="docs/images/readme/tour.gif" width="100%" alt="Tour of the app: community search, playing while it downloads, history, adding a magnet, and the search setting" />
  </picture>
</p>
<p align="center">
  <sub>Real app screens, shown with <i>Big Buck Bunny</i> (&copy; Blender Foundation, CC BY 3.0).</sub>
</p>

---

## Why TorTube

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/readme/specs-dark.svg" />
    <img src="docs/images/readme/specs-light.svg" width="100%" alt="Zero central servers. A search catalog of at most 100 MB. BitTorrent v1 and v2. Playback speed from 0.25 to 4 times." />
  </picture>
</p>

- **Opt-in community search, zero central servers.** No backend catalog and no built-in web scrapers. Turn on Community search to find torrents shared by other users and share yours back, or turn it off anytime in Settings to add magnet links and `.torrent` files manually.
- **Peak seed counts & video clarity.** While videos play, TorTube probes real resolution (`4K`, `1080p`, `720p`), codec (`H.265`, `H.264`, `AV1`), HDR, audio languages, subtitles, and live seed counts, keeping the highest seed count seen across peers.
- **100 MB rolling catalog.** Lightweight text entries let each device hold up to 100 MB of catalog history (~200,000+ entries), automatically removing the oldest entries when full.
- **Watch immediately with Direct Play.** Tap any result, paste a magnet, or open a `.torrent` file to stream straight from a bounded RAM cache in the built-in `mpv` player with no full download required.
- **Seeking that keeps up.** Jump anywhere in a video and the Rust engine fetches the new playhead first, hedges slow blocks to faster peers, and pulls MP4/MKV keyframes ahead.
- **Phones, tablets, and Android TV.** Adaptive layouts, split-screen tablet player, D-pad Leanback navigation, and Material 3 AMOLED design.
- **Private by design.** No ads, no accounts, no analytics, and no central tracking. Mesh search uses a daily-rotating ephemeral ID and anonymous search frames so relays cannot build a per-device history.
- **GitHub release checker.** Checks GitHub Releases on launch (and manually in Settings → About) and opens the release page when a new version is available.

---

## How search works

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/readme/mesh-dark.svg" />
    <img src="docs/images/readme/mesh-light.svg" width="100%" alt="You search, the question passes from phone to phone, and matches come back. No server keeps the list." />
  </picture>
</p>

- **Zero central catalog:** WSS trackers only pass WebRTC handshake signals. Every card (title, magnet, probed resolution/codec/audio/subs, peak seeds) lives on peers' devices in an on-disk SQLite FTS4 catalog (`catalog.db`) synced over WebRTC using 20-byte digests and Bloom + Zstd deltas.
- **Self-sustaining gossip:** Adding a torrent (`+ Add to Mesh`) or playing a video gossips its card to online peers, so it stays searchable even after the original device goes offline.
- **Distributed resilience:** Every phone caches up to **100 MB** locally; once full, XOR-sharded eviction keeps overlapping slices across peers so the collective mesh holds far more than any single device.

---

## Features

Open a section for the full list.

<details>
<summary><strong>Community Search &amp; P2P Mesh (v2)</strong></summary>

- **Opt-in / Opt-out anytime:** Choose at first launch or toggle **Community search** in Settings → Network. When off, search is disabled and replaced with a clean **Add torrent manually** screen.
- **Server-free P2P discovery:** Devices connect across Wi-Fi and mobile networks (4G/5G CGNAT) over sharded WebTorrent WSS rooms, direct encrypted WebRTC DataChannels, LAN direct mesh boost on the same Wi-Fi, DHT, UDP/TCP, and local discovery.
- **Fast on-disk catalog & delta sync:** Stores up to 100 MB (~200,000+ entries) in an on-disk SQLite FTS4 database with Bloom + Zstd delta sync, 20-byte digest fast-path, and XOR-sharded eviction so peers collectively retain a wider catalog.
- **Search privacy:** Daily-rotating ephemeral mesh IDs and anonymous search frames keep public relays from correlating searches to a device.
- **Rich media badges:** Displays probed resolution (`4K`, `1080p`, `720p`), codec (`H.265`, `H.264`, `AV1`, `VP9`), `HDR`, audio languages, subtitles, and peak seed counts (`▲`).
- **Hide / Report:** Hide any result locally and block its hash from your relay.
- **Battery-aware mesh:** Adaptive background governor and bounded wake locks keep battery use low; stopping from the notification cleanly closes the app and restores the mesh on reopen.

</details>

<details>
<summary><strong>Built-in Player &amp; Direct Play</strong></summary>

- **Direct Play from RAM:** Streams directly from a bounded RAM cache plus a small verified startup cache so large videos play smoothly without filling device storage.
- **Built-in `mpv` + FFmpeg player:**
  - **Play on TV:** send the video to a DLNA TV on the same Wi-Fi and control it from your phone.
  - **Sleep timer and touch lock:** pause after a set time or at the end of the video, and ignore taps while you watch.
  - Seek bar shows what is buffered and which parts are already downloaded, with seek-first prefetching and an Ambient Mode header glow.
  - The screen can turn off while a video is paused.
  - Touch gestures: swipe left for brightness, right for volume, sideways to seek, double-tap to skip, hold for 2× and slide for 0.25×–4× speed.
  - Audio & subtitle track picker, aspect ratio modes (Best fit, Crop, Stretch, 16:9, 4:3), rotation lock, Picture-in-Picture, and episode next/previous.
  - Audio focus & media controls: pauses automatically on calls or unplugged headphones/Bluetooth, responds to headset and lock-screen controls, and matches the display refresh rate seamlessly on Android 11+.
  - Built from source as LGPL libraries; versions and licenses in [NOTICE.md](NOTICE.md).
- **Predictive instant-start & continuity:** Prefetches the opening of top results and auto-saves your exact playback position every 20 seconds (10 seconds in PiP), with Android Baseline Profiles for faster startup and smoother scrolling.

</details>

<details>
<summary><strong>Modern BitTorrent Engine (engine-rs)</strong></summary>

- Native Rust engine supporting BitTorrent v1 & v2 (BEP 52), BEP 55 hole punching over IPv4 & IPv6, WebTorrent, WebSeeds (`url-list`), DHT, PEX, LSD, uTP, and MSE/PE encryption.
- Live swarm insights: offline dotted world map of peer countries, piece heat grid, and protocol breakdown.

</details>

---

## Under the hood

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/readme/engine-dark.svg" />
    <img src="docs/images/readme/engine-light.svg" width="100%" alt="The swarm feeds the Rust engine, which streams to the built-in player and writes to storage or RAM. The app controls the engine over JNI." />
  </picture>
</p>

- **App (`android/app`, `android/core`):** Owns the Material 3 Compose UI, P2P mesh coordinator (`kar.tortube.mesh`), search (`kar.tortube.search`), foreground service, and built-in `mpv` player.
- **Rust Engine (`engine-rs`):** In-process JNI shared library (`libengine.so`) with playhead-first scheduling, seek hedging, and BitTorrent 2.0 leaf-hash verification.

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

- `TorTube-…-release.apk`: most devices (64-bit ARM).
- `TorTube-…-armeabi-v7a.apk`: older 32-bit ARM devices.
- `TorTube-…-universal.apk`: works on both, if you are not sure.
</details>

<details>
<summary><strong>Is it legal?</strong></summary>

BitTorrent and peer-to-peer streaming are legal technologies used to distribute open films, Linux distributions, games, and datasets. Use TorTube only with content you have the right to stream or share.
</details>

---

## What’s new

Full release notes are on [GitHub Releases](https://github.com/karmugilen/TorTube/releases).

- **1.0.7**: Play on a DLNA TV, sleep timer and touch lock, downloaded parts on the seek bar, video previews fetched in a better order, a calm dotted picture while a preview loads, a new dotted world map, a steadier change into picture-in-picture, the screen can turn off while paused, a smaller download, and new 32-bit and universal APKs. Seeking works as before.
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
