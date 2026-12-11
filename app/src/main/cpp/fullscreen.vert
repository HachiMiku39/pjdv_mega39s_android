#version 450
layout(push_constant) uniform Settings { vec4 orientation; float phase; } pc;
layout(location=0) out vec2 uv;
void main() {
    uv = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    vec2 p = 2.0 * uv - 1.0;
    gl_Position = vec4(dot(pc.orientation.xy,p),dot(pc.orientation.zw,p),0.0,1.0);
}
