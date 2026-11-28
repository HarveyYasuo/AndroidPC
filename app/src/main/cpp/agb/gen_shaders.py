#!/usr/bin/env python3
"""Generates the two SPIR-V modules used by the AGB triangle demo.

No spirv-tools/glslang is required: the modules are assembled word by word
from the SPIR-V 1.0 specification. The output is committed as
`agb_shaders.h`, so the app and the glibc guest share the exact same bytes.

    python gen_shaders.py > agb_shaders.h
"""
import struct

MAGIC = 0x07230203
VERSION = 0x00010000

OP_CAPABILITY = 17
OP_MEMORY_MODEL = 14
OP_ENTRY_POINT = 15
OP_EXECUTION_MODE = 16
OP_TYPE_VOID = 19
OP_TYPE_FLOAT = 22
OP_TYPE_VECTOR = 23
OP_TYPE_POINTER = 32
OP_TYPE_FUNCTION = 33
OP_CONSTANT = 43
OP_FUNCTION = 54
OP_FUNCTION_END = 56
OP_VARIABLE = 59
OP_LOAD = 61
OP_STORE = 62
OP_COMPOSITE_CONSTRUCT = 80
OP_COMPOSITE_EXTRACT = 81
OP_DECORATE = 71
OP_LABEL = 248

STORAGE_INPUT = 1
STORAGE_OUTPUT = 3
EXEC_VERTEX = 0
EXEC_FRAGMENT = 4
DECORATION_BUILTIN = 11
DECORATION_LOCATION = 30
BUILTIN_POSITION = 0
EXECUTION_MODE_ORIGIN_UPPER_LEFT = 7


def f32_bits(value):
    return struct.unpack("<I", struct.pack("<f", value))[0]


def instructions_to_words(instructions):
    words = []
    for inst in instructions:
        words.extend(inst)
    return words


def module(bound, instructions):
    header = [MAGIC, VERSION, 0, bound, 0]
    return header + instructions_to_words(instructions)


