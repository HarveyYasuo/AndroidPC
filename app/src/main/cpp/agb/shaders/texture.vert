#version 450
/* AGB texture demo vertex shader (Vulkan 1.1, GLSL 450). */
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUV;

layout(set = 0, binding = 0) uniform UBO {
    vec4 offset;
} ubo;

layout(location = 0) out vec2 vUV;

void main() {
    gl_Position = vec4(aPos + ubo.offset.xy, 0.0, 1.0);
    vUV = aUV;
}
