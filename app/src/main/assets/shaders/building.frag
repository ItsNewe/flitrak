#version 300 es
precision highp float;
uniform sampler2D uDay;
uniform vec4 uDayUv;
in vec2 vUv;
in vec2 vWall;
in float vShade;
in float vRoof;
flat in vec3 vTint;
flat in float vLights;
flat in vec2 vSeed;
out vec4 o;
float hash(vec2 p) { return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453); }
void main() {
    if (vRoof > 0.5) { // the aerial photo of the roof itself
        o = vec4(texture(uDay, clamp(vUv, 0.0, 1.0) * uDayUv.xy + uDayUv.zw).rgb * vShade, 1.0);
        return;
    }
    // façade: 3 m window bays, 3.2 m storeys
    vec2 cell = vWall / vec2(3.0, 3.2);
    vec2 f = fract(cell);
    float win = step(0.25, f.x) * step(f.x, 0.75) * step(0.3, f.y) * step(f.y, 0.85) * step(0.0, cell.y);
    // a cell under ~2 px would shimmer: fade to its average
    float fade = clamp(2.0 - 4.0 * max(fwidth(cell.x), fwidth(cell.y)), 0.0, 1.0);
    win = mix(0.2, win, fade);
    float lit = step(0.6, hash(floor(cell) + vSeed * 4096.0)) * vLights;
    vec3 c = mix(vTint, vec3(0.16, 0.2, 0.25), win) * vShade + win * lit * vec3(1.0, 0.78, 0.45);
    o = vec4(c, 1.0);
}
