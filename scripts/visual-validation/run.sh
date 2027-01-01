#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd -P)"
source "$ROOT/scripts/visual-validation/visual-safety.sh"
PACK_ROOT="${TRACES_REFERENCE_PACK:-$ROOT/../../good-content-modpack}"
if [[ "${TRACES_REUSE_VISUAL_RUN:-0}" == "1" ]]; then
  echo "Cannot reuse a shared visual save; each run owns a fresh disposable attempt" >&2
  exit 1
fi
mkdir -p "$ROOT/build/visual-validation"
OUT="$(mktemp -d "$ROOT/build/visual-validation/attempt-XXXXXXXXXX")"
RUN_ID="${OUT##*/}"
RUN="$OUT/run"
HELPER="$OUT/helper"

if ! command -v java >/dev/null 2>&1 || ! command -v javac >/dev/null 2>&1; then
  if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" && -x "$JAVA_HOME/bin/javac" ]]; then
    export PATH="$JAVA_HOME/bin:$PATH"
  else
    for candidate in "$HOME"/.gradle/jdks/*17* "$HOME"/.gradle/jdks/*17*/jdk-17*; do
      if [[ -x "$candidate/bin/java" && -x "$candidate/bin/javac" ]]; then
        export JAVA_HOME="$candidate"
        export PATH="$JAVA_HOME/bin:$PATH"
        break
      fi
    done
  fi
fi
command -v java >/dev/null 2>&1 && command -v javac >/dev/null 2>&1 || {
  echo "Java 17 JDK not found in PATH, JAVA_HOME, or \$HOME/.gradle/jdks" >&2
  exit 1
}

require_system_x11_socket /tmp/.X11-unix

if [[ -n "${TRACES_XVFB_DISPLAY:-}" ]]; then
  DISPLAY_NUM="$TRACES_XVFB_DISPLAY"
else
  DISPLAY_NUM=""
  for candidate in $(seq 90 119); do
    if [[ ! -e "/tmp/.X${candidate}-lock" && ! -e "/tmp/.X11-unix/X${candidate}" ]]; then
      DISPLAY_NUM="$candidate"
      break
    fi
  done
  [[ -n "$DISPLAY_NUM" ]] || { echo "no free Xvfb display in :90-:119" >&2; exit 1; }
fi
DISPLAY_VALUE=":$DISPLAY_NUM"
mkdir -p "$OUT" "$HELPER"

GRADLE_ARGS=("-PtracesVisualRunDir=$RUN")
SHADER_COMPAT=false
SHADER_PACK_JSON=null
if [[ "${TRACES_SHADER_COMPAT:-0}" == "1" ]]; then
  GRADLE_ARGS+=("-PtracesShaderCompat=true")
  SHADER_COMPAT=true
  SHADER_PACK="Mellow-v3.5.1.zip"
  SHADER_PACK_JSON="\"$SHADER_PACK\""
fi

client_pid=""
xvfb_pid=""
cleanup() {
  [[ -z "$client_pid" ]] || kill "$client_pid" 2>/dev/null || true
  [[ -z "$xvfb_pid" ]] || kill "$xvfb_pid" 2>/dev/null || true
}
trap cleanup EXIT INT TERM

cd "$ROOT"
./gradlew "${GRADLE_ARGS[@]}" prepareVisualValidation compileKotlin compileJava
javac -d "$HELPER" scripts/visual-validation/VisualValidationCapture.java

OPTIONS_FILE="$RUN/options.txt"
printf 'tutorialStep:none\n' >"$OPTIONS_FILE"

if [[ "$SHADER_COMPAT" == "true" ]]; then
  SHADER_SOURCE="$PACK_ROOT/shaderpacks/$SHADER_PACK"
  [[ -f "$SHADER_SOURCE" ]] || { echo "missing shader pack: $SHADER_SOURCE" >&2; exit 1; }
  mkdir -p "$RUN/shaderpacks" "$RUN/config"
  cp "$SHADER_SOURCE" "$RUN/shaderpacks/$SHADER_PACK"
  printf '%s\n' 'version:3465' 'tutorialStep:none' \
    'key_iris.keybind.reload:key.keyboard.unknown' 'key_iris.keybind.toggleShaders:key.keyboard.unknown' \
    'key_iris.keybind.shaderPackSelection:key.keyboard.unknown' >"$OPTIONS_FILE"
  printf '%s\n' \
    'colorSpace=SRGB' \
    'disableUpdateMessage=false' \
    'enableDebugOptions=false' \
    'maxShadowRenderDistance=32' \
    "shaderPack=$SHADER_PACK" \
    'enableShaders=true' \
    >"$RUN/config/oculus.properties"
  python3 -B scripts/visual-validation/shader_receipt.py "$RUN" "$OUT/shader-prepared-files.json"
fi

Xvfb "$DISPLAY_VALUE" -screen 0 1280x720x24 -nolisten tcp >"$OUT/xvfb.log" 2>&1 &
xvfb_pid=$!
sleep 1
kill -0 "$xvfb_pid" 2>/dev/null || { echo "Xvfb failed to start on $DISPLAY_VALUE" >&2; exit 1; }
DISPLAY="$DISPLAY_VALUE" ./gradlew "${GRADLE_ARGS[@]}" runClient -PtracesVisual=true >"$OUT/client-console.log" 2>&1 &
client_pid=$!

