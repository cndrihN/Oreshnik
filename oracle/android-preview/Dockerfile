FROM debian:trixie-slim

ENV DEBIAN_FRONTEND=noninteractive \
    DISPLAY=:0 \
    SDL_VIDEODRIVER=x11 \
    SDL_RENDER_DRIVER=software \
    PHONE=127.0.0.1:5555 \
    RES=1080x2424x24 \
    VNC_AUTH_FILE=/run/secrets/vnc.pass \
    HTTP_AUTH_FILE=/run/secrets/htpasswd \
    ADB_SERVER_SOCKET=tcp:127.0.0.1:5038

# The Oracle host is ARM64. Use Debian's native ARM64 scrcpy client from
# trixie-backports instead of downloading the upstream x86_64-only archive.
RUN printf '%s\n' \
      'deb http://deb.debian.org/debian trixie-backports main contrib' \
      > /etc/apt/sources.list.d/trixie-backports.list \
    && apt-get update \
    && apt-get install -y --no-install-recommends \
      ca-certificates wget xz-utils procps openssl \
      adb ffmpeg libusb-1.0-0 libgl1 \
      xvfb x11vnc fluxbox novnc websockify python3 nginx-light \
    && apt-get install -y --no-install-recommends -t trixie-backports scrcpy \
    && /usr/libexec/scrcpy-update-server \
    && test -s /usr/share/scrcpy/scrcpy-server \
    && mkdir -p /root/.android \
    && scrcpy --version \
    && scrcpy --help >/tmp/scrcpy-help.txt \
    && grep -q -- '--render-driver' /tmp/scrcpy-help.txt \
    && adb version \
    && test -s /usr/share/novnc/vnc.html \
    && rm -f /tmp/scrcpy-help.txt \
    && rm -rf /var/lib/apt/lists/*

# HTTP Basic authentication protects the entire noVNC page and WebSocket path.
# The hash file is generated on the Oracle VM and mounted read-only at runtime.
RUN rm -f /etc/nginx/sites-enabled/default /etc/nginx/conf.d/default.conf
COPY nginx/android-preview.conf /etc/nginx/conf.d/android-preview.conf

COPY start.sh /usr/local/bin/oreshnik-android-preview
RUN chmod 0755 /usr/local/bin/oreshnik-android-preview

EXPOSE 6081 6082
HEALTHCHECK --interval=15s --timeout=3s --start-period=20s --retries=3 \
  CMD python3 -c "import socket; s=socket.create_connection(('127.0.0.1',6082),2); s.close()" || exit 1

ENTRYPOINT ["/usr/local/bin/oreshnik-android-preview"]