def entry_point(exec_model, entry_id, name, interface_ids):
    raw = name.encode("utf-8") + b"\0"
    while len(raw) % 4:
        raw += b"\0"
    name_words = list(struct.unpack("<%dI" % (len(raw) // 4), raw))
    body = [exec_model, entry_id] + name_words + interface_ids
    return [OP_ENTRY_POINT, len(body) + 1] + body


def vertex_module():
    # ids
    ID_VOID = 1
    ID_FN = 2
    ID_F32 = 3
    ID_V2 = 4
    ID_V3 = 5
    ID_V4 = 6
    ID_PTR_IN_V2 = 7
    ID_PTR_IN_V3 = 8
    ID_PTR_OUT_V3 = 9
    ID_PTR_OUT_V4 = 10
    ID_F0 = 11
    ID_F1 = 12
    ID_IN_POS = 13
    ID_IN_COLOR = 14
    ID_VCOLOR = 15
    ID_GLPOS = 16
    ID_MAIN = 17
    ID_LABEL = 18
    ID_POS = 19
    ID_COL = 20
    ID_PX = 21
    ID_PY = 22
    ID_P4 = 23

    inst = [
        [OP_CAPABILITY, 2, 1],                      # Shader
        [OP_MEMORY_MODEL, 3, 0, 1],                 # Logical, GLSL450
        entry_point(EXEC_VERTEX, ID_MAIN, "main",
                    [ID_IN_POS, ID_IN_COLOR, ID_VCOLOR, ID_GLPOS]),
        [OP_DECORATE, 4, ID_GLPOS, DECORATION_BUILTIN, BUILTIN_POSITION],
        [OP_DECORATE, 4, ID_IN_POS, DECORATION_LOCATION, 0],
        [OP_DECORATE, 4, ID_IN_COLOR, DECORATION_LOCATION, 1],
        [OP_DECORATE, 4, ID_VCOLOR, DECORATION_LOCATION, 0],
        [OP_TYPE_VOID, 2, ID_VOID],
        [OP_TYPE_FUNCTION, 3, ID_FN, ID_VOID],
        [OP_TYPE_FLOAT, 3, ID_F32, 32],
        [OP_TYPE_VECTOR, 4, ID_V2, ID_F32, 2],
        [OP_TYPE_VECTOR, 4, ID_V3, ID_F32, 3],
        [OP_TYPE_VECTOR, 4, ID_V4, ID_F32, 4],
        [OP_TYPE_POINTER, 4, ID_PTR_IN_V2, STORAGE_INPUT, ID_V2],
        [OP_TYPE_POINTER, 4, ID_PTR_IN_V3, STORAGE_INPUT, ID_V3],
        [OP_TYPE_POINTER, 4, ID_PTR_OUT_V3, STORAGE_OUTPUT, ID_V3],
        [OP_TYPE_POINTER, 4, ID_PTR_OUT_V4, STORAGE_OUTPUT, ID_V4],
        [OP_CONSTANT, 4, ID_F32, ID_F0, f32_bits(0.0)],
        [OP_CONSTANT, 4, ID_F32, ID_F1, f32_bits(1.0)],
        [OP_VARIABLE, 4, ID_PTR_IN_V2, ID_IN_POS, STORAGE_INPUT],
        [OP_VARIABLE, 4, ID_PTR_IN_V3, ID_IN_COLOR, STORAGE_INPUT],
        [OP_VARIABLE, 4, ID_PTR_OUT_V3, ID_VCOLOR, STORAGE_OUTPUT],
        [OP_VARIABLE, 4, ID_PTR_OUT_V4, ID_GLPOS, STORAGE_OUTPUT],
        [OP_FUNCTION, 5, ID_VOID, ID_MAIN, 0, ID_FN],
        [OP_LABEL, 2, ID_LABEL],
        [OP_LOAD, 4, ID_V2, ID_POS, ID_IN_POS],
        [OP_LOAD, 4, ID_V3, ID_COL, ID_IN_COLOR],
        [OP_COMPOSITE_EXTRACT, 5, ID_F32, ID_PX, ID_POS, 0],
        [OP_COMPOSITE_EXTRACT, 5, ID_F32, ID_PY, ID_POS, 1],
        [OP_COMPOSITE_CONSTRUCT, 7, ID_V4, ID_P4, ID_PX, ID_PY, ID_F0, ID_F1],
        [OP_STORE, 3, ID_GLPOS, ID_P4],
        [OP_STORE, 3, ID_VCOLOR, ID_COL],
        [OP_FUNCTION_END, 1],
    ]
    return module(24, inst)


def fragment_module():
    ID_VOID = 1
    ID_FN = 2
    ID_F32 = 3
    ID_V3 = 4
    ID_V4 = 5
    ID_PTR_IN_V3 = 6
    ID_PTR_OUT_V4 = 7
    ID_F1 = 8
    ID_IN_COLOR = 9
    ID_OUT_COLOR = 10
    ID_MAIN = 11
    ID_LABEL = 12
    ID_COL = 13
    ID_V4C = 14

    inst = [
        [OP_CAPABILITY, 2, 1],
        [OP_MEMORY_MODEL, 3, 0, 1],
        entry_point(EXEC_FRAGMENT, ID_MAIN, "main", [ID_IN_COLOR, ID_OUT_COLOR]),
        [OP_EXECUTION_MODE, 3, ID_MAIN, EXECUTION_MODE_ORIGIN_UPPER_LEFT],
        [OP_DECORATE, 4, ID_IN_COLOR, DECORATION_LOCATION, 0],
        [OP_DECORATE, 4, ID_OUT_COLOR, DECORATION_LOCATION, 0],
        [OP_TYPE_VOID, 2, ID_VOID],
        [OP_TYPE_FUNCTION, 3, ID_FN, ID_VOID],
        [OP_TYPE_FLOAT, 3, ID_F32, 32],
        [OP_TYPE_VECTOR, 4, ID_V3, ID_F32, 3],
        [OP_TYPE_VECTOR, 4, ID_V4, ID_F32, 4],
        [OP_TYPE_POINTER, 4, ID_PTR_IN_V3, STORAGE_INPUT, ID_V3],
        [OP_TYPE_POINTER, 4, ID_PTR_OUT_V4, STORAGE_OUTPUT, ID_V4],
        [OP_CONSTANT, 4, ID_F32, ID_F1, f32_bits(1.0)],
        [OP_VARIABLE, 4, ID_PTR_IN_V3, ID_IN_COLOR, STORAGE_INPUT],
        [OP_VARIABLE, 4, ID_PTR_OUT_V4, ID_OUT_COLOR, STORAGE_OUTPUT],
        [OP_FUNCTION, 5, ID_VOID, ID_MAIN, 0, ID_FN],
        [OP_LABEL, 2, ID_LABEL],
        [OP_LOAD, 4, ID_V3, ID_COL, ID_IN_COLOR],
        [OP_COMPOSITE_CONSTRUCT, 6, ID_V4, ID_V4C, ID_COL, ID_F1],
        [OP_STORE, 3, ID_OUT_COLOR, ID_V4C],
        [OP_FUNCTION_END, 1],
    ]
    return module(15, inst)


def emit_array(name, words):
    lines = ["static const unsigned int %s[] = {" % name]
    for i in range(0, len(words), 6):
        chunk = ", ".join("0x%08Xu" % w for w in words[i:i + 6])
        lines.append("    %s," % chunk)
    lines.append("};")
    return "\n".join(lines)


def main():
    vs = vertex_module()
    fs = fragment_module()
    print("/* Generated by gen_shaders.py -- do not edit by hand. */")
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
