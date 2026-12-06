#!/usr/bin/env bash
# Build all four jar resources even on the Linux release runner. Zig is build-only.
set -eu
out=$1
jdk=$2
cache=$3
source_dir=$(cd "$(dirname "$0")" && pwd)
version=0.15.2
case $(uname -s) in Darwin) os=macos; jnios=darwin ;; Linux) os=linux; jnios=linux ;; *) exit 1 ;; esac
case $(uname -m) in arm64|aarch64) arch=aarch64 ;; x86_64) arch=x86_64 ;; *) exit 1 ;; esac
zig=$(command -v zig || :)
if [ -z "$zig" ] || [ "$("$zig" version)" != "$version" ]; then
    pkg="zig-$arch-$os-$version"
    zig="$cache/$pkg/zig"
    if [ ! -x "$zig" ]; then
        case "$arch-$os" in
            aarch64-linux) sum=958ed7d1e00d0ea76590d27666efbf7a932281b3d7ba0c6b01b0ff26498f667f ;;
            x86_64-linux) sum=02aa270f183da276e5b5920b1dac44a63f1a49e55050ebde3aecc9eb82f93239 ;;
            aarch64-macos) sum=3cc2bab367e185cdfb27501c4b30b1b0653c28d9f73df8dc91488e66ece5fa6b ;;
            x86_64-macos) sum=375b6909fc1495d16fc2c7db9538f707456bfc3373b14ee83fdd3e22b3d43f7f ;;
        esac
        mkdir -p "$cache"
        tmp=$(mktemp -d "$cache/download.XXXXXXXX")
        trap 'rm -rf "$tmp"' EXIT
        curl -fsSL --http1.1 --retry 5 --retry-delay 2 --retry-all-errors \
            "https://ziglang.org/download/$version/$pkg.tar.xz" -o "$tmp/compiler.tar.xz"
        (cd "$tmp" && printf '%s  compiler.tar.xz\n' "$sum" | shasum -a 256 -c -)
        mkdir "$tmp/unpacked"
        tar -xf "$tmp/compiler.tar.xz" -C "$tmp/unpacked"
        mv "$tmp/unpacked/$pkg" "$cache/"
    fi
fi
for cpu in x86_64 aarch64; do
    for system in linux macos; do
        case "$system-$cpu" in
            linux-*) key="linux-$cpu"; target="$cpu-linux-gnu.2.17"; ext=so ;;
            macos-x86_64) key=darwin-x86_64; target=x86_64-macos.11.0.0; ext=dylib ;;
            macos-aarch64) key=darwin-arm64; target=aarch64-macos.11.0.0; ext=dylib ;;
        esac
        mkdir -p "$out/seatd-exchange/$key"
        "$zig" cc -target "$target" -shared -fPIC -Os -s -Wall -Wextra -Werror \
            -I"$jdk/include" -I"$jdk/include/$jnios" "$source_dir/exchange.c" -o "$out/seatd-exchange/$key/libsplice_exchange.$ext"
    done
done
