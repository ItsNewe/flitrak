#version 300 es
layout(location = 0) in vec3 aPos;
uniform mat4 uVP;
uniform vec3 uColor;
out vec3 vCol;
void main() { vCol = uColor; gl_Position = uVP * vec4(aPos, 1.0); }
