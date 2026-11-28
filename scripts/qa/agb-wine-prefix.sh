#!/system/bin/sh
# Creates (once) the Wine prefix used for the AGB/DXVK experiments and starts
# the embedded Xvfb it renders into. Safe to re-run: wineboot only initialises
# the prefix when WINEPREFIX is missing or incomplete.
P=com.harvey.androidpc.debug
D=/data/user/0/$P/files
R=$D/runtime
export PROOT_TMP_DIR=$R/proot-tmp
export PROOT_LNK_ALLOW=1
export LD_LIBRARY_PATH=$R/proot-dist/root/lib
export PROOT_LOADER=$R/proot-dist/root/libexec/proot/loader
mkdir -p $R/proot-tmp $R/tmp $D/agb/prefix64
APK=$(/system/bin/pm path $P | /system/bin/sed 's/^package://')
LIB=$(/system/bin/dirname $APK)/lib/arm64
export HOME=/tmp
export WINEPREFIX=/opt/agb/prefix64
export WINEARCH=win64
export WINEDEBUG=-all
export DISPLAY=:0
export BOX64_DLSYM_ERROR=0
export BOX64_MMAP32BIT=1
exec $R/proot-dist/root/bin/proot -0 -p -l \
    -r $R/rootfs \
    -b /proc:/proc -b /sys:/sys -b /dev:/dev \
    -b $R/tmp:/tmp \
    -b $D/agb:/opt/agb \
    -b $LIB/libbox64.so:/usr/bin/box64 \
    -b $LIB/libxvfb.so:/usr/bin/Xvfb \
    -w /opt/agb \
    /bin/sh -c '/usr/bin/Xvfb :0 -screen 0 640x480x24 >/tmp/xvfb.log 2>&1 & /bin/sleep 2; exec /usr/bin/box64 /opt/wine/bin/wineboot -i'
