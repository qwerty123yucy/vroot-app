#!/usr/bin/env bash
# Reproducible builder for the minimal Debian 13 (trixie) arm64 seed rootfs
# packaged when building vroot-app with -PwithSeedDebian=true.
#
# Output (defaults to build/seed-debian/assets to keep the git tree clean):
#   <out-dir>/debian-seed-arm64.tar.zst
#   <out-dir>/debian-seed-arm64.sha256
set -euo pipefail
umask 022

REPO="$(cd "$(dirname "$0")/.." && pwd)"
ASSETS_DIR="${VROOT_SEED_OUT_DIR:-${1:-$REPO/build/seed-debian/assets}}"
OUT_TAR_ZST="$ASSETS_DIR/debian-seed-arm64.tar.zst"
OUT_SHA="$ASSETS_DIR/debian-seed-arm64.sha256"
WORK="$(mktemp -d /tmp/vroot-seed-debian.XXXXXX)"
trap 'rm -rf "$WORK"' EXIT

SUITE="${VROOT_DEBIAN_SUITE:-trixie}"
MIRROR="${VROOT_DEBIAN_MIRROR:-http://deb.debian.org/debian}"
PACKAGES="${VROOT_SEED_PACKAGES:-ca-certificates,curl,less,nano,procps,netbase,locales,tzdata}"
MODE="${VROOT_MMDEBSTRAP_MODE:-fakechroot}"

mkdir -p "$ASSETS_DIR"
ROOTFS_DIR="$WORK/rootfs"
RAW_TAR="$WORK/debian-seed-arm64.tar"

echo "[1/4] Bootstrapping Debian $SUITE (arm64, minbase + $PACKAGES) via mmdebstrap --mode=$MODE..."
# Close any inherited extra FDs so mmdebstrap's InfoFD stays < 10 for /bin/sh (dash)
python3 -c 'import os, sys; os.closerange(3, 4096); os.execvp(sys.argv[1], sys.argv[1:])' \
    mmdebstrap \
    --mode="$MODE" \
    --variant=minbase \
    --architectures=arm64 \
    --include="$PACKAGES" \
    --aptopt='APT::Sandbox::User "root"' \
    --aptopt='Acquire::Languages "none"' \
    --dpkgopt='path-exclude=/usr/share/man/*' \
    --dpkgopt='path-exclude=/usr/share/info/*' \
    --dpkgopt='path-exclude=/usr/share/lintian/*' \
    --dpkgopt='path-exclude=/usr/share/doc/*' \
    --dpkgopt='path-include=/usr/share/doc/*/copyright' \
    --dpkgopt='path-exclude=/usr/share/locale/*' \
    --dpkgopt='path-include=/usr/share/locale/locale.alias' \
    --customize-hook='printf "en_US.UTF-8 UTF-8\n" > "$1/etc/locale.gen" && chroot "$1" /usr/sbin/locale-gen' \
    "$SUITE" \
    "$ROOTFS_DIR" \
    "$MIRROR"

echo "[2/4] Configuring container-ready APT, DNS, shell profile, and CA bundle..."
# Configure DEB822 Debian trixie sources (HTTPS-ready with ca-certificates)
rm -f "$ROOTFS_DIR/etc/apt/sources.list"
mkdir -p "$ROOTFS_DIR/etc/apt/sources.list.d" "$ROOTFS_DIR/etc/apt/apt.conf.d"
cat > "$ROOTFS_DIR/etc/apt/sources.list.d/debian.sources" <<'EOF'
Types: deb
URIs: https://deb.debian.org/debian
Suites: trixie trixie-updates
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp

Types: deb
URIs: https://deb.debian.org/debian-security
Suites: trixie-security
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp
EOF

# Unprivileged vroot runs under virtual uid=0; keep APT in root mode without _apt privilege drop
cat > "$ROOTFS_DIR/etc/apt/apt.conf.d/99vroot" <<'EOF'
APT::Sandbox::User "root";
Acquire::Languages "none";
EOF

# Standard DNS & loopback hosts
rm -f "$ROOTFS_DIR/etc/resolv.conf"
cat > "$ROOTFS_DIR/etc/resolv.conf" <<'EOF'
nameserver 8.8.8.8
nameserver 1.1.1.1
EOF
cat > "$ROOTFS_DIR/etc/hosts" <<'EOF'
127.0.0.1 localhost
::1       localhost ip6-localhost ip6-loopback
EOF
echo "localhost" > "$ROOTFS_DIR/etc/hostname"
chmod 0644 \
    "$ROOTFS_DIR/etc/apt/sources.list.d/debian.sources" \
    "$ROOTFS_DIR/etc/apt/apt.conf.d/99vroot" \
    "$ROOTFS_DIR/etc/resolv.conf" \
    "$ROOTFS_DIR/etc/hosts" \
    "$ROOTFS_DIR/etc/hostname"

# Ensure CA certificate bundle exists even under chrootless postinst
mkdir -p "$ROOTFS_DIR/etc/ssl/certs"
if [ ! -s "$ROOTFS_DIR/etc/ssl/certs/ca-certificates.crt" ]; then
    if [ -s /etc/ssl/certs/ca-certificates.crt ]; then
        cp /etc/ssl/certs/ca-certificates.crt "$ROOTFS_DIR/etc/ssl/certs/ca-certificates.crt"
    else
        find "$ROOTFS_DIR/usr/share/ca-certificates" -type f -name '*.crt' | sort | xargs cat > "$ROOTFS_DIR/etc/ssl/certs/ca-certificates.crt"
    fi
    chmod 0644 "$ROOTFS_DIR/etc/ssl/certs/ca-certificates.crt"
