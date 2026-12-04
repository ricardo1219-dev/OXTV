#!/bin/sh
set -eu

archive=$1
work_dir=$2
output_dir=$3
offline=$4
checksum=$5
source_url=$6
verify_source() {
    [ -f "$1" ] && printf '%s  %s\n' "$checksum" "$1" | /usr/bin/shasum -a 256 -c --status
}

if ! verify_source "$archive"; then
    if [ "$offline" = true ]; then
        printf '%s\n' "FFmpeg 滤镜源码尚未缓存，请先在线构建一次 Desktop" >&2
        exit 1
    fi
    mkdir -p "$(dirname "$archive")"
    download=$(/usr/bin/mktemp "$archive.XXXXXX")
    trap '/bin/rm -f "$download"' EXIT
    /usr/bin/curl --fail --location --silent --show-error --connect-timeout 15 --max-time 300 \
        --output "$download" "$source_url"
    if ! verify_source "$download"; then
        printf '%s\n' "FFmpeg 源码 SHA-256 不匹配" >&2
        exit 1
    fi
    /bin/mv "$download" "$archive"
fi

source_dir="$work_dir/source"
build_dir="$work_dir/compile"
mkdir -p "$source_dir" "$build_dir" "$output_dir/META-INF/licenses"
/usr/bin/tar -xJf "$archive" --strip-components 1 -C "$source_dir"

cd "$build_dir"
# Keep the MediaMP macOS filters and add the PCM equalizer's filters.
"$source_dir/configure" --quiet --disable-static --enable-shared --disable-programs \
    --disable-doc --disable-everything --disable-autodetect --disable-debug --enable-small \
    --disable-avdevice --disable-avformat --disable-avcodec --disable-network \
    --enable-swresample --enable-swscale --arch=arm64 --target-os=darwin \
    --install-name-dir=@loader_path \
    --extra-cflags="-arch arm64 -mmacosx-version-min=12.0" \
    --extra-ldflags="-arch arm64 -mmacosx-version-min=12.0 -Wl,-headerpad_max_install_names" \
    --enable-filter=aformat,anull,aresample,atrim,sine,crop,format,hflip,null,rotate,scale,transpose,trim,vflip,color,testsrc2,concat,volume,equalizer,alimiter

jobs=$(/usr/sbin/sysctl -n hw.logicalcpu 2>/dev/null || printf '4')
/usr/bin/make -s -j "$jobs" libavfilter/libavfilter.11.dylib

for name in libavfilter.dylib libavfilter.11.dylib libavfilter.11.4.100.dylib; do
    output="$output_dir/$name"
    /bin/cp libavfilter/libavfilter.11.dylib "$output"
    /usr/bin/install_name_tool -id "@loader_path/$name" "$output"
    /usr/bin/codesign --force --sign - "$output"
done
/bin/cp "$source_dir/COPYING.LGPLv2.1" "$output_dir/META-INF/licenses/ffmpeg-avfilter-LGPL-2.1.txt"