log="$RUN/logs/latest.log"
deadline=$((SECONDS + ${TRACES_VISUAL_STARTUP_TIMEOUT:-360}))
readiness_pattern='Traces render-level stage observed'
until [[ -f "$log" ]] && grep -q 'TRACES_VISUAL_FIXTURE' "$log" && grep -q "$readiness_pattern" "$log"; do
  if ! kill -0 "$client_pid" 2>/dev/null; then
    echo "visual client exited before readiness" >&2
    exit 1
  fi
  if grep -Eq 'Unable to initialize GLFW|runClient FAILED' "$OUT/client-console.log" 2>/dev/null; then
    echo "visual client graphics initialization failed" >&2
    exit 1
  fi
  if (( SECONDS >= deadline )); then
    echo "timed out waiting for fixture plus first rendered world stage" >&2
    exit 1
  fi
  sleep 1
done

grep -Fq 'TRACES_VISUAL_SERVER_CONFIG devFixture=true maxDistance=32 queue=64 cache=128' "$log" &&
  grep -Fq 'TRACES_VISUAL_CLIENT_CONFIG diagnostics=true maxDistance=16 labelDistance=32 recency=20' "$log" || {
    echo "loaded client/server fixture config differs from the expected settings" >&2
    exit 1
  }

if [[ "$SHADER_COMPAT" == "true" ]]; then
  grep -Fq "Using shaderpack: $SHADER_PACK" "$log" || {
    echo "Oculus did not activate the expected Mellow shader pack" >&2
    exit 1
  }
  sleep 3
fi

DISPLAY="$DISPLAY_VALUE" java -cp "$HELPER" VisualValidationCapture "$OUT" "$log"
# Xvfb by itself has no window manager to handle Alt+F4. Never kill a client to earn a pass.
if kill -0 "$client_pid" 2>/dev/null; then
  DISPLAY="$DISPLAY_VALUE" python3 -B scripts/visual-validation/close_window.py
fi
if ! wait_for_visual_exit "$client_pid" "${TRACES_VISUAL_SHUTDOWN_TIMEOUT:-90}"; then
  echo "visual client did not complete a clean shutdown; artifacts retained without a manifest: $OUT" >&2
  exit 1
fi
client_pid=""

grep -E 'TRACES_VISUAL_(FIXTURE|READY|DISCONNECTED)|Trace query response' "$log" >"$OUT/readiness.log" || true
if grep -Fq 'TRACES_GUIDANCE_XP' "$log"; then
  echo "retired guidance still awarded experience" >&2
  exit 1
fi
grep -E 'TRACES_MVP_RENDER .*fieldSurfaces=[1-9][0-9]*$' "$log" >"$OUT/field-draws.log" || {
  echo "field mesh never submitted visible surfaces" >&2
  exit 1
}
if grep -Eiq 'renderer fatal|vertex format|NaN' "$log"; then
  echo "renderer diagnostics contain a fatal visual error" >&2
  exit 1
fi
grep -Fq 'TRACES_VISUAL_EDITOR_RENDERED overlaySuppressed=true' "$log" || {
  echo "Trace Sight treatment did not suppress itself for the open GUI" >&2
  exit 1
}
grep -Eq 'TRACES_VISUAL_NOTE_ECHO annotation=[a-f0-9-]{36} revision=[1-9][0-9]* noteEchoes=1 edges=[1-9][0-9]*$' "$log" || {
  echo "annotation echo playback was not observed by renderer diagnostics" >&2
  exit 1
}
if [[ "$SHADER_COMPAT" == "true" ]]; then
  shader_evidence_args=("$RUN" "$OUT/shader-compat-artifacts.json" --before "$OUT/shader-prepared-files.json")
  if [[ -n "${TRACES_SHADER_COMPAT_RECEIPT:-}" ]]; then
    shader_evidence_args+=(--deps "$TRACES_SHADER_COMPAT_RECEIPT")
  fi
  python3 -B scripts/visual-validation/shader_receipt.py "${shader_evidence_args[@]}"
  grep -Fq "$SHADER_PACK" "$OUT/client-console.log" || {
    echo "Mellow shader pack was not observed in the client log" >&2
    exit 1
  }
  if grep -Eiq 'shaderpack failed to load|shader pack.*failed|shader compilation failed|compile failed.*shader|shader.*link failed|could not compile|could not link' "$OUT/client-console.log"; then
    echo "shader compatibility log contains a shader load, compile, or link failure" >&2
    exit 1
  fi
fi
cat >"$OUT/manifest.json" <<EOF
{
  "runId": "$RUN_ID",
  "display": "$DISPLAY_VALUE",
  "resolution": "1280x720",
  "world": "Traces Visual",
  "reusedPersistedWorld": false,
  "payloadLimit": 512,
  "fullScreenPostProcessing": false,
  "shaderCompatibility": $SHADER_COMPAT,
  "shaderPack": $SHADER_PACK_JSON,
  "screenshots": ["01-overlay-off.png", "02-overlay-treatment.png", "03-player-generated-fields.png", "04-annotation-on-trail.png", "04b-walked-trail.png", "05-annotation-off-trail.png", "06-depth-occlusion.png", "07-annotation-editor.png"]
}
EOF
printf 'Visual evidence: %s\n' "$OUT"
