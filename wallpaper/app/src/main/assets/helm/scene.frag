#version 300 es
precision highp float;
out vec4 o;
uniform sampler2D uSky, uSkyFlash, uBody, uBodySil, uHead, uHeadSil;
uniform vec2 uRes, uImg, uFocus;
uniform float uZoom, uParallax, uTime;
uniform vec3 uHead3;
uniform vec4 uHeadBox;          // crop box of the head drawings in plate px: x0, y0, x1, y1
uniform float uBodyDy, uHeadDy; // breathing offsets (px)
uniform float uFlash;           // sky lightning 0..1
uniform float uSil;             // how far the figure has fallen into silhouette 0..1
uniform float uSilHead;         // 1 when the head is on the drawing the silhouette was painted for
uniform vec3 uEye;              // eye x, y, size
uniform float uEyeDim;          // 0 = painted eye as is, 1 = eye dimmed (head down)
uniform vec3 uGlow;             // eye glow: intensity, redness, unused
uniform float uWind;
uniform vec2 uShake;
uniform float uSteam;

float hash(vec2 p) { return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453); }
float hash3(vec3 p) { p = fract(p * 0.3183099 + 0.1); p *= 17.0; return fract(p.x * p.y * p.z * (p.x + p.y + p.z)); }
float noise(vec3 x) {
    vec3 i = floor(x), f = fract(x); f = f * f * (3.0 - 2.0 * f);
    return mix(mix(mix(hash3(i), hash3(i + vec3(1,0,0)), f.x), mix(hash3(i + vec3(0,1,0)), hash3(i + vec3(1,1,0)), f.x), f.y),
               mix(mix(hash3(i + vec3(0,0,1)), hash3(i + vec3(1,0,1)), f.x), mix(hash3(i + vec3(0,1,1)), hash3(i + vec3(1,1,1)), f.x), f.y), f.z);
}
float fbm(vec3 p) { float a = 0.5, s = 0.0; for (int i = 0; i < 4; i++) { s += a * noise(p); p *= 2.03; a *= 0.5; } return s; }
vec2 basePx() {
    vec2 frag = vec2(gl_FragCoord.x, uRes.y - gl_FragCoord.y);
    float s = max(uRes.x / uImg.x, uRes.y / uImg.y) * uZoom;
    vec2 view = uRes / s;
    vec2 origin = clamp(uFocus - view * 0.5, vec2(0.0), uImg - view);
    return origin + (frag + uShake) / s;
}
vec2 headOffset() { return vec2(uHead3.x, -uHead3.y) * uParallax * uImg.x; }
vec2 layerAt(vec2 p, float d) { vec2 rel = p - uFocus; return p - headOffset() * (d - 0.4) - rel * uHead3.z * 0.08 * (0.4 - d); }

// rain: slanted streaks in screen-ish space, one call per depth layer
float rain(vec2 p, float scale, float speed, float len, float density, float seed) {
    vec2 q = p / scale;
    q.x += q.y * uWind;                         // slant with the wind
    q.y -= uTime * speed;
    vec2 cell = floor(vec2(q.x * 1.0, q.y / len));
    float h = hash(cell + seed);
    if (h > density) return 0.0;
    vec2 f = vec2(fract(q.x), fract(q.y / len));
    float x0 = 0.2 + 0.6 * hash(cell + seed + 3.1);
    float w = 0.06;
    float streak = smoothstep(w, 0.0, abs(f.x - x0)) * smoothstep(0.0, 0.25, f.y) * smoothstep(1.0, 0.6, f.y);
    return streak;
}

