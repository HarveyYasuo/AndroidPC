#!/system/bin/sh
# AGB inside AndroidPC's real PRoot runtime.
#
# Runs the glibc AGB demo with the RootFS + PRoot that WindowsPC installs in
# files/runtime (RuntimeResolver/WineManager), instead of the external
# /data/local/tmp bundle. Everything is executed with the app UID, which is the
# same identity the app uses for its own child processes and the only UID the
# AGB host accepts (SO_PEERCRED).
#
# Preconditions:
#   1. Runtime kit installed (RootFS + PRoot cards in Ajustes > Motores).
#   2. "Preparar RootFS (amd64 + wine64)" finished (apt inside PRoot works).
#   3. AGB host listening: "Probar puente AGB (frame real)" in Ajustes >
#      Motor grafico adaptativo, or AgbBridge.start from the UI.
#   4. Guest artifacts pushed to files/agb/{guest,glibc} (build_guest.py).
#
# Usage (device shell):
#   adb shell "run-as com.harvey.androidpc.debug sh /data/local/tmp/agb/agb-proot-demo.sh"
#
# The PPM is written to files/agb/triangle-proot.ppm inside the app sandbox.

P=com.harvey.androidpc.debug
D=/data/user/0/$P/files
R=$D/runtime

export PROOT_TMP_DIR=$R/proot-tmp
export PROOT_LNK_ALLOW=1
export LD_LIBRARY_PATH=$R/proot-dist/root/lib
export PROOT_LOADER=$R/proot-dist/root/libexec/proot/loader
mkdir -p $R/proot-tmp $R/tmp

export AGB_SOCKET=@androidpc.agb
export VK_ICD_FILENAMES=/opt/agb/guest/agb_icd.json
export AGB_PPM=/opt/agb/triangle-proot.ppm

exec $R/proot-dist/root/bin/proot -0 -p -l \
    -r $R/rootfs \
    -b /proc:/proc -b /sys:/sys -b /dev:/dev \
    -b $R/tmp:/tmp \
    -b $D/agb:/opt/agb \
    -w /opt/agb \
    /opt/agb/guest/agb_demo
