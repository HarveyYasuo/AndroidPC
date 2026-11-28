#!/system/bin/sh
# First D3D11 attempt through the AGB Vulkan ICD:
#   dxvk-smoke.exe -> Wine d3d11 (DXVK 1.10.3) -> winevulkan -> native libvulkan
#   (Box64 wrapped) -> aarch64 AGB ICD -> Bionic host -> Mali-G72.
#
# Installs DXVK into the prepared prefix (idempotent), starts the embedded
# Xvfb, and runs the smoke test. The ICD is the aarch64 build because Box64
# substitutes the native loader, which cannot dlopen x86_64 ICDs.
P=com.harvey.androidpc.debug
D=/data/user/0/$P/files
R=$D/runtime
export PROOT_TMP_DIR=$R/proot-tmp
export PROOT_LNK_ALLOW=1
export LD_LIBRARY_PATH=$R/proot-dist/root/lib
export PROOT_LOADER=$R/proot-dist/root/libexec/proot/loader
mkdir -p $R/proot-tmp $R/tmp $D/agb/dxvk-logs
APK=$(/system/bin/pm path $P | /system/bin/sed 's/^package://')
LIB=$(/system/bin/dirname $APK)/lib/arm64
export HOME=/tmp
export WINEPREFIX=/opt/agb/prefix64
export WINEARCH=win64
export WINEDEBUG=${AGB_WINEDEBUG:--all}
export DISPLAY=:0
export BOX64_DLSYM_ERROR=0
export BOX64_MMAP32BIT=1
export AGB_SOCKET=@androidpc.agb
export VK_ICD_FILENAMES=/opt/agb/guest/agb_icd.json
export VK_LOADER_DEBUG=${AGB_VK_LOADER_DEBUG:-error}
export DXVK_LOG_LEVEL=${AGB_DXVK_LOG_LEVEL:-info}
export DXVK_LOG_PATH=/opt/agb/dxvk-logs
export DXVK_HUD=0
exec $R/proot-dist/root/bin/proot -0 -p -l \
    -r $R/rootfs \
    -b /proc:/proc -b /sys:/sys -b /dev:/dev \
    -b $R/tmp:/tmp \
    -b $D/agb:/opt/agb \
    -b $LIB/libbox64.so:/usr/bin/box64 \
    -b $LIB/libxvfb.so:/usr/bin/Xvfb \
    -w /opt/agb \
    /bin/sh -c '
        for f in /opt/agb/dxvk/x64/*.dll; do
            /bin/cp -f "$f" /opt/agb/prefix64/drive_c/windows/system32/
        done
        /usr/bin/box64 /opt/wine/bin/wine reg add "HKCU\\Software\\Wine\\DllOverrides" \
            /v d3d11 /d native /f >/dev/null 2>&1
        /usr/bin/box64 /opt/wine/bin/wine reg add "HKCU\\Software\\Wine\\DllOverrides" \
            /v dxgi /d native /f >/dev/null 2>&1
        /usr/bin/Xvfb :0 -screen 0 640x480x24 >/tmp/xvfb.log 2>&1 &
        /bin/sleep 2
        /usr/bin/box64 /opt/wine/bin/wine /opt/agb/dxvk-smoke.exe
        rc=$?
        echo "dxvk-smoke exit=$rc"
    '
