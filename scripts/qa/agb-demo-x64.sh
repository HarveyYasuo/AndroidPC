#!/system/bin/sh
# x86_64 AGB demo inside AndroidPC's PRoot runtime, under Box64.
#
# Proves the Wine path end to end minus Wine: the x86_64 glibc binaries run
# under Box64, which wraps the rootfs' native aarch64 libvulkan.so.1, so the
# ICD that gets loaded is the aarch64 one in /opt/agb/guest. That is exactly
# the configuration winevulkan ends up in; the x86_64 ICD build
# (/opt/agb/guest-x64) is only a dlopen probe for a pure x86_64 process.
#
# Usage (device shell), host must already be listening:
#   adb shell "run-as com.harvey.androidpc.debug sh /data/local/tmp/agb/agb-demo-x64.sh"

P=com.harvey.androidpc.debug
D=/data/user/0/$P/files
R=$D/runtime

export PROOT_TMP_DIR=$R/proot-tmp
export PROOT_LNK_ALLOW=1
export LD_LIBRARY_PATH=$R/proot-dist/root/lib
export PROOT_LOADER=$R/proot-dist/root/libexec/proot/loader
mkdir -p $R/proot-tmp $R/tmp

export AGB_SOCKET=@androidpc.agb
export VK_ICD_FILENAMES=${AGB_ICD:-/opt/agb/guest/agb_icd.json}
export VK_LOADER_DEBUG=${AGB_VK_LOADER_DEBUG:-error}
export AGB_PPM=/opt/agb/triangle-x64.ppm
export BOX64_DLSYM_ERROR=0
export BOX64_MMAP32BIT=1

APK=$(/system/bin/pm path $P | /system/bin/sed 's/^package://')
LIB=$(/system/bin/dirname $APK)/lib/arm64

exec $R/proot-dist/root/bin/proot -0 -p -l \
    -r $R/rootfs \
    -b /proc:/proc -b /sys:/sys -b /dev:/dev \
    -b $R/tmp:/tmp \
    -b $D/agb:/opt/agb \
    -b $LIB/libbox64.so:/usr/bin/box64 \
    -w /opt/agb \
    /usr/bin/box64 /opt/agb/guest-x64/agb_demo
