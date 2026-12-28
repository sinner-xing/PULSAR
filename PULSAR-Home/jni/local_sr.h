#pragma once

namespace ph {
// Trained on synthetic subpixel edges, strokes, corners and sinusoids.
// 8 luma differences + 4 phase features -> 24 ReLU units -> luma residual.
// Four hidden units per group. GLSL matrix constructors take columns.
static constexpr const char* kLocalSr = R"GLSL(
uniform bool uLocalSr;

float srPredict(vec4 a, vec4 b, vec2 phase) {
    vec2 p = phase * (1.0 - phase);
    vec4 f = vec4(p, 4.0 * p * (2.0 * phase - 1.0));
    float y = 0.0;
    vec4 h;
    h = mat4(
            -0.4592608, -0.7556909, -0.1213978, 0.1076934,
            0.8264452, -0.4115185, 0.7873341, -0.7594205,
            0.1025678, -0.9225154, -0.0714820, -0.0676588,
            1.2615802, -0.7844524, 0.8914858, -0.8260117) * a
      + mat4(
            0.1738178, -0.2466092, 0.9228055, -0.1190488,
            -0.4075685, -0.2016082, -0.2539605, 0.0854199,
            0.3155198, -0.7933956, 0.9278978, -0.2190659,
            0.7961208, -0.8714458, -0.3022207, -1.5944546) * b
      + mat4(
            -0.0883053, -0.2113123, 0.3247035, 0.1289171,
            0.0088050, -0.2822122, 0.2691252, 0.0048115,
            0.1951129, 0.0116989, -0.0189232, 0.0270759,
            0.0723890, -0.0376519, 0.0638850, 0.0803620) * f
      + vec4(-0.2666349, -0.0113457, 0.0391383, -0.1208432);
    y += dot(max(h, 0.0), vec4(0.2953447, -0.2524072, -0.3498413, 0.3441511));
    h = mat4(
            0.9126021, 0.2693366, -0.2690493, -0.0553679,
            0.6281658, -0.2456108, 0.5800752, 1.2279822,
            0.4241528, 0.2191837, 1.2488490, -0.3451730,
            0.7351189, -0.7121022, 0.9939514, -0.6093758) * a
      + mat4(
            0.5994128, 0.8649863, 0.4393460, -0.2434237,
            0.0426133, 0.2766630, -0.0521939, -0.0434722,
            1.1382784, -0.4177778, 0.7872818, 1.0567088,
            0.5601848, 0.3969444, 0.0660670, -0.2292835) * b
      + mat4(
            -0.0959791, 0.5528511, 0.1060218, -0.4729767,
            -0.1285263, -0.0159736, -0.1281618, 1.1247023,
            0.0798610, 0.2817221, 0.0675859, 0.0154686,
            0.0082312, 0.0278779, -0.0873014, -0.0059172) * f
      + vec4(-0.0523354, -0.5444809, -0.0777361, -0.1383215);
    y += dot(max(h, 0.0), vec4(0.3040373, -0.2911507, -0.2782137, -0.1293040));
    h = mat4(
            -0.2199890, 0.0361887, 0.3829795, 0.8996729,
            0.0378895, -0.0988527, 0.0555455, -1.0864828,
            -0.0137819, 0.1819084, 0.2484516, -0.3163993,
            0.2871041, 1.0602185, -1.0933553, -0.9185305) * a
      + mat4(
            0.1574616, -0.5898732, -1.2409105, 0.2628291,
            0.0091721, 0.3466660, 0.1071211, 0.0130481,
            0.1041123, -0.1149594, 0.1079798, 0.0546491,
            -0.0864097, 0.1107229, 0.4671946, -0.8534407) * b
      + mat4(
            -0.0869379, 0.7651954, 0.8190345, 0.0195103,
            -0.3602672, -0.0810055, -0.3057710, -0.1949895,
            -0.2103140, -0.1139059, 0.0149098, 0.0602111,
            0.2444388, 0.0204830, -0.0111443, 0.1040839) * f
      + vec4(-0.2598161, -0.5900849, -0.0794280, -0.0653517);
    y += dot(max(h, 0.0), vec4(0.0292497, -0.4306334, 0.1623117, -0.2322748));
    h = mat4(
            0.3686846, -0.4071094, 0.3900102, 0.7863411,
            -0.5612822, 0.2234443, -0.2771931, -1.0792053,
            -0.4513909, -0.3979153, 1.8395923, -0.4153341,
            -0.9583266, 0.9030125, 0.1000855, -1.0310837) * a
      + mat4(
            -0.5365077, -0.8215382, -0.3917237, -0.4669152,
            0.3788156, -0.1807385, 0.2714777, 0.1612529,
            -0.4325027, 0.1695254, 0.1718465, -1.0857292,
            -0.6981075, -0.4402563, 0.3891232, 0.1467883) * b
      + mat4(
            0.3600930, 0.5804242, 0.1873680, -0.0048057,
            -0.0351162, -0.0194055, 0.1902358, 0.3388704,
            0.3943933, 0.2703926, -0.0781168, 0.0186256,
            0.0234585, 0.0004022, 0.0590182, 0.0273993) * f
      + vec4(-0.6263327, -0.6490196, 0.0118942, 0.0259781);
    y += dot(max(h, 0.0), vec4(-0.4651842, 0.5276406, 0.2076237, 0.3679930));
    h = mat4(
            -1.1430854, -0.4441566, 1.4990348, -0.0809224,
            -0.1831475, 1.0437412, 0.0590904, 0.6308577,
            0.4585793, -0.1980541, 0.0135694, -0.2750082,
            0.0468440, 0.3796430, 0.1275741, 0.3955788) * a
      + mat4(
            -0.5865494, 0.1575076, 0.6480920, 0.6490082,
            0.4530553, -0.3087738, 0.0139758, 0.8702973,
            -0.7269993, -0.7784019, 0.6203247, 0.0381872,
            -0.6903022, 0.0750473, -0.0865802, -0.1468217) * b
      + mat4(
            0.1037501, 0.0468077, 0.0613887, 0.3668317,
            0.0765278, 0.3731442, 0.0349128, -0.1190489,
            -0.0442396, -0.0063780, -0.0224184, -0.1184965,
            0.0155329, 0.2654232, -0.0280602, 0.0922264) * f
      + vec4(-0.1235593, -0.5579268, -0.0817215, -0.4381707);
    y += dot(max(h, 0.0), vec4(-0.2212258, 0.3418899, -0.3779725, 0.4178236));
    h = mat4(
            -0.1456004, -0.1374507, -1.5789975, 0.7767059,
            0.8487622, -0.6691583, -0.2039347, 0.3582776,
            0.0890768, 0.2804113, 0.0714852, -0.3960726,
            0.7485602, 0.0187624, -0.2876241, 0.2523043) * a
      + mat4(
            0.1927656, -0.1643951, -0.8753439, 1.1816390,
            0.0208032, 0.3796684, 0.1034034, -0.3204342,
            0.8847128, 0.6152590, -0.7993863, 1.2448875,
            1.0376182, 0.3284765, 0.1219810, -0.5828325) * b
      + mat4(
            0.1673620, -0.0434880, 0.0928193, -0.1174252,
            -0.0809975, 0.6227667, 0.0897669, -0.2158675,
            0.0332755, -0.0941412, -0.0490605, -0.1005335,
            0.0904431, 0.4080825, -0.0377249, -0.0813857) * f
      + vec4(-0.1201304, -0.7381235, -0.1031550, -0.1354248);
    y += dot(max(h, 0.0), vec4(-0.2749996, -0.3047850, 0.3284533, 0.2926218));
    return y;
}

// Adreno 830 rejects nested samplerExternalOES arguments. SR_SOURCE names the
// existing OES uniform of the calling shader, with no additional texture unit.
// Work in original, top-down source coordinates, before the OES transform.
// Only equirectangular 360 longitude wraps, always within this eye.
float srTap(mat4 transform, vec2 pixel, vec2 size,
            vec2 lo, vec2 hi, bool wrapX) {
    if (wrapX) pixel.x = lo.x + mod(pixel.x - lo.x, hi.x - lo.x);
    vec2 uv = clamp(pixel, lo + 0.5, hi - 0.5) / size;
    vec2 st = (transform * vec4(uv.x, 1.0-uv.y, 0.0, 1.0)).xy;
#ifdef WARP_VIDEO
    if (uEasuActive != 0)
        return dot(texture(uEasuTex, (uv-uDirectUvCrop.xy)/uDirectUvCrop.zw).rgb, vec3(.299,.587,.114));
#endif
    return dot(texture(SR_SOURCE, st).rgb, vec3(0.299, 0.587, 0.114));
}

// Predict directly at the displayed subpixel. Keep AA and the RGB lens rays
// intact, replacing only the luminance detail inside the central cone.
float srDetail(mat4 transform, vec2 size, vec2 uv,
               vec2 lower, vec2 upper, bool wrapX, bool isCast, bool phone, vec2 footprint,
               vec2 ray, vec3 filtered) {
    // tan(22 degrees) .. tan(30 degrees) from view axis (~60 deg central acuity cone)
    float weight = 1.0 - smoothstep(0.40403, 0.57735, length(ray));
    vec2 gain = 1.0 - smoothstep(vec2(0.80), vec2(1.0), footprint);
    float enlarge = max(gain.x, gain.y);
    float maxFoot = max(footprint.x, footprint.y);
    // Avoid running raw un-mipped 2-texel cinema boosting when strongly minifying (>1.35 texels/px),
    // which otherwise beats against the mipmap/display grid and produces moire on repeating textures.
    bool softCinema = !isCast && enlarge <= 0.0 && maxFoot < 1.35;
    if (weight <= 0.0 || (!isCast && !softCinema && enlarge <= 0.0)) return 0.0;
    vec2 lo = lower * size, hi = upper * size;
    vec2 q = uv * size;
    float c = srTap(transform,q,size,lo,hi,wrapX);
    float n = srTap(transform,q+vec2(0,-1),size,lo,hi,wrapX);
    float w = srTap(transform,q+vec2(-1,0),size,lo,hi,wrapX);
    float e = srTap(transform,q+vec2(1,0),size,lo,hi,wrapX);
    float s = srTap(transform,q+vec2(0,1),size,lo,hi,wrapX);
    // Moire / periodic-stripe suppressor when either axis is minifying (e.g. Half-SBS 960x1080 vertical minification):
    // Repeating fine patterns have high Laplacian relative to monotone gradient and beat against the display grid.
    float minFactor = smoothstep(1.10, 1.85, maxFoot);
    if (minFactor > 0.0) {
        float lap2d = abs(c - 0.25 * (n + s + w + e));
        float grad2d = 0.5 * (abs(e - w) + abs(s - n));
        float oscRatio = lap2d / max(grad2d, 1e-4);
        float moireMask = smoothstep(0.60, 1.10, oscRatio);
        weight *= (1.0 - 0.90 * minFactor * moireMask);
        if (weight <= 0.001) return 0.0;
    }
    // Half-SBS / OU can enlarge one dimension while reducing the other.
    // Collapse the shrinking direction to the centre row or column.
    vec2 scale = 1.0 - (vec2(enlarge) - gain);
    n = mix(c, n, scale.y);
    s = mix(c, s, scale.y);
    w = mix(c, w, scale.x);
    e = mix(c, e, scale.x);
    float low = min(c,min(min(n,s),min(w,e))), high = max(c,max(max(n,s),max(w,e)));
    // Suppress near-flat areas and codec noise below a few luma codes.
    bool reducedEdge = (phone || softCinema) && enlarge == 0.0;
    if (reducedEdge && high == low) return 0.0;
    if (!reducedEdge) weight *= smoothstep(3.0/255.0, 12.0/255.0, high-low);
    float soft = 0.0;
    float broadDetail = 0.0;
    if ((isCast || softCinema) && enlarge < 1.0 && weight > 0.0) {
        // A pre-scaled video inside a large desktop or compressed 1080p stream can still have broad
        // soft edges. Require a continuing monotonic slope beyond the inner texels.
        vec4 ring = vec4(srTap(transform,q+vec2(2,0),size,lo,hi,wrapX),
                         srTap(transform,q-vec2(2,0),size,lo,hi,wrapX),
                         srTap(transform,q+vec2(0,2),size,lo,hi,wrapX),
                         srTap(transform,q-vec2(0,2),size,lo,hi,wrapX));
        if (reducedEdge) {
            // Compare each direction separately: opposite slopes cancel at
            // the crest of a soft line, even when both sides are coherent.
            vec4 nearDelta = vec4(e,w,s,n) - c;
            vec4 farDelta = ring - c;
            float nearSq = max(dot(nearDelta, nearDelta), 1.0/65025.0);
            float farSq = dot(farDelta, farDelta);
            float agreement = dot(nearDelta, farDelta);
            float alignment = agreement * inversesqrt(nearSq * max(farSq, 1.0/65025.0));
            // A hard step can look soft if only the outer tap crosses it.
            float growth = agreement / nearSq;
            float strength = sqrt(farSq);
            soft = smoothstep(1.15, 1.65, growth) * (1.0 - smoothstep(4.0, 6.0, growth))
                 * smoothstep(0.8, 0.98, alignment)
                 * smoothstep(4.5/255.0, 8.5/255.0, strength)
                 * (1.0 - smoothstep(0.17, 0.34, max(high-low, strength)));
            broadDetail = -dot(farDelta, vec4(0.25));
        } else {
            vec2 inner = vec2(e-w, s-n);
            vec2 outer = ring.xz - ring.yw;
            float slope = max(dot(inner,inner), 0.0001);
            float continuity = dot(vec2(c-w,c-n), vec2(e-c,s-c)) / slope;
            soft = smoothstep(1.15, 1.65, dot(inner,outer) / slope)
                 * smoothstep(0.0, 0.15, continuity);
            if (phone) {
                float alignment = dot(inner,outer) / sqrt(slope * max(dot(outer,outer),0.0001));
                soft *= smoothstep(0.8, 1.0, alignment)
                      * (1.0 - smoothstep(0.18, 0.48, high-low));
            }
        }
    }
    weight *= mix(soft, 1.0, enlarge);
    if (weight <= 0.0) return 0.0;
    vec4 a = vec4(srTap(transform,q+vec2(-1,-1),size,lo,hi,wrapX), n,
                  srTap(transform,q+vec2(1,-1),size,lo,hi,wrapX), w);
    vec4 b = vec4(e, srTap(transform,q+vec2(-1,1),size,lo,hi,wrapX), s,
                  srTap(transform,q+vec2(1,1),size,lo,hi,wrapX));
    a.xz = mix(vec2(n), mix(vec2(w,e), a.xz, scale.y), scale.x);
    b.yw = mix(vec2(s), mix(vec2(w,e), b.yw, scale.y), scale.x);
    float y = srPredict(a-c, b-c, fract(q-0.5) * scale);
    float base = dot(filtered, vec3(0.299, 0.587, 0.114));
    float detail = clamp(c + y, low, high) - mix(c, base, min(gain.x, gain.y));
    if (reducedEdge) {
        // Supplement the one-texel neural residual with the wider luma band
        // already measured above. Cap the combined correction at 24 codes.
        float cap = softCinema ? (20.0 / 255.0) : (24.0 / 255.0);
        detail = clamp(2.0 * (detail + broadDetail), -cap, cap);
    } else if (enlarge > 0.0) {
        // Add subtle neural edge reinforcement (bounded by headroom), tapering off when the
        // orthogonal axis is minifying so anisotropic Half-SBS/OU never triggers vertical moire.
        float orthoDamp = 1.0 - smoothstep(1.15, 1.80, maxFoot);
        float headroom = min(low, 1.0 - high);
        float extraCap = min(0.05, headroom * 0.40) * orthoDamp;
        detail += clamp(y * 0.30, -extraCap, extraCap);
    }
    return weight * detail;
}
)GLSL";
} // namespace ph
