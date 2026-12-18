#!/usr/bin/env bash
set -euo pipefail

# This script runs on a native Ubuntu ARM64 GitHub runner. The resulting filesystem
# is a normal Ubuntu ARM64 rootfs, not an Android/Bionic binary bundle.
ROOTFS="${RUNNER_TEMP:-/tmp}/oreshnik-ubuntu-rootfs"
OUTPUT="${GITHUB_WORKSPACE:-$PWD}/ubuntu-runtime"
RELEASE="resolute"
MIRROR="http://ports.ubuntu.com/ubuntu-ports"

sudo apt-get update
sudo apt-get install -y --no-install-recommends debootstrap ca-certificates curl git jq zip zstd gnupg
sudo rm -rf "$ROOTFS" "$OUTPUT"
mkdir -p "$ROOTFS" "$OUTPUT"

sudo debootstrap --arch=arm64 --variant=minbase --include=apt,ca-certificates,locales,nano,procps,ncurses-base "$RELEASE" "$ROOTFS" "$MIRROR"

# Package post-install scripts such as OpenJDK require the standard chroot
# pseudo-filesystems. Bind them for build/configuration, then remove the mounts
# before creating the portable rootfs archive.
sudo mkdir -p "$ROOTFS/proc" "$ROOTFS/sys" "$ROOTFS/dev"
cleanup_rootfs_mounts() {
  sudo umount -R "$ROOTFS/dev" 2>/dev/null || true
  sudo umount -R "$ROOTFS/sys" 2>/dev/null || true
  sudo umount "$ROOTFS/proc" 2>/dev/null || true
}
trap cleanup_rootfs_mounts EXIT
sudo mount -t proc proc "$ROOTFS/proc"
sudo mount --rbind /sys "$ROOTFS/sys"
sudo mount --make-rslave "$ROOTFS/sys"
sudo mount --rbind /dev "$ROOTFS/dev"
sudo mount --make-rslave "$ROOTFS/dev"

sudo tee "$ROOTFS/etc/apt/apt.conf.d/90oreshnik-noninteractive" >/dev/null <<'EOF'
Dpkg::Options {
  "--force-confdef";
  "--force-confold";
};
APT::Install-Recommends "false";
APT::Install-Suggests "false";
Acquire::Retries "3";
Acquire::http::Timeout "30";
Acquire::https::Timeout "30";
EOF

sudo tee "$ROOTFS/usr/sbin/policy-rc.d" >/dev/null <<'EOF'
#!/bin/sh
# Ubuntu services must not start automatically inside Oreshnik's PRoot userspace.
exit 101
EOF
sudo chmod 755 "$ROOTFS/usr/sbin/policy-rc.d"

# debootstrap's minimal seed can leave only the main component enabled.
# Oreshnik's development, networking, Python and security packages use the full
# Ubuntu 26.04 Resolute pockets, including Universe and Multiverse.
sudo rm -f "$ROOTFS/etc/apt/sources.list.d/ubuntu.sources"
sudo tee "$ROOTFS/etc/apt/sources.list" >/dev/null <<EOF
deb [arch=arm64] $MIRROR $RELEASE main restricted universe multiverse
deb [arch=arm64] $MIRROR $RELEASE-updates main restricted universe multiverse
deb [arch=arm64] $MIRROR $RELEASE-backports main restricted universe multiverse
deb [arch=arm64] $MIRROR $RELEASE-security main restricted universe multiverse
EOF

sudo chroot "$ROOTFS" /usr/bin/env DEBIAN_FRONTEND=noninteractive apt-get update
sudo chroot "$ROOTFS" /usr/bin/env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
  bash dash coreutils findutils grep sed gawk diffutils file less nano vim-tiny \
  tar gzip xz-utils zstd unzip zip p7zip-full bzip2 \
  curl wget ca-certificates openssl git openssh-client rsync jq sqlite3 \
  dnsutils iproute2 iputils-ping netcat-openbsd socat procps psmisc strace ltrace \
  build-essential make pkg-config binutils \
  python3 python3-venv python3-pip python3-dev python3-setuptools python3-wheel \
  golang-go rustc cargo \
  lftp smbclient libsmbclient \
  logrotate bsdutils lsof ffmpeg \
  tigervnc-standalone-server tigervnc-tools novnc websockify dbus-x11 \
  xfce4-session xfce4-panel xfdesktop4 xfwm4 xfce4-terminal xfce4-settings xfce4-appfinder \
  xfce4-screenshooter xfce4-taskmanager thunar mousepad xarchiver ristretto galculator \
  x11-utils x11-xserver-utils fonts-dejavu-core fonts-liberation \
  openjdk-21-jdk-headless

