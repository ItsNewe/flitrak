#version 300 es
// instanced aircraft: model space x forward, y up, z right; oriented in the local east/north/up frame
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aNrm;
layout(location = 2) in vec4 iPos;   // world km, heading rad
layout(location = 3) in vec2 iStyle; // length km, colour index
uniform mat4 uVP;
uniform vec3 uSun;
out vec3 vCol;
const vec3 COLS[4] = vec3[4](vec3(1.0, 0.85, 0.3), vec3(0.6), vec3(0.9, 0.15, 0.15), vec3(0.3, 0.9, 1.0));
void main() {
    vec3 up = normalize(iPos.xyz);
    vec3 east = normalize(vec3(up.z, 0.0, -up.x) + vec3(1e-6, 0.0, 0.0));
    vec3 north = cross(up, east);
    vec3 f = north * cos(iPos.w) + east * sin(iPos.w);
    vec3 r = cross(f, up);
    vec3 n = f * aNrm.x + up * aNrm.y + r * aNrm.z;
    vCol = COLS[int(iStyle.y)] * (0.55 + 0.45 * abs(dot(n, uSun)));
    gl_Position = uVP * vec4(iPos.xyz + (f * aPos.x + up * aPos.y + r * aPos.z) * iStyle.x, 1.0);
}
