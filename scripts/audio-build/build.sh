#!/usr/bin/env bash
# PulseAudio 13 / arm64-v8a / API 26. Run through Git Bash on Windows.
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../.." && pwd)
BASE="$REPO/build/audio16"
NDK=${NDK_PATH:-"$BASE/tools/android-ndk-r28c"}
TC="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin"
export PATH="$BASE/tools/python:$BASE/tools/msys/usr/bin:$BASE/tools/pkgconf/PFiles64/pkgconf-3.0.10:$PATH"
test -x "$TC/clang.exe"
grep -q 'Pkg.Revision = 28.2.13676358' "$NDK/source.properties"
for tool in make m4 python pkg-config patch curl sha256sum; do command -v "$tool" >/dev/null; done
mkdir -p "$BASE/sources" "$BASE/work" "$BASE/root" "$BASE/output/modules"

fetch() {
    local name=$1 url=$2 hash=$3
    if [ ! -f "$BASE/sources/$name" ]; then curl -fsSL "$url" -o "$BASE/sources/$name"; fi
    echo "$hash  $BASE/sources/$name" | sha256sum -c -
}
fetch pulseaudio-13.0.tar.xz https://freedesktop.org/software/pulseaudio/releases/pulseaudio-13.0.tar.xz 961b23ca1acfd28f2bc87414c27bb40e12436efcf2158d29721b1e89f3f28057
fetch libtool-2.4.6.tar.gz https://ftp.gnu.org/gnu/libtool/libtool-2.4.6.tar.gz e3bd4d5d3d025a36c21dd6af7ea818a2afcd4dfc1ea5a17b39d7854bcd0c06e3
for source in pulseaudio-13.0 libtool-2.4.6; do
    if [ ! -d "$BASE/sources/$source" ]; then tar xf "$BASE/sources/$source".tar.* -C "$BASE/sources"; fi
done
UPSTREAM="$BASE/sources/upstream"
UPSTREAM_REF=77c8a7217c5746d44787e78f9b141e7503c981f4
if [ ! -d "$UPSTREAM/.git" ]; then
    git init "$UPSTREAM"
    git -C "$UPSTREAM" remote add origin https://github.com/brunodev85/pulseaudio-android.git
    git -C "$UPSTREAM" fetch --depth 1 origin "$UPSTREAM_REF"
    git -C "$UPSTREAM" checkout --detach FETCH_HEAD
fi
test "$(git -C "$UPSTREAM" rev-parse HEAD)" = "$UPSTREAM_REF"
if [ ! -f "$BASE/sources/pulseaudio-13.0/.androidpc-page-size" ]; then
    if ! grep -q '#error Android builds require sysconf' "$BASE/sources/pulseaudio-13.0/src/pulsecore/core-util.c"; then
        (cd "$BASE/sources/pulseaudio-13.0"; patch --batch -p1 < "$REPO/scripts/audio-build/pa-page-size.patch")
    fi
    touch "$BASE/sources/pulseaudio-13.0/.androidpc-page-size"
fi
export CC="$TC/clang.exe --target=aarch64-linux-android26"
export CXX="$TC/clang++.exe --target=aarch64-linux-android26"
export AR="$TC/llvm-ar.exe" RANLIB="$TC/llvm-ranlib.exe" STRIP="$TC/llvm-strip.exe"
export NM="$TC/llvm-nm.exe"
export CFLAGS="-O2 -fPIC -I$BASE/root/include -Wno-error=implicit-function-declaration -Wno-error=implicit-int -Wno-error=int-conversion -Wno-error=incompatible-function-pointer-types -Wno-error=incompatible-pointer-types"
export CPPFLAGS="-I$BASE/root/include"
export LDFLAGS="-L$BASE/root/lib -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"
export PKG_CONFIG_LIBDIR="$BASE/root/lib/pkgconfig" PKG_CONFIG_PATH="$BASE/root/lib/pkgconfig"
export CONFIG_SHELL=/bin/bash
# Upstream checks in generated autotools files. Git timestamps must not force
# regeneration with a different autotools version; no .ac/.am files are edited.
make() { command make "$@" ACLOCAL=true AUTOCONF=true AUTOMAKE=true AUTOHEADER=true; }
mkdir -p "$BASE/work/libtool" "$BASE/work/libsndfile" "$BASE/work/pulseaudio"
cd "$BASE/work/libtool"
if [ ! -f "$BASE/root/lib/libltdl.so" ]; then
if [ ! -f Makefile ]; then
    bash "$BASE/sources/libtool-2.4.6/libltdl/configure" --host=aarch64-linux-android --build=x86_64-pc-msys --prefix="$BASE/root" --enable-ltdl-install --enable-shared --disable-static