fi

# Clean root profile & bashrc
mkdir -p -m 0700 "$ROOTFS_DIR/root"
cat > "$ROOTFS_DIR/root/.profile" <<'EOF'
if [ -n "${BASH_VERSION:-}" ] && [ -f "$HOME/.bashrc" ]; then
    . "$HOME/.bashrc"
fi
export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
EOF
cat > "$ROOTFS_DIR/root/.bashrc" <<'EOF'
case $- in
    *i*) ;;
      *) return;;
esac
HISTCONTROL=ignoreboth
shopt -s histappend checkwinsize
PS1='\[\033[01;36m\]vroot\[\033[00m\]:\[\033[01;34m\]\w\[\033[00m\]# '
alias ls='ls --color=auto'
alias ll='ls -la'
alias grep='grep --color=auto'
EOF
chmod 0644 "$ROOTFS_DIR/root/.profile" "$ROOTFS_DIR/root/.bashrc"

# Fixed guest timezone and locale (America/Los_Angeles, en_US.UTF-8)
ln -sfn /usr/share/zoneinfo/America/Los_Angeles "$ROOTFS_DIR/etc/localtime"
printf 'America/Los_Angeles\n' > "$ROOTFS_DIR/etc/timezone"
printf 'en_US.UTF-8 UTF-8\n' > "$ROOTFS_DIR/etc/locale.gen"
printf 'LANG=en_US.UTF-8\n' > "$ROOTFS_DIR/etc/default/locale"
mkdir -p -m 0755 "$ROOTFS_DIR/etc/profile.d"
cat > "$ROOTFS_DIR/etc/profile.d/00-vroot-env.sh" <<'EOF'
export LANG="en_US.UTF-8"
export TZ="America/Los_Angeles"
EOF
chmod 0644 \
    "$ROOTFS_DIR/etc/timezone" \
    "$ROOTFS_DIR/etc/locale.gen" \
    "$ROOTFS_DIR/etc/default/locale" \
    "$ROOTFS_DIR/etc/profile.d/00-vroot-env.sh"
if [ ! -e "$ROOTFS_DIR/usr/lib/locale/locale-archive" ] \
    && [ ! -d "$ROOTFS_DIR/usr/lib/locale/en_US.utf8" ]; then
    echo "ERROR: en_US.UTF-8 locale was not generated inside the seed rootfs" >&2
    exit 1
fi

# Strip caches, machine-id, device nodes, and temporary files
rm -rf \
    "$ROOTFS_DIR/var/cache/apt/archives/"*.deb \
    "$ROOTFS_DIR/var/cache/apt/archives/partial" \
    "$ROOTFS_DIR/var/cache/apt/"*.bin \
    "$ROOTFS_DIR/var/lib/apt/lists/"* \
    "$ROOTFS_DIR/var/log/"*.log \
    "$ROOTFS_DIR/var/log/apt/"* \
    "$ROOTFS_DIR/tmp/"* \
    "$ROOTFS_DIR/dev/"* \
    "$ROOTFS_DIR/proc/"* \
    "$ROOTFS_DIR/sys/"* \
    "$ROOTFS_DIR/run/"*
: > "$ROOTFS_DIR/etc/machine-id"
mkdir -p -m 0755 "$ROOTFS_DIR/proc" "$ROOTFS_DIR/sys" "$ROOTFS_DIR/dev" "$ROOTFS_DIR/run" "$ROOTFS_DIR/mnt" "$ROOTFS_DIR/.l2s"
mkdir -p -m 1777 "$ROOTFS_DIR/tmp"

echo "[3/4] Packing deterministic tar & compressing with zstd -19 (standard <=8 MiB window)..."
tar \
    --sort=name \
    --numeric-owner \
    --owner=0 \
    --group=0 \
    --mtime='2026-01-01 00:00:00Z' \
    -C "$ROOTFS_DIR" \
    -cf "$RAW_TAR" \
    .

zstd -19 -T0 -f --rm "$RAW_TAR" -o "$OUT_TAR_ZST"

echo "[4/4] Verifying stream compatibility with bundled rescue/bin/zstdcat + busybox tar..."
"$REPO/rescue/bin/zstdcat" "$OUT_TAR_ZST" | "$REPO/rescue/bin/busybox" tar -tf - >/dev/null

SHA256="$(sha256sum "$OUT_TAR_ZST" | awk '{print $1}')"
SIZE_BYTES="$(stat -c %s "$OUT_TAR_ZST")"
SIZE_MIB="$(awk -v b="$SIZE_BYTES" 'BEGIN { printf "%.2f", b / 1048576 }')"
printf "debian-%s-%s\n" "$SUITE" "${SHA256:0:24}" > "$OUT_SHA"

echo "[OK] Built seed Debian rootfs: $OUT_TAR_ZST"
echo "     Size   : $SIZE_BYTES bytes ($SIZE_MIB MiB)"
echo "     SHA256 : $SHA256"
echo "     Stamp  : $(cat "$OUT_SHA")"