# Ubuntu ships noVNC's proxy launcher outside the standard PATH on some package
# builds (for example, /usr/share/novnc/utils/novnc_proxy). Expose the actual
# package-owned launcher through /usr/local/bin so Oreshnik's dynamic command
# inventory and WorkspaceCommandTool can find and execute it.
NOVNC_PROXY_SOURCE="$(sudo chroot "$ROOTFS" /bin/sh -c '
  for candidate in /usr/share/novnc/utils/novnc_proxy /usr/bin/novnc_proxy /usr/share/novnc/novnc_proxy; do
    if [ -x "$candidate" ]; then printf "%s\\n" "$candidate"; exit 0; fi
  done
  dpkg-query -L novnc 2>/dev/null | while IFS= read -r candidate; do
    case "$candidate" in
      */novnc_proxy) if [ -x "$candidate" ]; then printf "%s\\n" "$candidate"; exit 0; fi ;;
    esac
  done
')"
test -n "$NOVNC_PROXY_SOURCE" || {
  echo "::error::Ubuntu novnc package is installed but its novnc_proxy executable could not be located."
  sudo chroot "$ROOTFS" dpkg-query -L novnc || true
  exit 1
}
sudo tee "$ROOTFS/usr/local/bin/novnc_proxy" >/dev/null <<EOF
#!/bin/sh
exec "$NOVNC_PROXY_SOURCE" "\$@"
EOF
sudo chmod 0755 "$ROOTFS/usr/local/bin/novnc_proxy"
sudo test -x "$ROOTFS/usr/local/bin/novnc_proxy"
sudo chroot "$ROOTFS" /usr/local/bin/novnc_proxy --help >/dev/null 2>&1 || {
  # The proxy can return status 2 for --help; require that it actually launches
  # and emits its usage text rather than accepting a non-working wrapper.
  sudo chroot "$ROOTFS" /bin/sh -c '/usr/local/bin/novnc_proxy --help 2>&1 | grep -qi usage'
}
echo "Verified noVNC proxy launcher: $NOVNC_PROXY_SOURCE"

# PHP is installed as a normal Ubuntu ARM64 CLI runtime, not an Android/JNI library.
# Keep the third-party signing key scoped to the PHP package repository.
curl -fL --retry 4 --retry-all-errors https://packages.sury.org/php/apt.gpg \
  -o "$RUNNER_TEMP/php-sury.asc"
# packages.sury.org publishes an ASCII-armored key; APT's signed-by keyring must
# be dearmored into binary OpenPGP format before installation.
gpg --batch --yes --dearmor --output "$RUNNER_TEMP/php-sury.gpg" "$RUNNER_TEMP/php-sury.asc"
gpg --show-keys --with-colons "$RUNNER_TEMP/php-sury.gpg" | grep -q 'B188E2B695BD4743'
sudo install -D -m 0644 "$RUNNER_TEMP/php-sury.gpg" "$ROOTFS/usr/share/keyrings/php-sury.gpg"
sudo tee "$ROOTFS/etc/apt/sources.list.d/php-sury.list" >/dev/null <<'EOF'
deb [arch=arm64 signed-by=/usr/share/keyrings/php-sury.gpg] https://packages.sury.org/php/ resolute main
EOF
sudo chroot "$ROOTFS" /usr/bin/env DEBIAN_FRONTEND=noninteractive apt-get update
sudo chroot "$ROOTFS" /usr/bin/env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
  php8.4-cli php8.4-curl php8.4-mbstring php8.4-xml php8.4-zip php8.4-sqlite3 \
  php8.4-mysql php8.4-gd php8.4-intl php8.4-bcmath php8.4-readline php8.4-opcache

# Install a pinned ARM64 Node.js distribution; it includes npm and npx.
NODE_VERSION=26.13.1
NODE_ARCHIVE="$RUNNER_TEMP/node-v$NODE_VERSION-linux-arm64.tar.xz"
curl -fL --retry 4 --retry-all-errors \
  "https://nodejs.org/dist/v$NODE_VERSION/node-v$NODE_VERSION-linux-arm64.tar.xz" -o "$NODE_ARCHIVE"
