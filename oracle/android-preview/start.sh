#!/usr/bin/env bash
set -Eeuo pipefail

PHONE="${PHONE:-127.0.0.1:5555}"
RES="${RES:-1080x2424x24}"
VNC_AUTH_FILE="${VNC_AUTH_FILE:-/run/secrets/vnc.pass}"
HTTP_AUTH_FILE="${HTTP_AUTH_FILE:-/run/secrets/htpasswd}"
ANDROID_ADB_SERVER_PORT="${ANDROID_ADB_SERVER_PORT:-5038}"
export ANDROID_ADB_SERVER_PORT DISPLAY=:0 SDL_VIDEODRIVER=x11 SDL_RENDER_DRIVER=software

if [[ ! -s "$VNC_AUTH_FILE" ]]; then
  echo "[android-preview] VNC authentication file is missing." >&2
  exit 1
fi
if [[ ! -s "$HTTP_AUTH_FILE" ]]; then
  echo "[android-preview] HTTP Basic authentication file is missing." >&2
  exit 1
fi
if [[ ! -s /root/.android/adbkey ]]; then
  echo "[android-preview] The read-only Oracle ADB key is missing." >&2
  exit 1
fi

mkdir -p /var/log/oreshnik

declare -a SUPERVISED_PIDS=()
XVFB_PID=""
FLUXBOX_PID=""
X11VNC_PID=""
WEBSOCKIFY_PID=""
NGINX_PID=""

cleanup() {
  local status=$?
  trap - EXIT INT TERM
  for pid in "${SUPERVISED_PIDS[@]}"; do
    kill -TERM "$pid" 2>/dev/null || true
  done
  sleep 1
  for pid in "${SUPERVISED_PIDS[@]}"; do
    kill -KILL "$pid" 2>/dev/null || true
  done
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

assert_services_alive() {
  local name pid spec
  for spec in "Xvfb:${XVFB_PID}" "fluxbox:${FLUXBOX_PID}" "x11vnc:${X11VNC_PID}" \
              "websockify:${WEBSOCKIFY_PID}" "nginx:${NGINX_PID}"; do
    name="${spec%%:*}"
    pid="${spec#*:}"
    [[ -n "$pid" ]] || continue
    if ! kill -0 "$pid" 2>/dev/null; then
      echo "[android-preview] $name exited unexpectedly." >&2
      case "$name" in
        Xvfb) cat /var/log/oreshnik/xvfb.log >&2 || true ;;
        fluxbox) cat /var/log/oreshnik/fluxbox.log >&2 || true ;;
        x11vnc) cat /var/log/oreshnik/x11vnc.log >&2 || true ;;
        websockify) cat /var/log/oreshnik/websockify.log >&2 || true ;;
        nginx) cat /var/log/oreshnik/nginx.log >&2 || true ;;
      esac
      return 1
    fi
  done
}

printf '%s\n' '<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1"><meta http-equiv="refresh" content="0; url=vnc.html?autoconnect=true&resize=scale&reconnect=true&show_dot=true">' > /usr/share/novnc/index.html

echo "[android-preview] Starting isolated virtual display: $RES"
Xvfb :0 -screen 0 "$RES" -ac +extension GLX +render -noreset >/var/log/oreshnik/xvfb.log 2>&1 &
XVFB_PID=$!
SUPERVISED_PIDS+=("$XVFB_PID")
sleep 2
kill -0 "$XVFB_PID" || { cat /var/log/oreshnik/xvfb.log; exit 1; }

fluxbox >/var/log/oreshnik/fluxbox.log 2>&1 &
FLUXBOX_PID=$!
SUPERVISED_PIDS+=("$FLUXBOX_PID")

echo "[android-preview] Starting password-protected VNC on loopback only"
x11vnc -display :0 -forever -shared -localhost -rfbport 5900 \
  -rfbauth "$VNC_AUTH_FILE" -noxdamage -o /var/log/oreshnik/x11vnc.log \
  >/var/log/oreshnik/x11vnc.stdout.log 2>&1 &
X11VNC_PID=$!
SUPERVISED_PIDS+=("$X11VNC_PID")
sleep 1
assert_services_alive

echo "[android-preview] Starting noVNC/WebSocket gateway on 127.0.0.1:6081"
websockify --web=/usr/share/novnc 127.0.0.1:6081 127.0.0.1:5900 \
  >/var/log/oreshnik/websockify.log 2>&1 &
WEBSOCKIFY_PID=$!
SUPERVISED_PIDS+=("$WEBSOCKIFY_PID")

for attempt in $(seq 1 30); do
  if python3 -c "import socket; s=socket.create_connection(('127.0.0.1',6081),1); s.close()" 2>/dev/null; then
    break
  fi
  if ! kill -0 "$WEBSOCKIFY_PID" 2>/dev/null; then
    cat /var/log/oreshnik/websockify.log >&2 || true
    exit 1
  fi
  sleep 1
done
python3 -c "import socket; s=socket.create_connection(('127.0.0.1',6081),2); s.close()" || {
  echo "[android-preview] noVNC gateway did not become ready." >&2
  exit 1
}

echo "[android-preview] Starting authenticated browser reverse proxy on 127.0.0.1:6082"
nginx -t >/var/log/oreshnik/nginx-test.log 2>&1 || {
  cat /var/log/oreshnik/nginx-test.log >&2
  exit 1
}
nginx -g 'daemon off;' >/var/log/oreshnik/nginx.log 2>&1 &
NGINX_PID=$!
SUPERVISED_PIDS+=("$NGINX_PID")
sleep 1
assert_services_alive
python3 - <<'PY'
import urllib.error
import urllib.request

try:
    urllib.request.urlopen("http://127.0.0.1:6082/vnc.html", timeout=3)
except urllib.error.HTTPError as exc:
    assert exc.code == 401, f"Expected HTTP Basic auth challenge, received {exc.code}"
else:
    raise SystemExit("The preview reverse proxy did not enforce HTTP Basic authentication.")
print("[android-preview] HTTP Basic authentication challenge verified.")
PY

echo "[android-preview] Starting an isolated ADB server on loopback port 5038"
adb start-server >/var/log/oreshnik/adb.log 2>&1 || {
  cat /var/log/oreshnik/adb.log >&2 || true
  exit 1
}

echo "[android-preview] Waiting for Android device $PHONE"
while true; do
  assert_services_alive
  adb connect "$PHONE" >/dev/null 2>&1 || true
  state="$(adb -s "$PHONE" get-state 2>/dev/null || true)"
  if [[ "$state" == "device" ]]; then
    echo "[android-preview] Device online; starting scrcpy."
    set +e
    scrcpy -s "$PHONE" \
      --window-borderless --fullscreen --stay-awake \
      --no-audio --max-fps=30 --max-size=1600 --video-bit-rate=8M \
      --render-driver=software &
    SCRCPY_PID=$!
    while kill -0 "$SCRCPY_PID" 2>/dev/null; do
      assert_services_alive || exit 1
      sleep 1
    done
    wait "$SCRCPY_PID"
    scrcpy_status=$?
    set -e
    echo "[android-preview] scrcpy exited with status $scrcpy_status; reconnecting in 4 seconds."
  else
    echo "[android-preview] Android device is not ready yet; retrying in 4 seconds."
  fi
  assert_services_alive
  sleep 4
done
