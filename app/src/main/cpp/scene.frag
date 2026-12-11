#version 450
layout(location=0) in vec2 uv;
layout(location=0) out vec4 color;
layout(push_constant) uniform Settings { vec4 orientation; float phase; } pc;
void main() {
    vec2 p = uv * vec2(1280,720);
    vec2 grid = abs(mod(p + 32.0,64.0)-32.0);
    vec3 base = mix(vec3(.055,.12,.16),vec3(.11,.28,.32),1.0-uv.y);
    base += .05 * (1.0-smoothstep(.0,1.3,min(grid.x,grid.y)));
    float wave = 365.0 + 75.0 * sin(uv.x*11.0+pc.phase*1.6) * sin(uv.x*3.141593);
    float distanceToWave = abs(p.y-wave);
    base += vec3(.09,.55,.47) * exp(-distanceToWave*.13);
    base = mix(base,vec3(.63,1.0,.85),1.0-smoothstep(.6,2.0,distanceToWave));
    float marker = abs(p.x - (40.0 + 1200.0*fract(pc.phase*.17)));
    if (marker < 2.0 && abs(p.y-545.0)<14.0) base=vec3(.7,1.,.86);
    vec2 edge=min(p,vec2(1280,720)-p);
    if (max(edge.x,edge.y)<46.0 && min(edge.x,edge.y)>14.0) {
        if (uv.y < .5) base=uv.x<.5 ? vec3(.1,.85,.72) : vec3(.99,.73,.18);
        else base=uv.x<.5 ? vec3(.23,.58,1.) : vec3(.99,.45,.65);
    }
    color=vec4(base,1.);
}