curl -fL --retry 4 --retry-all-errors \
  "https://nodejs.org/dist/v$NODE_VERSION/SHASUMS256.txt" -o "$RUNNER_TEMP/node-SHASUMS256.txt"
NODE_SHA256="$(awk -v f="node-v$NODE_VERSION-linux-arm64.tar.xz" '$2 == f {print $1}' "$RUNNER_TEMP/node-SHASUMS256.txt")"
test "${#NODE_SHA256}" -eq 64
echo "$NODE_SHA256  $NODE_ARCHIVE" | sha256sum -c -
sudo install -d -m 0755 "$ROOTFS/opt/node"
sudo tar -xJf "$NODE_ARCHIVE" -C "$ROOTFS/opt/node" --strip-components=1
for command in node npm npx; do
  sudo ln -sfn "/opt/node/bin/$command" "$ROOTFS/usr/local/bin/$command"
done

# Composer runs as a normal PHP CLI process and supports child PHP processes.
COMPOSER_VERSION=2.11.3
COMPOSER_SHA256=04f8b003da4e3a2459056591fbfebd02b4dc3e5adeb158616b90cf55a65113ec
curl -fL --retry 4 --retry-all-errors \
  "https://getcomposer.org/download/$COMPOSER_VERSION/composer.phar" -o "$RUNNER_TEMP/composer.phar"
echo "$COMPOSER_SHA256  $RUNNER_TEMP/composer.phar" | sha256sum -c -
sudo install -D -m 0644 "$RUNNER_TEMP/composer.phar" "$ROOTFS/usr/local/lib/composer/composer.phar"
sudo tee "$ROOTFS/usr/local/bin/composer" >/dev/null <<'EOF'
#!/bin/sh
exec /usr/bin/php /usr/local/lib/composer/composer.phar "$@"
EOF
sudo chmod 0755 "$ROOTFS/usr/local/bin/composer"

# Kotlin CLI is a JVM tool and runs with the Ubuntu OpenJDK 21 JDK.
KOTLIN_ARCHIVE="$RUNNER_TEMP/kotlin-compiler-2.4.21.zip"
curl -fL --retry 4 --retry-all-errors \
  https://github.com/JetBrains/kotlin/releases/download/v2.4.21/kotlin-compiler-2.4.21.zip -o "$KOTLIN_ARCHIVE"
echo "7cc140e76daf416a0424a5557f99afd7ca89ebd463ea1101261e3e01c33e75cd  $KOTLIN_ARCHIVE" | sha256sum -c -
sudo install -d -m 0755 "$ROOTFS/opt/kotlin"
sudo unzip -q "$KOTLIN_ARCHIVE" -d "$ROOTFS/opt/kotlin"
sudo ln -sfn /opt/kotlin/kotlinc/bin/kotlinc "$ROOTFS/usr/local/bin/kotlinc"
sudo ln -sfn /opt/kotlin/kotlinc/bin/kotlin "$ROOTFS/usr/local/bin/kotlin"


# Install Gradle in the Ubuntu Linux runtime alongside the full Ubuntu JDK.
GRADLE_VERSION=9.9.4
GRADLE_ARCHIVE="$RUNNER_TEMP/gradle-$GRADLE_VERSION-bin.zip"
GRADLE_STAGE="$RUNNER_TEMP/oreshnik-gradle-$GRADLE_VERSION"
curl -fL --retry 4 --retry-all-errors "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip" -o "$GRADLE_ARCHIVE"
echo "b2e9488498a2495d12f499d55c9a16fc48b1961ef051d384e13276e333de9f9b  $GRADLE_ARCHIVE" | sha256sum -c -
rm -rf "$GRADLE_STAGE"
mkdir -p "$GRADLE_STAGE"
unzip -q "$GRADLE_ARCHIVE" -d "$GRADLE_STAGE"
test -x "$GRADLE_STAGE/gradle-$GRADLE_VERSION/bin/gradle"
sudo rm -rf "$ROOTFS/opt/gradle/gradle-$GRADLE_VERSION"
sudo install -d -m 0755 "$ROOTFS/opt/gradle"
sudo cp -a "$GRADLE_STAGE/gradle-$GRADLE_VERSION" "$ROOTFS/opt/gradle/"
sudo ln -sfn "/opt/gradle/gradle-$GRADLE_VERSION/bin/gradle" "$ROOTFS/usr/local/bin/gradle"
# Install available Ubuntu packages for static analysis and APK reverse engineering.
OPTIONAL_PACKAGES=()
for package in apktool jadx smali nikto sqlmap dirsearch wafw00f commix gobuster ffuf radare2 rizin; do
  if sudo chroot "$ROOTFS" apt-cache show "$package" >/dev/null 2>&1; then
    OPTIONAL_PACKAGES+=("$package")
  fi
