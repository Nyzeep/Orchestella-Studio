#version 450
layout(push_constant) uniform Plot { vec4 viewport; vec4 ink; } p;
layout(location=0) in vec2 local;
layout(location=1) flat in float segment;
layout(location=0) out vec4 color;
void main() {
    float alpha;
    if (segment < 0.0) {
        alpha = mix(0.30, 0.02, gl_FragCoord.y / p.viewport.y);
    } else {
        float d = length(vec2(local.x - clamp(local.x, 0.0, segment), local.y));
        alpha = 1.0 - smoothstep(p.viewport.w - 0.65, p.viewport.w + 0.65, d);
    }
    color = vec4(p.ink.rgb, alpha);
}
