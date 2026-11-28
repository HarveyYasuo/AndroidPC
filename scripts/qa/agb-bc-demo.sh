#!/system/bin/sh
# AGB BC texture demo inside AndroidPC's PRoot runtime.
#
# Creates BC1/BC2/BC3/BC4/BC5/BC6H/BC7 textures with a three-level mip chain,
# uploads real blocks and samples mip 0 and mip 1 through the AGB ICD. The host
# decodes the blocks into the replacement formats the driver really supports.
# The host must already be listening (Ajustes > Motor grafico adaptativo >
# Probar puente AGB).
#
# Usage (device shell):
#   adb shell "run-as com.harvey.androidpc.debug sh /data/local/tmp/agb/agb-bc-demo.sh"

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

exec $R/proot-dist/root/bin/proot -0 -p -l \
    -r $R/rootfs \
    -b /proc:/proc -b /sys:/sys -b /dev:/dev \
    -b $R/tmp:/tmp \
    -b $D/agb:/opt/agb \
    -w /opt/agb \
    /opt/agb/guest/agb_bc_demo
