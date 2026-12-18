FROM debian:bookworm-slim

ENV DEBIAN_FRONTEND=noninteractive \
    DISPLAY=:0 \
    SDL_VIDEODRIVER=x11 \
    SDL_RENDER_DRIVER=software \
    PHONE=127.0.0.1:5555 \
    RES=1080x2424x24 \
    VNC_AUTH_FILE=/run/secrets/vnc.pass \
    ADB_SERVER_SOCKET=tcp:127.0.0.1:5038

RUN apt-get update && apt-get install -y --no-install-recommends \
      ca-certificates wget xz-utils procps \
      adb ffmpeg libsdl2-2.0-0 libusb-1.0-0 libgl1 \
      xvfb x11vnc fluxbox novnc websockify python3 \
    && mkdir -p /root/.android \
    && rm -rf /var/lib/apt/lists/*

ARG SCRCPY_VERSION=4.0
ARG SCRCPY_SHA256=7daf05af5d575862e62b068cf6852d6068faf7ef3178f3735e3953e778fbf0ab
RUN wget -qO /tmp/scrcpy.tar.gz \
      "https://github.com/Genymobile/scrcpy/releases/download/v${SCRCPY_VERSION}/scrcpy-linux-x86_64-v${SCRCPY_VERSION}.tar.gz" \
    && echo "${SCRCPY_SHA256}  /tmp/scrcpy.tar.gz" | sha256sum -c - \
    && mkdir -p /opt/scrcpy \
    && tar -xzf /tmp/scrcpy.tar.gz -C /opt/scrcpy --strip-components=1 \
    && rm -f /tmp/scrcpy.tar.gz \
    && ln -s /opt/scrcpy/scrcpy /usr/local/bin/scrcpy \
    && test -s /opt/scrcpy/scrcpy-server \
    && scrcpy --version \
    && adb version \
    && test -s /usr/share/novnc/vnc.html

COPY start.sh /usr/local/bin/oreshnik-android-preview
RUN chmod 0755 /usr/local/bin/oreshnik-android-preview

EXPOSE 6081
HEALTHCHECK --interval=15s --timeout=3s --start-period=20s --retries=3 \
  CMD python3 -c "import socket; s=socket.create_connection(('127.0.0.1',6081),2); s.close()" || exit 1

ENTRYPOINT ["/usr/local/bin/oreshnik-android-preview"]
