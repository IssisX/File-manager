#!/usr/bin/env bash
# Free local screenshots, no emulator: renders the real app screens with Robolectric native
# graphics at the agent_ui.py cover and inner sizes. Needs the Android SDK (ANDROID_HOME).
# Usage: tools/local_screens.sh [outdir] [screens,comma,list] [cover|inner|both]
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=$(realpath -m "${1:-ui-evidence/local}"); SCREENS=${2:-}; WHICH=${3:-both}
GRADLE=${GRADLE:-$(command -v ./gradlew || command -v gradle)}
rm -rf "$OUT"; mkdir -p "$OUT"
FILTER=com.issisx.filemanager.LocalScreenshots
[ "$WHICH" != both ] && FILTER="$FILTER.$WHICH"
cat > "$OUT/provenance.json" <<JSON
{
  "commit": "$(git rev-parse HEAD)",
  "uncommitted_app_changes_sha256": "$(git diff HEAD -- app/src/main | sha256sum | cut -c1-16)",
  "renderer": "Robolectric native graphics, SDK 35, 480dpi",
  "started": "$(date -u +%FT%TZ)"
}
JSON
SHOT_DIR="$OUT" SHOT_SCREENS="$SCREENS" LC_ALL=C.UTF-8 \
  "$GRADLE" --no-daemon :app:testDebugUnitTest --tests "$FILTER" --rerun -q
ls "$OUT"
