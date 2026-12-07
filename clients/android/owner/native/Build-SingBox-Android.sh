#!/bin/sh
set -eu
# Linux / WSL. Requires Go >= 1.25.5 and the Linux Android NDK r28c.
# Rebuilds the pinned upstream source; no credentials or live VPS are involved.
script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
project_dir=$(dirname "$script_dir")
build_dir=${LETHE_NATIVE_BUILD_DIR:-"$script_dir/build"}
: "${ANDROID_NDK_ROOT:?Set ANDROID_NDK_ROOT to android-ndk-r28c}"
toolchain="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64"
test -x "$toolchain/bin/aarch64-linux-android29-clang"
command -v go >/dev/null
mkdir -p "$build_dir"
source_archive="$build_dir/sing-box-v1.14.4-source.tar.gz"
if [ ! -f "$source_archive" ]; then
  curl -fL 'https://github.com/SagerNet/sing-box/archive/refs/tags/v1.14.4.tar.gz' -o "$source_archive"
fi
printf '%s  %s\n' '0958ccd23b1ea9a141d715d15478b1e040fd04bcca19d8ff5529636b1b753e18' "$source_archive" | sha256sum -c -
if [ ! -d "$build_dir/sing-box-1.14.4" ]; then
  tar -xzf "$source_archive" -C "$build_dir"
fi
export GOCACHE=${GOCACHE:-"$build_dir/go-cache"}
export GOMODCACHE=${GOMODCACHE:-"$build_dir/go-modules"}
export GOPATH=${GOPATH:-"$build_dir/go-path"}
export GOOS=android GOARCH=arm64 CGO_ENABLED=1
export CC="$toolchain/bin/aarch64-linux-android29-clang"
export CXX="$toolchain/bin/aarch64-linux-android29-clang++"
cd "$build_dir/sing-box-1.14.4"
destination="$project_dir/app/src/main/jniLibs/arm64-v8a/libsingbox.so"
mkdir -p "$(dirname "$destination")"
go build -trimpath -buildmode=pie -tags=with_quic \
  -ldflags='-s -w -buildid= -X github.com/sagernet/sing-box/constant.Version=1.14.4-lethe -extldflags=-Wl,-z,max-page-size=16384,-z,common-page-size=16384' \
  -o "$destination" ./cmd/sing-box
"$toolchain/bin/llvm-readelf" -l "$destination"
sha256sum "$destination"
