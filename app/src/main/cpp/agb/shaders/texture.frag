#version 450
/* AGB texture demo fragment shader (Vulkan 1.1, GLSL 450). */
layout(location = 0) in vec2 vUV;

layout(set = 0, binding = 1) uniform sampler2D tex;

layout(push_constant) uniform Push {
    vec4 tint;
} pc;

layout(location = 0) out vec4 outColor;

void main() {
    outColor = texture(tex, vUV) * pc.tint;
}
