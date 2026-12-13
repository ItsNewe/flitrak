#version 300 es
precision highp float;
uniform sampler2D uDay;
uniform sampler2D uNight;
uniform vec4 uDayUv;   // scale xy, offset zw into an ancestor tile
uniform vec4 uNightUv;
uniform vec3 uSun;
uniform vec3 uEye;
in vec2 vUv;
in vec3 vPos;
out vec4 o;
void main() {
    vec3 n = normalize(vPos);
    float s = dot(n, uSun); // sine of the sun's elevation
    vec3 c = texture(uDay, vUv * uDayUv.xy + uDayUv.zw).rgb * mix(0.07, 1.0, smoothstep(-0.08, 0.08, s));
    // power curve keeps city cores, drops the diffuse glow that blurs into blobs when magnified
    float lights = pow(dot(texture(uNight, vUv * uNightUv.xy + uNightUv.zw).rgb, vec3(0.3, 0.5, 0.2)), 1.8) * 1.3;
    c += vec3(1.0, 0.78, 0.45) * lights * (1.0 - smoothstep(-0.1, 0.0, s)); // on after sunset, full by ~-6 deg
    c += vec3(1.0, 0.45, 0.15) * 0.22 * (1.0 - smoothstep(0.0, 0.06, abs(s))); // day/night boundary
    float rim = pow(1.0 - max(dot(n, normalize(uEye - vPos)), 0.0), 4.0);
    c += vec3(0.3, 0.55, 1.0) * rim * (0.15 + 0.85 * smoothstep(-0.2, 0.2, s)); // atmosphere
    o = vec4(c, 1.0);
}
