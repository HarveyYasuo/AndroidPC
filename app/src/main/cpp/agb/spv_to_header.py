#!/usr/bin/env python3
"""Converts prebuilt .spv files into the agb_shaders.h C header.

This is a build-time helper used to refresh `agb_shaders.h` from the
reference glslang output. The committed header is what the app and the glibc
guest compile against, so neither needs glslang at build time.

Both demo scenes are generated from `shaders/*.spv` (compiled once with
glslang 16.6.0 for Vulkan 1.1):

    python spv_to_header.py > agb_shaders.h
"""
import os
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SHADERS = os.path.join(HERE, "shaders")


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


# (C array name, .spv file, byte count macro)
MODULES = [
    ("agb_vertex_spirv", "triangle.vert.spv", "AGB_VERTEX_SPIRV_BYTES"),
    ("agb_fragment_spirv", "triangle.frag.spv", "AGB_FRAGMENT_SPIRV_BYTES"),
    ("agb_texture_vertex_spirv", "texture.vert.spv", None),
    ("agb_texture_fragment_spirv", "texture.frag.spv", None),
]


def main():
    out = None
    args = sys.argv[1:]
    if len(args) == 2 and args[0] == "--out":
        out = args[1]
        args = []
    if args:
        raise SystemExit("usage: spv_to_header.py [--out agb_shaders.h]")
    lines = ["/* Generated from glslang Vulkan 1.1 SPIR-V -- do not edit by hand. */",
             "#ifndef AGB_SHADERS_H",
             "#define AGB_SHADERS_H"]
    for name, spv, macro in MODULES:
        words = read_words(os.path.join(SHADERS, spv))
        lines.append("")
        lines.append(emit_array(name, words))
        if macro:
            lines.append("")
            lines.append("#define %s (sizeof(%s))" % (macro, name))
    lines.append("")
    lines.append("#endif /* AGB_SHADERS_H */")
    text = "\n".join(lines) + "\n"
    if out:
        with open(out, "w", encoding="ascii", newline="\n") as fh:
            fh.write(text)
    else:
        sys.stdout.write(text)


if __name__ == "__main__":
    main()
