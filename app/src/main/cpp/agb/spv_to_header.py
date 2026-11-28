#!/usr/bin/env python3
"""Converts prebuilt .spv files into the agb_shaders.h C header.

This is a build-time helper used to refresh `agb_shaders.h` from the
reference glslang output. The committed header is what the app and the glibc
guest compile against, so neither needs glslang at build time.

    python spv_to_header.py tri.vert.spv tri.frag.spv > agb_shaders.h
"""
import struct
import sys


def read_words(path):
    with open(path, "rb") as handle:
        data = handle.read()
    if len(data) % 4:
        raise SystemExit("unaligned SPIR-V file: %s" % path)
    words = struct.unpack("<%dI" % (len(data) // 4), data)
    if not words or words[0] != 0x07230203:
        raise SystemExit("not a SPIR-V module: %s" % path)
    return words


def emit_array(name, words):
    lines = ["static const unsigned int %s[] = {" % name]
    for i in range(0, len(words), 6):
        chunk = ", ".join("0x%08Xu" % w for w in words[i:i + 6])
        lines.append("    %s," % chunk)
    lines.append("};")
    return "\n".join(lines)


def main():
    if len(sys.argv) != 3:
        raise SystemExit("usage: spv_to_header.py <vertex.spv> <fragment.spv>")
    vs = read_words(sys.argv[1])
    fs = read_words(sys.argv[2])
    print("/* Generated from glslang Vulkan 1.0 SPIR-V -- do not edit by hand. */")
    print("#ifndef AGB_SHADERS_H")
    print("#define AGB_SHADERS_H")
    print()
    print(emit_array("agb_vertex_spirv", vs))
    print()
    print(emit_array("agb_fragment_spirv", fs))
    print()
    print("#define AGB_VERTEX_SPIRV_BYTES (sizeof(agb_vertex_spirv))")
    print("#define AGB_FRAGMENT_SPIRV_BYTES (sizeof(agb_fragment_spirv))")
    print()
    print("#endif /* AGB_SHADERS_H */")


if __name__ == "__main__":
    main()
