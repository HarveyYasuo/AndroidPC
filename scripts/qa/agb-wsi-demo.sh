#!/system/bin/sh
# AGB WSI demo: real present through VK_KHR_xlib_surface + VK_KHR_swapchain.
#
# Starts the embedded Xvfb, then runs agb_swapchain_demo inside PRoot. The
# demo clears three swapchain images, presents each one and reads the X11
# window back with XGetImage, so a PASS means the pixels really reached the
# window the app shows in its SurfaceView. The host must already be listening
# (Ajustes > Motor grafico adaptativo > Probar puente AGB).
#
# Usage (device shell):
#   adb shell "run-as com.harvey.androidpc.debug sh /data/local/tmp/agb/agb-wsi-demo.sh"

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

export DISPLAY=:0
export AGB_SOCKET=@androidpc.agb
export VK_ICD_FILENAMES=/opt/agb/guest/agb_icd.json
export VK_LOADER_DEBUG=${AGB_VK_LOADER_DEBUG:-error}
export AGB_PPM=/opt/agb/swapchain-demo.ppm

exec $R/proot-dist/root/bin/proot -0 -p -l \
    -r $R/rootfs \
    -b /proc:/proc -b /sys:/sys -b /dev:/dev \
    -b $R/tmp:/tmp \
    -b $D/agb:/opt/agb \
    -b $LIB/libxvfb.so:/usr/bin/Xvfb \
    -w /opt/agb \
    /bin/sh -c '
        /usr/bin/Xvfb :0 -screen 0 640x480x24 >/tmp/xvfb.log 2>&1 &
        /bin/sleep 2
        /opt/agb/guest/agb_swapchain_demo
        rc=$?
        echo "agb-wsi exit=$rc"
    '
