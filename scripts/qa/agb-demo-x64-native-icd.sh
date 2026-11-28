#!/system/bin/sh
# Same as agb-demo-x64.sh but selects the aarch64 AGB ICD: Box64 substitutes
# the native (aarch64) libvulkan loader for the x86_64 one, so the ICD that the
# loader can actually dlopen is the native build.
export AGB_ICD=/opt/agb/guest/agb_icd.json
export AGB_PPM=/opt/agb/triangle-x64-nativeicd.ppm
export AGB_VK_LOADER_DEBUG=error
exec /system/bin/sh /data/local/tmp/agb/agb-demo-x64.sh