fi
make -j4
make install
fi
cd "$BASE/work/libsndfile"
if [ ! -f "$BASE/root/lib/libsndfile.so" ]; then
if [ ! -f Makefile ]; then
    bash "$UPSTREAM/libsndfile/configure" --host=aarch64-linux-android --build=x86_64-pc-msys --prefix="$BASE/root" --disable-external-libs --disable-alsa --disable-sqlite --disable-full-suite --disable-static --enable-shared
fi
python "$UPSTREAM/libsndfile/src/create_symbols_file.py" linux 1.0.28 > src/Symbols.gnu-binutils
make -C src -j4
make -C src install
fi

# Bionic configure overrides from the original Android port. No audio-version
# migration. execinfo exists in new NDKs but backtrace needs API 33, not API 26.
export ALLOW_UNRESOLVED_SYMBOLS=1
export ac_cv_func_mkfifo=no ac_cv_func_getuid=no ax_cv_PTHREAD_PRIO_INHERIT=no
export ac_cv_header_glob_h=no ac_cv_func_malloc_0_nonnull=yes ac_cv_func_realloc_0_nonnull=yes
export ac_cv_lib_ltdl_lt_dladvise_init=yes ac_cv_header_execinfo_h=no
export ax_cv_check_cflags__pedantic__Werror__std_gnu11=yes
cd "$BASE/work/pulseaudio"
if [ ! -f Makefile ]; then
    bash "$BASE/sources/pulseaudio-13.0/configure" --host=aarch64-linux-android --build=x86_64-pc-msys --prefix="$BASE/root" \
        --disable-static --enable-shared --disable-rpath --disable-nls --disable-x11 --disable-oss-wrapper \
        --disable-alsa --disable-esound --disable-waveout --disable-glib2 --disable-gtk3 --disable-gconf \
        --disable-avahi --disable-jack --disable-asyncns --disable-tcpwrap --disable-lirc --disable-dbus \
        --disable-bluez5 --disable-udev --disable-openssl --disable-manpages --disable-samplerate \
        --without-speex --with-database=simple --disable-orc --without-caps --without-fftw \
        --disable-systemd-daemon --disable-systemd-login --disable-systemd-journal --disable-webrtc-aec \
        --disable-tests --disable-neon-opt --disable-gsettings
fi
if grep -q '^global_symbol_pipe=""$' libtool; then
    echo 'libtool was configured without nm; use a clean build/audio16/work.' >&2
    exit 1
fi
# Only components actually bundled by AndroidPC; do not build optional LADSPA,
# command-line tools or unrelated modules with host-specific path assumptions.
make -C src -j4 PREOPEN_LIBS= pulseaudio libpulse.la libpulsecommon-13.0.la libpulsecore-13.0.la libprotocol-native.la module-native-protocol-unix.la
LIBS="$BASE/work/pulseaudio/src/.libs"
OUT="$BASE/output"
cp "$BASE/root/lib/libltdl.so" "$BASE/root/lib/libsndfile.so" "$OUT/"
cp "$LIBS/libpulse.so" "$LIBS/libpulsecommon-13.0.so" "$LIBS/libpulsecore-13.0.so" "$OUT/"
cp "$LIBS/pulseaudio" "$OUT/libpulseaudio.so"
cp "$LIBS/libprotocol-native.so" "$LIBS/module-native-protocol-unix.so" "$OUT/modules/"
# Use the original AAudio module, not another fork's buffering implementation.
$CC $CFLAGS $LDFLAGS -shared -I"$BASE/work/pulseaudio" -I"$BASE/sources/pulseaudio-13.0/src" \
    -L"$LIBS" "$UPSTREAM/pulseaudio-module/module-aaudio-sink.c" \
    -lpulsecore-13.0 -lpulsecommon-13.0 -lpulse -laaudio -Wl,--no-undefined \
    -Wl,-soname,module-aaudio-sink.so -o "$OUT/modules/module-aaudio-sink.so"
for binary in "$OUT/"*.so "$OUT/modules/"*.so; do "$STRIP" --strip-unneeded "$binary"; done
mkdir -p "$OUT/test"
$CC -O2 -fPIE -pie $LDFLAGS -I"$BASE/work/pulseaudio/src" -I"$BASE/sources/pulseaudio-13.0/src" \
    -L"$LIBS" "$REPO/scripts/audio-build/probe.c" -lpulse -lpulsecommon-13.0 -ldl \
    -Wl,--no-undefined -o "$OUT/test/libaudio16probe.so"
(cd "$OUT"; sha256sum ./*.so modules/*.so test/*.so > SHA256SUMS)
echo "Built audio stack: $OUT (verify ELF headers before copying into app/src)."