done
if (("${#OPTIONAL_PACKAGES[@]}" > 0)); then
  sudo chroot "$ROOTFS" /usr/bin/env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "${OPTIONAL_PACKAGES[@]}"
fi

# Ship reproducible upstream Java CLI tools in Ubuntu when a Resolute package is
# unavailable. These are Linux-independent Java archives, not Android binaries.
TOOL_CACHE="$RUNNER_TEMP/oreshnik-linux-cli-tools"
rm -rf "$TOOL_CACHE"
mkdir -p "$TOOL_CACHE/jadx" "$TOOL_CACHE/smali"
JADX_ZIP="$TOOL_CACHE/jadx-1.5.7.zip"
curl -fL --retry 4 --retry-all-errors \
  https://github.com/skylot/jadx/releases/download/v1.5.7/jadx-1.5.7.zip -o "$JADX_ZIP"
echo "1755e4242ade71a077438723689f404079592ec7764a3a0572f98fef94ebcbf3  $JADX_ZIP" | sha256sum -c -
unzip -q "$JADX_ZIP" -d "$TOOL_CACHE/jadx"
JADX_HOME="$(find "$TOOL_CACHE/jadx" -type f -path '*/bin/jadx' -print -quit | sed 's#/bin/jadx$##')"
test -n "$JADX_HOME"
sudo rm -rf "$ROOTFS/opt/oreshnik-tools/jadx"
sudo mkdir -p "$ROOTFS/opt/oreshnik-tools"
sudo cp -a "$JADX_HOME" "$ROOTFS/opt/oreshnik-tools/jadx"
sudo tee "$ROOTFS/usr/local/bin/jadx" >/dev/null <<'EOF'
#!/bin/sh
exec /opt/oreshnik-tools/jadx/bin/jadx "$@"
EOF
sudo chmod 755 "$ROOTFS/usr/local/bin/jadx"

APKTOOL_JAR="$TOOL_CACHE/apktool-3.0.3.jar"
curl -fL --retry 4 --retry-all-errors \
  https://github.com/iBotPeaches/Apktool/releases/download/v3.0.3/apktool_3.0.3.jar -o "$APKTOOL_JAR"
echo "dbf930b076c6b9be08d57c449cacefc3bdd6b71ebd59b3066fc0e1f5b14f9423  $APKTOOL_JAR" | sha256sum -c -
sudo install -D -m 644 "$APKTOOL_JAR" "$ROOTFS/opt/oreshnik-tools/apktool.jar"
sudo tee "$ROOTFS/usr/local/bin/apktool" >/dev/null <<'EOF'
#!/bin/sh
exec java -jar /opt/oreshnik-tools/apktool.jar "$@"
EOF
sudo chmod 755 "$ROOTFS/usr/local/bin/apktool"

SMALI_VERSION=3.0.10
for tool in smali baksmali; do
  JAR="$TOOL_CACHE/smali/$tool.jar"
  curl -fL --retry 4 --retry-all-errors \
    "https://github.com/baksmali/smali/releases/download/$SMALI_VERSION/$tool-$SMALI_VERSION-fat-release.jar" -o "$JAR"
  if [ "$tool" = smali ]; then
    echo "32fa0e88a6c397b3922201adf5f3e534fbaed5a663c71d0c558c3ddce0af844a  $JAR" | sha256sum -c -
  else
    echo "37ae4a41a8886e15c20b8362fa4250f96bbdb55e1a608199ad8b5dff068b588f  $JAR" | sha256sum -c -
  fi
  sudo install -D -m 644 "$JAR" "$ROOTFS/opt/oreshnik-tools/$tool.jar"
  sudo tee "$ROOTFS/usr/local/bin/$tool" >/dev/null <<EOF
#!/bin/sh
exec java -jar /opt/oreshnik-tools/$tool.jar "\$@"
EOF
  sudo chmod 755 "$ROOTFS/usr/local/bin/$tool"
