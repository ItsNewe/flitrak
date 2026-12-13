#version 300 es
// buildings of a zoom 14 tile, drawn with the terrain tile T they stand in and its textures. A 2 km tile is flat to
// 0.1 m, so positions are offsets in the tile's own east/north/up frame: no trigonometry per vertex
layout(location = 0) in vec2 aXY; // zoom 14 tile units + 4096 (4096 units a side)
layout(location = 1) in vec2 aC;  // the building's centre, same units: where its ground height is read
layout(location = 2) in vec2 aHU; // decimetres: height above the ground, distance along the wall
layout(location = 3) in vec3 aN;  // east, north, up
uniform mat4 uVP;
uniform vec3 uOrigin; // tile centre, km
uniform vec3 uEast;
uniform vec3 uNorth;
uniform vec3 uUp;
uniform float uK; // km per tile unit
uniform vec4 uSub; // zoom 14 tile fraction to T's: scale xy, offset zw
uniform vec4 uDayUv; // T's textures: scale xy, offset zw into an ancestor tile
uniform vec4 uNightUv;
uniform vec4 uHeightUv;
uniform sampler2D uDay;
uniform sampler2D uNight;
uniform sampler2D uHeight;
uniform float uExag;
uniform vec3 uSun;
out vec2 vUv;   // roof: T's imagery
out vec2 vWall; // metres along the wall, above the ground
out float vShade;
out float vRoof;
flat out vec3 vTint;
flat out float vLights;
flat out vec2 vSeed;
void main() {
    vec2 st = (aXY - 4096.0) / 4096.0;
    vec2 c = clamp(((aC - 4096.0) / 4096.0) * uSub.xy + uSub.zw, 0.0, 1.0);
    float ground = texture(uHeight, ((c * uHeightUv.xy + uHeightUv.zw) * GRID + 0.5) / GRID1).r; // as the terrain
    vec2 local = (aXY - 6144.0) * uK; // from the tile centre; tile y runs south
    vec3 p = uOrigin + uEast * local.x - uNorth * local.y + uUp * (ground * uExag + aHU.x / 10000.0);
    vec3 n = uEast * aN.x + uNorth * aN.y + uUp * aN.z;
    float s = dot(uUp, uSun); // sine of the sun's elevation
    vUv = st * uSub.xy + uSub.zw;
    vWall = vec2(aHU.y, aHU.x) / 10.0;
    vRoof = aN.z;
    vShade = mix(0.05, 1.0, smoothstep(-0.08, 0.08, s)) * (0.65 + 0.35 * max(dot(n, uSun), 0.0));
    // walls: the photo's colour around the building, lightened
    vTint = mix(texture(uDay, c * uDayUv.xy + uDayUv.zw).rgb, vec3(0.85, 0.82, 0.78), 0.5);
    // lit windows after sunset, where the city-lights layer says people live
    vLights = (1.0 - smoothstep(-0.1, 0.0, s)) *
        min(1.0, 3.0 * dot(texture(uNight, c * uNightUv.xy + uNightUv.zw).rgb, vec3(0.3, 0.5, 0.2)));
    vSeed = c;
    gl_Position = uVP * vec4(p, 1.0);
}
