#!/system/bin/sh
# AGB texture demo inside AndroidPC's PRoot runtime.
#
# Same environment as agb-proot-demo.sh, but runs the scene that needs the
# descriptor/sampler/push-constant/indexed-draw subset. The host must already
# be listening (Ajustes > Motor grafico adaptativo > Probar puente AGB).
#
# Usage (device shell):
#   adb shell "run-as com.harvey.androidpc.debug sh /data/local/tmp/agb/agb-texture-demo.sh"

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
export AGB_PPM=/opt/agb/texture-proot.ppm

exec $R/proot-dist/root/bin/proot -0 -p -l \
    -r $R/rootfs \
    -b /proc:/proc -b /sys:/sys -b /dev:/dev \
    -b $R/tmp:/tmp \
    -b $D/agb:/opt/agb \
    -w /opt/agb \
    /opt/agb/guest/agb_texture_demo