void main() {
    vec2 p0 = basePx();
    const float D_SKY = 1.0, D_BODY = 0.5, D_HEAD = 0.42;

    vec2 ps = layerAt(p0, D_SKY);
    vec3 sky = mix(texture(uSky, ps / uImg).rgb, texture(uSkyFlash, ps / uImg).rgb * 1.1, uFlash);

    // body: shoulders and collar breathe; the neck cables stretch toward the head's smaller motion
    vec2 pb = layerAt(p0, D_BODY);
    float neck = smoothstep(880.0, 640.0, pb.y) * smoothstep(240.0, 360.0, pb.x) * smoothstep(700.0, 580.0, pb.x);
    float bdy = mix(uBodyDy, uHeadDy, neck);
    vec2 pbs = pb - vec2(0.0, bdy);
    // heat haze rising off the neck cables and collar
    float hz = smoothstep(980.0, 760.0, pbs.y) * smoothstep(560.0, 700.0, pbs.y + 100.0) * smoothstep(180.0, 340.0, pbs.x) * smoothstep(760.0, 600.0, pbs.x);
    vec2 hp = pbs * 0.035 + vec2(0.0, uTime * 1.6);
    vec2 haze = hz * 2.2 * vec2(noise(vec3(hp, uTime * 4.0)) - 0.5, noise(vec3(hp + 7.0, uTime * 4.0)) - 0.5);
    vec4 body = texture(uBody, (pbs + haze) / uImg);
    vec4 bodyS = texture(uBodySil, (pbs + haze) / uImg);

    // head: the current drawing of the look-up
    vec2 ph = layerAt(p0, D_HEAD) - vec2(0.0, uHeadDy);
    vec2 huv = (ph - uHeadBox.xy) / (uHeadBox.zw - uHeadBox.xy);
    vec4 head = vec4(0.0);
    if (all(greaterThanEqual(huv, vec2(0.0))) && all(lessThanEqual(huv, vec2(1.0)))) {
        head = texture(uHead, huv);
        // the painted eye goes dim while the head is down, until it finds us
        float er = length(ph - uEye.xy);
        head.rgb *= mix(1.0, 0.35 + 0.65 * smoothstep(uEye.z * 0.5, uEye.z * 1.4, er), uEyeDim);
    }
    vec3 col = mix(sky, body.rgb, body.a);
    col = mix(col, head.rgb, head.a);
    // silhouette: the whole figure (head, neck, shoulders as one shape) drops to the same black;
    // only the red the eye throws onto the head survives, and only once the eye is lit
    {
        float figA = 1.0 - (1.0 - body.a) * (1.0 - head.a);
        vec3 red = vec3(0.0);
        if (uSilHead > 0.5 && head.a > 0.0) {
            vec4 hs = texture(uHeadSil, huv);
            red = hs.rgb * smoothstep(0.06, 0.28, hs.r - hs.g) * 1.2 * uGlow.y * head.a;
        }
        vec3 silCol = mix(sky, vec3(0.012, 0.012, 0.022), figA) + red;
        col = mix(col, silCol, uSil);
    }

    // lightning wraps the outline: a cold rim where the figure meets the bright sky
    float edge = 0.0;
    {
        float a0 = max(body.a, head.a);
        float aL = max(texture(uBody, (pbs + vec2(-6.0, 0.0)) / uImg).a, 0.0);
        float aR = max(texture(uBody, (pbs + vec2(6.0, 0.0)) / uImg).a, 0.0);
        float aU = max(texture(uBody, (pbs + vec2(0.0, -6.0)) / uImg).a, 0.0);
        edge = clamp(a0 * 3.0 - (aL + aR + aU), 0.0, 1.0);
    }
    // (rim from the body plate alone lit the whole head; removed so the figure stays one black shape)

    // eye: transmitted-light glow, white at rest, red when it flares with the lightning
    float er = length(ph - uEye.xy);
    vec3 eyeC = mix(vec3(0.9, 0.95, 1.0), vec3(1.0, 0.12, 0.06), uGlow.y);
    col += eyeC * uGlow.x * (exp(-er / (uEye.z * 0.55)) * 2.2 + exp(-er / (uEye.z * 2.0)) * 0.9 + exp(-er / (uEye.z * 6.0)) * 0.25 * (1.0 - uSil));
    // red light spilling down the visor in silhouette
    vec2 dv = ph - uEye.xy;
    col += vec3(1.0, 0.1, 0.04) * uGlow.y * uGlow.x * uSil * head.a * 0.35 * exp(-length(dv * vec2(0.7, 1.0)) / 70.0) * smoothstep(0.05, 0.4, dot(head.rgb, vec3(0.4)) + 0.1);

    // steam escaping around the eye when it flares red: translucent, billowing up and out, lit from inside
    {
        vec2 ep = layerAt(p0, 0.38) - vec2(0.0, uHeadDy) - uEye.xy;
        float rise = uTime * 38.0;
        vec2 q = vec2(ep.x * 0.9 + sin(ep.y * 0.03 + uTime) * 10.0, ep.y + rise);
        float n = fbm(vec3(q * 0.022, uTime * 0.35));
        float reach = exp(-length(ep * vec2(0.5, 0.75) + vec2(0.0, 40.0)) / 95.0);       // hugs the eye, drifts upward
        float st = smoothstep(0.4, 0.7, n) * reach * uSteam;
        vec3 stc = mix(vec3(0.45, 0.48, 0.55) * (1.0 - 0.85 * uSil), vec3(1.0, 0.25, 0.12), exp(-length(ep) / 45.0) * uGlow.y);
        col = mix(col, stc, st * 0.6);
        col += vec3(0.8, 0.08, 0.03) * st * uGlow.x * 0.15;
    }
    // wind-blown smoke drifting across the collar
    {
        vec2 sp = layerAt(p0, 0.3);
        float band = smoothstep(1240.0, 980.0, sp.y) * smoothstep(700.0, 900.0, sp.y);
        float n = fbm(vec3(sp.x * 0.004 - uTime * 0.25, sp.y * 0.006, uTime * 0.07));
        float sm = smoothstep(0.52, 0.75, n) * band * (1.0 - 0.9 * uSil * max(body.a, head.a));
        vec3 smc = mix(vec3(0.22, 0.25, 0.34), vec3(0.75, 0.82, 0.95), uFlash);
        smc += vec3(0.6, 0.05, 0.02) * uGlow.y * uGlow.x * 0.25;
        col = mix(col, smc, sm * 0.55);
    }

    // rain: far layer behind nothing in particular, near layer heavy and fast; lightning lights it
    {
        vec2 pf = layerAt(p0, 0.85), pn = layerAt(p0, 0.15);
        float rf = rain(pf, 7.0, 90.0, 6.0, 0.35, 1.0);
        float rn = rain(pn, 16.0, 75.0, 5.0, 0.18, 7.0) * (0.55 + 0.45 * noise(vec3(uTime * 0.6, 0.0, 3.0)));
        vec3 rc = mix(vec3(0.55, 0.62, 0.75), vec3(1.0), uFlash);
        col += rc * (rf * 0.10 + rn * 0.22) * (1.0 + uFlash * 1.2) * (1.0 - 0.92 * uSil * max(body.a, head.a));
    }
    o = vec4(col, 1.0);
}