done

# ProjectDiscovery tools are built natively for Linux ARM64 with pinned releases.
sudo chroot "$ROOTFS" /usr/bin/env CGO_ENABLED=0 GOOS=linux GOARCH=arm64 GOBIN=/usr/local/bin GOPROXY=https://proxy.golang.org,direct \
  go install -ldflags="-s -w" github.com/projectdiscovery/nuclei/v3/cmd/nuclei@v3.11.1
sudo chroot "$ROOTFS" /usr/bin/env CGO_ENABLED=0 GOOS=linux GOARCH=arm64 GOBIN=/usr/local/bin GOPROXY=https://proxy.golang.org,direct \
  go install -ldflags="-s -w" github.com/projectdiscovery/httpx/cmd/httpx@v1.12.0
sudo chroot "$ROOTFS" /usr/bin/env CGO_ENABLED=0 GOOS=linux GOARCH=arm64 GOBIN=/usr/local/bin GOPROXY=https://proxy.golang.org,direct \
  go install -ldflags="-s -w" github.com/projectdiscovery/subfinder/v2/cmd/subfinder@v2.16.0
sudo chroot "$ROOTFS" /usr/bin/env CGO_ENABLED=0 GOOS=linux GOARCH=arm64 GOBIN=/usr/local/bin GOPROXY=https://proxy.golang.org,direct \
  go install -ldflags="-s -w" github.com/OJ/gobuster/v3@v3.8.2
sudo chroot "$ROOTFS" /usr/bin/env CGO_ENABLED=0 GOOS=linux GOARCH=arm64 GOBIN=/usr/local/bin GOPROXY=https://proxy.golang.org,direct \
  go install -ldflags="-s -w" github.com/ffuf/ffuf/v2@v2.3.0

# Python tools run only inside Ubuntu and use a dedicated venv. Nothing is embedded
# into the Android APK and project dependencies stay isolated from system Python.
sudo chroot "$ROOTFS" /usr/bin/env python3 -m venv /opt/oreshnik-python-tools
sudo chroot "$ROOTFS" /opt/oreshnik-python-tools/bin/pip install --no-cache-dir \
  'setuptools==80.9.0' 'dirsearch==0.4.3' 'wafw00f==2.3.1' 'requests==2.32.5' \
  'terminaltables==3.1.10' 'fuzzywuzzy==0.18.0' 'tld==0.13.1'
sudo chroot "$ROOTFS" /opt/oreshnik-python-tools/bin/python -c 'import pkg_resources; from dirsearch.dirsearch import main; print("dirsearch pkg_resources import OK")'
sudo chroot "$ROOTFS" /usr/bin/env bash -lc '
  set -e
  mkdir -p /opt/oreshnik-tools
  git clone --depth 1 https://github.com/sqlmapproject/sqlmap.git /opt/oreshnik-tools/sqlmap
  git clone --depth 1 https://github.com/commixproject/commix.git /opt/oreshnik-tools/commix
  git clone --depth 1 https://github.com/s0md3v/XSStrike.git /opt/oreshnik-tools/xsstrike
  /opt/oreshnik-python-tools/bin/pip install --no-cache-dir -r /opt/oreshnik-tools/xsstrike/requirements.txt
'
sudo tee "$ROOTFS/usr/local/bin/sqlmap" >/dev/null <<'EOF'
#!/bin/sh
exec /opt/oreshnik-python-tools/bin/python /opt/oreshnik-tools/sqlmap/sqlmap.py "$@"
EOF
sudo tee "$ROOTFS/usr/local/bin/dirsearch" >/dev/null <<'EOF'
#!/bin/sh
exec /opt/oreshnik-python-tools/bin/dirsearch "$@"
EOF
sudo tee "$ROOTFS/usr/local/bin/wafw00f" >/dev/null <<'EOF'
#!/bin/sh
exec /opt/oreshnik-python-tools/bin/wafw00f "$@"
EOF
sudo tee "$ROOTFS/usr/local/bin/commix" >/dev/null <<'EOF'
#!/bin/sh
exec /opt/oreshnik-python-tools/bin/python /opt/oreshnik-tools/commix/commix.py "$@"
EOF
sudo tee "$ROOTFS/usr/local/bin/xsstrike" >/dev/null <<'EOF'
#!/bin/sh
exec /opt/oreshnik-python-tools/bin/python /opt/oreshnik-tools/xsstrike/xsstrike.py "$@"
EOF
sudo tee "$ROOTFS/usr/local/bin/dexdump" >/dev/null <<'EOF'
#!/bin/sh
exec java -jar /opt/oreshnik-tools/baksmali.jar dump "$@"
EOF
sudo chmod 755 "$ROOTFS/usr/local/bin/dexdump"

