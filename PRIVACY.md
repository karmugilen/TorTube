# Privacy Policy: TorTube

Last updated: 2026-12-23

TorTube is a free, open-source peer-to-peer media streaming and BitTorrent client
for Android. This policy explains what the app stores locally and what network
connections it makes. The source code is at
<https://github.com/karmugilen/TorTube>.

## What the developer collects

Nothing. TorTube has no accounts, no sign-in, no advertising, no analytics, no
crash reporting, and no developer server. Nothing is sent to the developer.

## What stays on your phone

Your library, playback bookmarks, settings, downloaded files, video previews,
and local P2P mesh catalog (`catalog.db`) are stored only on your device.
Uninstalling the app deletes its private data; files you saved to a shared
folder stay where you put them.

## Decentralized P2P Mesh & Search

TorTube includes a serverless peer-to-peer mesh for discovering and searching
catalog entries shared by other TorTube devices:

- **Rotating random peer ID.** TorTube does not read hardware or permanent
  device identifiers (`ANDROID_ID` or DRM IDs) for mesh networking. Your mesh
  peer ID is randomly generated and rotates automatically every UTC day. A
  separate random local ID is kept strictly on your device for storage sharding
  and is never sent over the network.
- **Anonymous search queries.** When you search, TorTube checks your local
  on-device `catalog.db` first and forwards the query to connected mesh peers
  using a random per-search request ID with no peer ID attached. Forwarders keep
  the return route only in memory for the duration of the search. Note that
  direct peers and public WebTorrent WSS signaling relays can still see the
  query text and your network IP address while forwarding.
- **Mesh sharing control.** You can manage mesh relay storage and sharing in
  Settings, or stop the mesh from the persistent notification (which closes the
  app).

## BitTorrent & Network Connections

BitTorrent is peer-to-peer. When you stream, download, or seed a torrent:

- **Peers, trackers, and DHT.** Your IP address and the torrent's info hash are
  shared with the trackers, DHT nodes, and peers you connect to. This is how
  BitTorrent works and other participants in the swarm can see it.
- **Public tracker list.** Once a day the app may fetch the public tracker list
  from `https://raw.githubusercontent.com/ngosang/trackerslist/master/trackers_best.txt`
  (GitHub). The request does not include your torrents.
- **WebRTC & STUN.** To establish direct encrypted P2P DataChannels across
  networks, the app queries public STUN servers (Google, Cloudflare) and public
  WebTorrent WSS signaling relays to exchange SDP offers/answers. Those servers
  see your IP address.
- **LAN Discovery (mDNS / LSD).** While the app is in the foreground on Wi-Fi,
  it broadcasts local network discovery packets to find nearby TorTube devices
  on the same router.
- **Play on TV.** When you open the "Play on TV" list, the app looks for DLNA TVs
  on your Wi-Fi. If you pick one, your phone sends it the video and its title over
  that Wi-Fi until you stop.
- **Optional Tracker DNS.** By default TorTube uses your device's system DNS.
  If you pick a custom DNS or DNS-over-HTTPS resolver in Settings, tracker
  hostnames are resolved through that resolver instead.
- **Seeding.** Seeding is on by default on Wi-Fi/Ethernet according to your
  Settings and can be adjusted or disabled at any time.

Peer country flags and the peer map use an offline database bundled with the
app (DB-IP Lite); no IP lookup requests are sent.

## Permissions

- **Internet and network state:** to stream, download, and connect to peers,
  and to respect network preferences.
- **Notifications and foreground service:** to show playback/transfer progress
  and keep the mesh relay active while running.
- **Files:** only folders you explicitly choose in Android's file picker.

## Children

TorTube is not directed at children.

## Your responsibility

Only stream, download, and share content you have the right to access.

## Changes and contact

Changes to this policy are published in this file with an updated date.
Questions or issues: <https://github.com/karmugilen/TorTube/issues>.
