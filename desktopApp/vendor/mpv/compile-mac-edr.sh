#!/bin/sh
set -eu
sources=$1
work=$2
output=$3
jdk=$4
runtime=$5
ffmpeg=$6
offline=$7
vendor=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$sources" "$work/lib" "$work/headers/libavcodec" "$output"

case "${runtime##*/}" in
    mediamp-mpv-runtime-macos-arm64-0.5.3.jar) ;;
    *) printf '%s\n' "更新 MediaMP 时需同步更新 HDR 显示桥及版本校验" >&2; exit 1 ;;
esac

source_archive() {
    archive="$sources/$1"
    checksum=$2
    url=$3
    if [ -f "$archive" ] && printf '%s  %s\n' "$checksum" "$archive" | /usr/bin/shasum -a 256 -c --status; then
        return
    fi
    if [ "$offline" = true ]; then
        printf '%s\n' "HDR 显示桥源码尚未缓存，请先在线构建一次 Desktop" >&2
        exit 1
    fi
    download=$(/usr/bin/mktemp "$archive.XXXXXX")
    trap '/bin/rm -f "$download"' EXIT
    /usr/bin/curl --fail --location --silent --show-error --connect-timeout 15 --max-time 300 --output "$download" "$url"
    printf '%s  %s\n' "$checksum" "$download" | /usr/bin/shasum -a 256 -c --status
    /bin/mv "$download" "$archive"
}

source_archive mediamp-0.5.3.tar.gz d59e75318dffec6688b3341bd0008f8e873f0a357b81fafd8d47555a1f733ed6 \
    https://codeload.github.com/open-ani/mediamp/tar.gz/refs/tags/v0.5.3
source_archive mpv-0.41.0.tar.gz ee21092a5ee427353392360929dc64645c54479aefdb5babc5cfbb5fad626209 \
    https://codeload.github.com/mpv-player/mpv/tar.gz/refs/tags/v0.41.0

/usr/bin/tar -xzf "$sources/mediamp-0.5.3.tar.gz" -C "$work" \
    mediamp-0.5.3/LICENSE mediamp-0.5.3/mediamp-mpv/src/cpp
/usr/bin/tar -xzf "$sources/mpv-0.41.0.tar.gz" -C "$work" mpv-0.41.0/include/mpv
/usr/bin/tar -xOJf "$ffmpeg" ffmpeg-8.0.4/libavcodec/jni.h > "$work/headers/libavcodec/jni.h"
/usr/bin/unzip -joq "$runtime" 'lib*.dylib' -d "$work/lib"

cpp="$work/mediamp-0.5.3/mediamp-mpv/src/cpp"
(cd "$cpp" && /usr/bin/patch -p0 -i "$vendor/macos-edr.patch")
/usr/bin/clang++ -std=c++17 -O2 -fPIC -fobjc-arc -mmacosx-version-min=12.0 \
    -Wno-deprecated-declarations -dynamiclib -I "$cpp/include" -I "$vendor" \
    -I "$jdk/include" -I "$jdk/include/darwin" -I "$work/mpv-0.41.0/include" -I "$work/headers" \
    -L "$work/lib" -lmpv -lavcodec -framework AppKit -framework Metal -framework IOSurface \
    -framework OpenGL -framework QuartzCore -framework CoreGraphics -framework ImageIO \
    -Wl,-install_name,@loader_path/libmediampv.dylib "$cpp"/*.cpp "$cpp/render_macos.mm" \
    -o "$output/libmediampv.dylib"
/usr/bin/codesign --force --sign - "$output/libmediampv.dylib"
/bin/mkdir -p "$output/META-INF"
/bin/cp "$work/mediamp-0.5.3/LICENSE" "$output/META-INF/LICENSE-MediaMP.txt"
