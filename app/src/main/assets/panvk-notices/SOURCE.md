# PanVK for the validated Galaxy A50 configuration

AndroidPC packages the glibc ARM64 driver and four runtime dependencies used in the Galaxy A50 tests. `panvk-a50.zip` has SHA-256 `fc78958beaa5085422de23c701366f52248d1513b7cf01b4a02e4737333f7bb9`.

- `libvulkan_panfrost.so` comes from the glibc ARM64 release of Zenith Blue's PanVK kbase fork. AndroidPC removed the build-host `DT_RUNPATH` entry while preserving the linked libraries. See the upstream source, build script and release checksums. [Source tag](https://github.com/zenithblue-oss/panvk-kbase-android/tree/3c82008657f3edd44cc5fbed4c2f80f8a29c90fc) · [Release](https://github.com/zenithblue-oss/panvk-kbase-android/releases/tag/panvk-kbase-v26.3.1)
- `libSPIRV-Tools.so` was linked from Ubuntu Noble ARM64's `spirv-tools` version `2025.1~rc1-1~ubuntu0.24.04.2`. [Ubuntu source package](https://launchpad.net/ubuntu/+source/spirv-tools/2025.1~rc1-1~ubuntu0.24.04.2)
- `libwayland-client.so.0` comes from Debian ARM64 `libwayland-client0` version `1.24.0-2`. [Debian Wayland source](https://sources.debian.org/src/wayland/1.24.0-2/)
- `libxcb-dri3.so.0` and `libxcb-present.so.0` come from Debian ARM64 `libxcb` binaries version `1.17.0-2+b1`. [Debian libxcb source](https://sources.debian.org/src/libxcb/1.17.0-2/)

The accompanying notices apply to the bundled components. The tested Android configuration is Samsung SM-A505F with Android 14, Mali-G72 MC3 and Mint Beta 1413 (kernel 4.14.194, build of July 30, 2025).
