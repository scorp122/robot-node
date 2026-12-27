#!/usr/bin/env bash
# Automated tests (no phone needed).
#
#   tests/run_tests.sh                       Java core tests + MAVLink check against pymavlink
#   tests/run_tests.sh --sitl ~/ardupilot    ... plus flight tests against ArduPilot SITL (copter and rover)
#   tests/run_tests.sh --sitl ~/ardupilot --browser
#                                            ... plus the web page flown in a headless browser
# Needs: JDK 11+, python3 with pymavlink (pip install pymavlink). SITL: ArduPilot built with
# ./waf configure --board sitl && ./waf copter rover. Browser: node with playwright (npm i playwright).
set -euo pipefail
cd "$(dirname "$0")/.."
SITL=""
BROWSER=0
while [ $# -gt 0 ]; do
  case "$1" in
    --sitl) SITL="$2"; shift 2 ;;
    --browser) BROWSER=1; shift ;;
    *) echo "unknown option $1"; exit 2 ;;
  esac
done
OUT=tests/build
rm -rf "$OUT"
mkdir -p "$OUT/classes"
echo "== compile"
javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 -d "$OUT/classes" \
  $(find android/src/com/robotnode/core -name '*.java') $(find tests/jvm -name '*.java')

echo "== core: YOLO decoding, letterbox, ONNX header, commands, JSON"
java -cp "$OUT/classes" com.robotnode.core.CoreTest tests/fixtures/yolo android/assets/yolov8n_320.onnx

echo "== MAVLink encoding/decoding and mode tables vs pymavlink"
python3 tests/python/test_mavlink.py "$OUT/classes"

if [ -n "$SITL" ]; then
  echo "== flight tests against ArduPilot SITL ($SITL)"
  java -cp "$OUT/classes" com.robotnode.core.mavlink.SitlTest "$SITL" "$OUT/sitl" all
fi

if [ "$BROWSER" = 1 ]; then
  [ -n "$SITL" ] || { echo "--browser needs --sitl"; exit 2; }
  echo "== web ground station in a headless browser, flying SITL"
  mkdir -p "$OUT/ui-sitl"
  (cd "$OUT/ui-sitl" && exec "$SITL/build/sitl/bin/arducopter" --model + --speedup 1 \
     --defaults "$SITL/Tools/autotest/default_params/copter.parm" --home 40.18,44.51,1000,0 -w -I3 > sitl.log 2>&1) &
  SITL_PID=$!
  java -cp "$OUT/classes" com.robotnode.dev.DevServer --assets android/assets --port 8780 \
    --fc tcp:127.0.0.1:5790 --frames tests/fixtures/frames > "$OUT/devserver.log" 2>&1 &
  DEV_PID=$!
  trap 'kill $DEV_PID $SITL_PID 2>/dev/null || true' EXIT
  sleep 5
  node tests/browser/ui_test.js http://127.0.0.1:8780 "$OUT/screenshots" --fly
fi
echo "== all requested tests passed"
