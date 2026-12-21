#!/usr/bin/env bash
# Builds the Google Play App Bundle as torrentplayer.app (F-Droid and GitHub
# ship kar.tortube), signed with the release key; see docs/PLAY_STORE.md.
# Output: artifacts/*.aab
set -euo pipefail
# Publishing is off in this copy until its own Play listing / F-Droid recipe exist.
if [ "${ALLOW_PUBLISH:-0}" != 1 ]; then
    echo "TorTube: publishing is disabled (set up Play/F-Droid first, then remove this guard)" >&2; exit 1
fi
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
set -a
# shellcheck disable=SC1090
. "$HOME/.config/webtor/credentials.env"
set +a
NAME="$(sed -n 's/^ *versionName = "\(.*\)"$/\1/p' "$ROOT/android/app/build.gradle.kts")"
cd "$ROOT/android"
./gradlew -q clean :app:bundlePublicRelease -Pwebtor.applicationId=com.karmugilen.tortube
OUT="$ROOT/artifacts/torrent-player-$NAME.aab"
cp app/build/outputs/bundle/publicRelease/app-public-release.aab "$OUT"
keytool -printcert -jarfile "$OUT" | grep -m1 'SHA256:'
echo "Built $OUT"
