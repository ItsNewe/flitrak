#version 300 es
// globe surface: one shared grid mapped onto a Web Mercator tile, lifted by its height samples
layout(location = 0) in vec3 aST; // s, t within the tile, 1 = skirt
uniform mat4 uVP;
uniform vec4 uTile; // Mercator x0, y0, size, skirt depth km
uniform vec4 uHeightUv; // scale xy, offset zw into an ancestor's height grid
uniform float uExag; // relief exaggeration
uniform sampler2D uHeight; // km at the grid vertices, at texel centres
out vec2 vUv;
out vec3 vPos;
const float PI = 3.14159265;
void main() {
    vec2 m = uTile.xy + aST.xy * uTile.z;
    float lat = m.y <= 0.0 ? PI / 2.0 : m.y >= 1.0 ? -PI / 2.0 : atan(sinh(PI * (1.0 - 2.0 * m.y))); // poles fill the caps
    float lon = m.x * 2.0 * PI - PI;
    vec2 a = aST.xy * uHeightUv.xy + uHeightUv.zw;
    float h = texture(uHeight, (a * GRID + 0.5) / GRID1).r;
    vPos = (6371.0 + h * uExag - aST.z * uTile.w) * vec3(cos(lat) * sin(lon), sin(lat), cos(lat) * cos(lon));
    vUv = aST.xy;
    gl_Position = uVP * vec4(vPos, 1.0);
}