sudo tee "$ROOTFS/usr/local/bin/python" >/dev/null <<'EOF'
#!/bin/sh
exec /usr/bin/python3 "$@"
EOF
sudo tee "$ROOTFS/usr/local/bin/pip" >/dev/null <<'EOF'
#!/bin/sh
exec /opt/oreshnik-python-tools/bin/pip "$@"
EOF
sudo tee "$ROOTFS/usr/local/bin/pip3" >/dev/null <<'EOF'
#!/bin/sh
exec /opt/oreshnik-python-tools/bin/pip3 "$@"
EOF
sudo chmod 755 "$ROOTFS/usr/local/bin/python" "$ROOTFS/usr/local/bin/pip" "$ROOTFS/usr/local/bin/pip3"
sudo chmod 755 "$ROOTFS/usr/local/bin/dirsearch" "$ROOTFS/usr/local/bin/wafw00f" \
  "$ROOTFS/usr/local/bin/commix" "$ROOTFS/usr/local/bin/xsstrike" "$ROOTFS/usr/local/bin/sqlmap"

# An Android app cannot run Ubuntu systemd services. Avoid service auto-starts and
# provide an explicit harmless diagnostic stub for scripts that probe systemctl.
sudo tee "$ROOTFS/usr/local/bin/oreshnik-service-status" >/dev/null <<'EOF'
#!/bin/sh
echo "systemd services are not managed inside Oreshnik PRoot userspace." >&2
exit 1
EOF
sudo chmod 755 "$ROOTFS/usr/local/bin/oreshnik-service-status"
sudo chmod 1777 "$ROOTFS/tmp"
sudo mkdir -p "$ROOTFS/proc" "$ROOTFS/sys" "$ROOTFS/dev" "$ROOTFS/run" "$ROOTFS/workspace" "$ROOTFS/root/.cache" "$ROOTFS/var/log/oreshnik" "$ROOTFS/opt/android-sdk"
sudo chmod 0755 "$ROOTFS/var/log/oreshnik" "$ROOTFS/opt/android-sdk"
sudo tee "$ROOTFS/etc/logrotate.d/oreshnik" >/dev/null <<'EOF'
/var/log/oreshnik/*.log {
    size 10M
    rotate 5
    compress
    delaycompress
    missingok
    notifempty
    copytruncate
}
EOF
sudo tee "$ROOTFS/usr/local/bin/oreshnik-log" >/dev/null <<'EOF'
#!/bin/sh
set -eu
umask 077
logdir=/var/log/oreshnik
logfile="$logdir/runtime.log"
mkdir -p "$logdir"
touch "$logfile"
chmod 600 "$logfile"
printf '%s %s\n' "$(date -Is)" "$*" >> "$logfile"
# PRoot has no systemd timer/cron daemon. Rotate automatically on log writes
# once the persistent app-private log reaches the configured 10 MiB threshold.
if [ "$(wc -c < "$logfile")" -ge 10485760 ]; then
    # logrotate is installed by Ubuntu under /usr/sbin, outside a minimal PATH.
    if [ -x /usr/sbin/logrotate ]; then
        /usr/sbin/logrotate -s "$logdir/logrotate.status" /etc/logrotate.d/oreshnik >/dev/null 2>&1 || true
    fi
fi
EOF
sudo chmod 0755 "$ROOTFS/usr/local/bin/oreshnik-log"

# Force a regular resolver file in the guest; the app binds an Android-network-aware
# resolver file to this location when a command starts.
sudo rm -f "$ROOTFS/etc/resolv.conf"
printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' | sudo tee "$ROOTFS/etc/resolv.conf" >/dev/null

# Keep only Ubuntu's package-managed libraries and tools; remove apt caches/locales
# that are generated by the device and not required for command execution.
sudo chroot "$ROOTFS" apt-get clean
sudo rm -rf "$ROOTFS/var/lib/apt/lists/"* "$ROOTFS/var/cache/apt/"* "$ROOTFS/usr/share/doc/"* "$ROOTFS/usr/share/man/"*
sudo find "$ROOTFS" -type d -name __pycache__ -prune -exec sudo rm -rf {} +
sudo find "$ROOTFS" -type f -name '*.pyc' -delete

# Preserve package inventory and a first-boot health record inside Ubuntu.
sudo chroot "$ROOTFS" dpkg-query -W -f='${binary:Package}=${Version}\n' | sudo tee "$ROOTFS/var/lib/oreshnik-packages.initial.txt" >/dev/null
sudo mkdir -p "$ROOTFS/var/lib/oreshnik"
GUEST_JAVA_HOME="/usr/lib/jvm/java-21-openjdk-arm64"
# Do not inherit JAVA_HOME from the GitHub runner. Its host Temurin path is not
# present inside this Ubuntu guest. Use a clean guest-only environment and avoid
# login-shell profile leakage during the Java/Gradle health check.
sudo chroot "$ROOTFS" /usr/bin/env -i \
  HOME=/root \
  PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  JAVA_HOME="$GUEST_JAVA_HOME" \
  JDK_HOME="$GUEST_JAVA_HOME" \
  LD_LIBRARY_PATH="$GUEST_JAVA_HOME/lib:$GUEST_JAVA_HOME/lib/server:$GUEST_JAVA_HOME/lib/jli" \
  bash -c 'printf "%s\\n" "Ubuntu ARM64 rootfs" "Python: $(python3 --version)" "Pip: $(/opt/oreshnik-python-tools/bin/pip --version)" "Java: $(java -version 2>&1 | head -n1)" "Javac: $(javac -version 2>&1)" "Gradle: $(gradle --version | grep -m1 Gradle)" "Git: $(git --version)" "APT: $(apt --version | head -n1)" "Architecture: $(dpkg --print-architecture)" > /var/lib/oreshnik/runtime-info.txt'

# The root filesystem archive must contain empty pseudo-filesystem mount points,
# never the host runner's live /proc, /sys or /dev contents.
cleanup_rootfs_mounts
trap - EXIT
sudo tar --numeric-owner --owner=0 --group=0 --hard-dereference --xattrs --acls \
  --exclude='./proc/*' --exclude='./sys/*' --exclude='./dev/*' --exclude='./run/*' \
  -czf "$OUTPUT/ubuntu-arm64-rootfs.tar.gz" -C "$ROOTFS" .

sha256sum "$OUTPUT/ubuntu-arm64-rootfs.tar.gz" | awk '{print $1}' > "$OUTPUT/ubuntu-runtime.sha256"
sudo du -sh "$ROOTFS" "$OUTPUT/ubuntu-arm64-rootfs.tar.gz"
ARCHIVE_BYTES="$(stat -c '%s' "$OUTPUT/ubuntu-arm64-rootfs.tar.gz")"
# Android expansion files are kept below the 2 GB per-file limit. The XAPK
# workflow splits the byte-identical gzip stream across main/patch OBB files.
OBB_PART_BYTES=$((1800 * 1024 * 1024))
ARCHIVE_PARTS=$(((ARCHIVE_BYTES + OBB_PART_BYTES - 1) / OBB_PART_BYTES))
if (( ARCHIVE_PARTS < 1 || ARCHIVE_PARTS > 2 )); then
  echo "::error::Ubuntu rootfs archive is ${ARCHIVE_BYTES} bytes and needs ${ARCHIVE_PARTS} OBB parts; only main + patch are supported."
  exit 1
fi
printf 'compressed_bytes=%s\n' "$ARCHIVE_BYTES" > "$OUTPUT/ubuntu-runtime.properties"
printf 'archive_parts=%s\n' "$ARCHIVE_PARTS" >> "$OUTPUT/ubuntu-runtime.properties"
printf 'expanded_bytes=%s\n' "$(sudo du -sb "$ROOTFS" | awk '{print $1}')" >> "$OUTPUT/ubuntu-runtime.properties"
printf 'rootfs=Ubuntu 26.04 LTS ARM64\narchitecture=arm64\npython=Ubuntu python3\njava=OpenJDK 21 JDK\ngradle=Gradle 9.9.4\npackage_manager=APT/dpkg\nandroid_sdk=installed separately inside Ubuntu from Settings\n' >> "$OUTPUT/ubuntu-runtime.properties"
cat "$OUTPUT/ubuntu-runtime.properties"
