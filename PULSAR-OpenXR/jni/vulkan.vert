#version 450
layout(location=0) out vec2 uv;
void main() {
    vec2 p = vec2(gl_VertexIndex == 1 ? 2 : 0, gl_VertexIndex == 2 ? 2 : 0);
    gl_Position = vec4(p*2.0-1.0,0,1);
    uv = vec2(p.x,1.0-p.y);
}
