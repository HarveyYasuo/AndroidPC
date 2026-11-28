cmake_minimum_required(VERSION 3.18)
project(androidpc_gpu_probe LANGUAGES C)

# Small stock-Android Vulkan diagnostic. No PanVK code/binaries shipped.
add_library(androidpc_gpu_probe SHARED
        androidpc_gpu_probe.c
        androidpc_agb_probe.c
        agb/agb_client.c
        agb/agb_host.c
        agb/agb_bc.c
        agb/agb_spirv.c
        agb/agb_caps.c
        agb/agb_triangle.c
        agb/agb_jni.c)
target_compile_features(androidpc_gpu_probe PRIVATE c_std_11)
target_include_directories(androidpc_gpu_probe PRIVATE agb)
target_link_libraries(androidpc_gpu_probe vulkan log)
