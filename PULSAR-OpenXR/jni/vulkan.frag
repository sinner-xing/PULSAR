#version 450
layout(location=0) in vec2 uv;
layout(location=0) out vec4 color;
layout(binding=0) uniform sampler2D source;
layout(push_constant) uniform Layer {
    vec4 rotation;
    vec4 origin;
    vec4 geometry; // projection tan bounds or panel width, height, radius, arc
    vec4 rect;
    ivec4 mode; // eye, panel, alpha mode, debug flags
} layer;

vec2 ray(vec2 p, float r2, float scale, float focal) {
    float x = r2 / scale;
    float k = ((((1.6040*x-3.2770)*x+2.3060)*x-0.4853)*x+0.3699)*x+0.9989;
    return p * (k/focal);
}

vec2 project(vec2 xy) {
    vec4 q = layer.rotation;
    vec3 v = vec3(xy,-1);
    v += 2.0*cross(q.xyz,cross(q.xyz,v)+q.w*v);
    vec4 g = layer.geometry;
    if (layer.mode.y == 0) {
        if (v.z >= 0.0) return vec2(-1);
        return (v.xy / -v.z - g.xz) / (g.yw - g.xz);
    }
    vec3 o = layer.origin.xyz;
    if (g.w == 0.0) {
        if (o.z <= 0.0 || v.z >= 0.0) return vec2(-1);
        return (o.xy - v.xy*(o.z/v.z))/g.xy+0.5;
    }
    if (g.z == 0.0) { o = vec3(0); g.z = 1.0; }
    float a = dot(v.xz,v.xz), b = dot(o.xz,v.xz);
    float d = b*b - a*(dot(o.xz,o.xz)-g.z*g.z);
    if (a <= 0.0 || d < 0.0) return vec2(-1);
    float t = (sqrt(d)-b)/a;
    if (t <= 0.0) return vec2(-1);
    vec3 hit = o + v*t;
    return vec2(atan(hit.x,-hit.z)/g.w,hit.y/g.y)+0.5;
}

vec4 readAt(vec2 p) {
    vec2 edge = 0.5 / vec2(textureSize(source,0));
    vec4 r = layer.rect;
    vec2 st = r.xy + vec2(p.x,1.0-p.y)*r.zw;
    return textureLod(source,clamp(st,r.xy+edge,r.xy+r.zw-edge),0.0);
}

vec3 rgb(vec2 r,vec2 g,vec2 b,vec2 offset) {
    return vec3(readAt(r+offset).r,readAt(g+offset).g,readAt(b+offset).b);
}

void main() {
    bool left = layer.mode.x == 0;
    vec2 p = uv;
    if ((layer.mode.w & 1) != 0)
        p = left ? vec2(p.y,1.0-p.x) : vec2(1.0-p.y,p.x);
    vec2 r,g,b;
    bool distort = (layer.mode.w & 2) != 0;
    if (distort) {
        p = (p-0.5)*0.0384 + (left ? vec2(0.000024,0) : vec2(0,0.000024));
        float d = dot(p,p);
        if (d > 0.000440) discard;
        r = project(ray(p,d,0.00032652487,0.027403153));
        g = project(ray(p,d,0.00032400000,0.027297000));
        b = project(ray(p,d,0.00031933689,0.027099855));
    } else {
        g = project((p-0.5)*2.0*1.0913084);
        r = g; b = g;
    }
    if (any(lessThan(g,vec2(0))) || any(greaterThan(g,vec2(1)))) discard;
    color = readAt(g);
    color.r = readAt(r).r;
    color.b = readAt(b).b;
    if (layer.mode.z == 0) color.a = 1;
    if (layer.mode.y == 0) {
        float radius = length(g-0.5);
        if (radius < 0.15 && color.a == 1.0) {
            vec2 dx = vec2(1.0/1552.0,0);
            vec3 sum = rgb(r,g,b,dx)+rgb(r,g,b,-dx)+rgb(r,g,b,dx.yx)+rgb(r,g,b,-dx.yx);
            color.rgb = mix(clamp(3.0*color.rgb-0.5*sum,0.0,1.0),color.rgb,radius/0.15);
        }
        if (distort) color *= smoothstep(0.0,0.015,min(min(g.x,g.y),min(1.0-g.x,1.0-g.y)));
    }
    if (layer.mode.z == 2) color.rgb *= color.a;
    if ((layer.mode.w & 4) != 0) {
        vec3 c = clamp(color.rgb,0.0,1.0);
        color.rgb = mix(c*12.92,1.055*pow(c,vec3(1.0/2.4))-0.055,step(vec3(0.0031308),c));
    }
}
