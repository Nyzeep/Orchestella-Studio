#version 450
// One instance per pair of adjacent samples. Vertices 0..5 are the fill,
// 6..11 the stroke, including room for a round anti-aliased join.
layout(location=0) in float left;
layout(location=1) in float right;
layout(push_constant) uniform Plot { vec4 viewport; vec4 ink; } p;
layout(location=0) out vec2 local;
layout(location=1) flat out float segment;
const vec2 corner[6] = vec2[6](vec2(0,0),vec2(0,1),vec2(1,0),vec2(1,0),vec2(0,1),vec2(1,1));
void main() {
    vec2 size = p.viewport.xy;
    float dx = size.x / (p.viewport.z - 1.0);
    vec2 a = vec2(dx * float(gl_InstanceIndex), left * size.y);
    vec2 b = vec2(dx * float(gl_InstanceIndex + 1), right * size.y);
    vec2 uv = corner[gl_VertexIndex % 6];
    vec2 pos;
    if (gl_VertexIndex < 6) {
        segment = -1.0;
        local = vec2(0);
        pos = mix(a, b, uv.x);
        pos.y = mix(pos.y, size.y, uv.y);
    } else {
        segment = length(b-a);
        vec2 dir = (b-a) / segment;
        float pad = p.viewport.w + 1.0;
        local = vec2(mix(-pad,segment+pad,uv.x), (uv.y*2.0-1.0)*pad);
        pos = a + local.x*dir + local.y*vec2(-dir.y,dir.x);
    }
    gl_Position = vec4(2.0 * pos / size - 1.0, 0, 1);
}
