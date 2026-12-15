#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif

uniform vec2 uRes;
uniform float uScroll;   // 0..7, wraps seamlessly (forward motion)
uniform float uU;        // 0..1 over 60 s, wraps seamlessly (rain + glyph flicker)
uniform vec2 uVP;        // vanishing point shift from tilting the phone
uniform vec4 uFA[3];     // flares: x, y (tunnel space), age in s, kind (0 none, 1 burst, 2 eruption)
uniform float uFS[3];    // flare random seeds

const float CW = 0.1;    // glyph column width
const float RH = 0.14;   // glyph row height (70 columns == 50 rows in depth, so the scroll wraps cleanly)
const float WT = 1.0;    // tunnel half width
const float HT = 1.7;    // tunnel half height

float hash(vec2 v) { return fract(sin(dot(v, vec2(12.9898, 78.233))) * 43758.5453); }
float sq(float x) { return x * x; }
float hash1(float x) { return fract(sin(x * 127.1) * 43758.5453); }
float vnoise(float x) {
    float i = floor(x);
    float f = fract(x);
    f = f * f * (3.0 - 2.0 * f);
    return mix(hash1(i), hash1(i + 1.0), f);
}

// A made-up 5x7 dot-matrix glyph (id picks which one). f is the position inside the cell.
float glyph(vec2 f, float id) {
    vec2 g = (f - vec2(0.14, 0.08)) / vec2(0.72, 0.84);
    if (g.x < 0.0 || g.x >= 1.0 || g.y < 0.0 || g.y >= 1.0) return 0.0;
    vec2 gs = vec2(g.x * 5.0, g.y * 7.0);
    vec2 s = floor(gs);
    vec2 fr = fract(gs);
    float on = step(0.58, hash(vec2(id * 7.31 + s.x * 1.7, s.y * 3.3 + id * 2.9)));
    float sq = step(0.12, fr.x) * step(fr.x, 0.88) * step(0.12, fr.y) * step(fr.y, 0.88);
    return on * sq;
}

// Light for one glyph cell: a falling trail with a bright head. Everything is periodic so it loops forever.
vec3 cellColor(float face, float col, float row, vec2 f, float R, float detail) {
    vec2 cid = vec2(col + face * 31.0, 7.3);
    float hc = hash(cid);
    float act = step(0.08, hash(vec2(cid.x, 19.1)));
    float n = 4.0 + floor(hash(vec2(cid.x, 3.7)) * 6.0);      // 4..9 whole cycles per 60 s
    float phase = fract(n * uU + hc);
    float dd = mod(phase * R - row, R);                       // rows behind the head
    float L = 9.0 + hash(vec2(cid.x, 11.9)) * 16.0;
    float trail = exp(-dd / L * 2.2) * act;
    float head = (1.0 - smoothstep(0.0, 1.2, dd)) * act;

    float hcell = hash(vec2(col * 1.37 + face * 5.0, row * 2.11));
    float st = mod(floor(uU * 60.0 + hcell), 60.0);           // each glyph changes about once a second, out of step
    float id = hash(vec2(col * 3.1 + face * 7.0, row * 1.3 + st * 17.7)) * 50.0;
    float gm = mix(0.30 + 0.25 * hash(vec2(col, row)), glyph(f, id), detail);

    float light = trail * 0.85 + head * 0.7 + 0.12;
    vec3 c = mix(vec3(0.42, 0.12, 0.015), vec3(1.0, 0.58, 0.2), clamp(light, 0.0, 1.0)) * light;
    c += vec3(1.0, 0.8, 0.55) * head * 0.55;
    return c * (gm + 0.55 * exp(-6.0 * dot(f - 0.5, f - 0.5)) * min(light, 1.0));
}


// Pipes running along the tunnel. lat = position across the surface, zz = depth (period 7.0).
vec4 pipes(float lat, float zz, float c0, float spacing, float seed, float rs) {
    vec4 res = vec4(0.0);
    for (int i = 0; i < 3; i++) {
        float fi = float(i);
        float c = c0 + (fi - 1.0) * spacing + (hash(vec2(seed + fi * 5.1, 2.7)) - 0.5) * 0.16;
        float r = (0.05 + 0.06 * hash(vec2(seed + fi * 3.3, 9.1))) * rs;
        float fl = 1.0 - smoothstep(0.03, 0.06, fract((zz + fi * 0.35) / 1.4));    // bolted flanges every 1.4
        float br = 1.0 - smoothstep(0.025, 0.04, fract((zz + 0.7 + fi * 0.5) / 1.75)); // support clamps every 1.75
        float m = 1.0 + 0.35 * fl + 0.28 * br;
        float dy = (lat - c) / (r * m);
        if (abs(dy) < 1.0) {
            float nz = sqrt(1.0 - dy * dy);
            float spec = pow(max(1.0 - abs(dy + 0.4) * 2.4, 0.0), 3.0);
            float rim = smoothstep(0.55, 0.97, abs(dy));
            vec3 body = vec3(0.16, 0.075, 0.03) * (0.2 + 0.8 * nz * nz) + vec3(1.0, 0.7, 0.4) * spec * 0.5;
            if (i == 1) {                                                           // insulated pipe: wrapped in bands
                float band = step(fract(zz / 0.35), 0.07);
                body *= 1.0 - 0.6 * band;
                body += vec3(0.5, 0.25, 0.08) * 0.12 * nz;
            }
            if (i == 2) {                                                           // painted identification band
                float tag = step(fract(zz / 3.5 + 0.3), 0.05);
                body = mix(body, vec3(1.0, 0.5, 0.1) * (0.18 + 0.4 * nz), tag);
            }
            vec3 fit = vec3(0.05, 0.03, 0.02) + vec3(1.0, 0.5, 0.15) * rim * 0.55;  // flanges and clamps: dark steel with a lit edge
            vec3 pc = mix(body, fit, max(fl, br));
            pc += vec3(1.0, 0.45, 0.1) * rim * 0.18;
            float cov = 1.0 - smoothstep(0.9, 1.0, abs(dy));
            res = mix(res, vec4(pc, 1.0), cov);
        }
    }
    return res;
}

void main() {
    vec2 p = (gl_FragCoord.xy - 0.5 * uRes) / (0.5 * uRes.x);
    vec2 q = p - uVP;
    float tx = abs(q.x) / WT;
    float ty = abs(q.y) / HT;
    float d = max(tx, ty);

    float face; float colI; float rowI; float R; float cellPx; vec2 f;
    float lat; float zz; float kind;
    if (tx > ty) {                     // side walls: vertical streams
        float z = WT / abs(q.x);
        float yw = q.y * z;
        face = q.x > 0.0 ? 0.0 : 1.0;
        float colF = (z + uScroll) / CW;
        float rowF = (HT - yw) / RH;
        colI = mod(floor(colF), 70.0);
        rowI = mod(floor(rowF), 40.0);
        R = 40.0;
        f = vec2(fract(colF), fract(rowF));
        cellPx = min(CW * tx * tx * WT, RH * tx) * 0.5 * uRes.x;
        lat = yw; zz = z + uScroll; kind = 0.0;
    } else {                           // floor and ceiling: streams run toward you
        float z = HT / abs(q.y);
        float xw = q.x * z;
        face = q.y > 0.0 ? 2.0 : 3.0;
        float colF = (xw + WT) / CW;
        float rowF = -(z + uScroll) / RH;
        colI = floor(colF);
        rowI = mod(floor(rowF), 50.0);
        R = 50.0;
        f = vec2(fract(colF), fract(rowF));
        cellPx = min(CW * ty, RH * ty * ty * HT) * 0.5 * uRes.x;
        lat = xw; zz = z + uScroll; kind = q.y > 0.0 ? 1.0 : 2.0;
    }
    float detail = smoothstep(7.0, 17.0, cellPx);
    vec3 surf = cellColor(face, colI, rowI, f, R, detail);

    // industrial detail
    if (kind < 0.5) {                  // walls: panel seams and pipe runs
        float seam = step(fract(zz / 1.75), 0.014);
        surf = mix(surf, vec3(0.02, 0.01, 0.005), seam * 0.8);
        float lip = step(abs(fract(zz / 1.75) - 0.03), 0.008);
        surf += vec3(0.6, 0.25, 0.06) * lip * 0.25;
        vec4 pp = pipes(lat, zz, 0.0, 1.0, face * 13.0 + 4.0, 0.95);
        surf = mix(surf, pp.rgb, pp.a);
    } else if (kind < 1.5) {           // ceiling: light strips, cable tray, pipes
        vec4 pp = pipes(lat, zz, 0.0, 0.62, 29.0, 0.85);
        surf = mix(surf, pp.rgb, pp.a);
        float tray = step(0.80, lat) * step(lat, 0.98);                         // cable tray with rungs
        float rung = step(fract(zz / 0.35), 0.14);
        float trailEdge = step(abs(lat - 0.80), 0.012) + step(abs(lat - 0.98), 0.012);
        vec3 trayCol = vec3(0.03, 0.015, 0.008) + vec3(1.0, 0.5, 0.12) * (rung * 0.35 + trailEdge * 0.5);
        surf = mix(surf, trayCol, tray);
        float lz = fract((zz - 1.75) / 3.5);                                    // long light fittings
        float panel = (1.0 - smoothstep(0.05, 0.075, lz)) * (1.0 - smoothstep(0.17, 0.22, abs(lat + 0.0)));
        surf = mix(surf, vec3(1.0, 0.82, 0.55) * 1.1, panel * 0.9);
    } else {                           // floor: steel grating, rails, toe plates
        float bx = fract(lat / 0.05);
        float bzz = fract(zz / 0.07);
        float bar = max(step(bx, 0.20), step(bzz, 0.14));
        float gdet = smoothstep(10.0, 22.0, cellPx);
        float gm = mix(0.5, bar, gdet);
        vec3 barCol = vec3(0.5, 0.22, 0.06) * (0.18 + 0.35 * step(bx, 0.08));
        surf = mix(surf * 1.7, barCol, gm);
        float rd = abs(abs(lat) - 0.62);
        float rail = 1.0 - smoothstep(0.035, 0.045, rd);
        vec3 rc = vec3(0.9, 0.4, 0.1) * (0.10 + 0.6 * pow(max(1.0 - rd / 0.035, 0.0), 2.0));
        surf = mix(surf, rc, rail);
        float toe = step(0.90, abs(lat));
        vec3 tc = vec3(0.05, 0.025, 0.012) + vec3(1.0, 0.45, 0.1) * step(abs(abs(lat) - 0.90), 0.01) * 0.5;
        surf = mix(surf, tc, toe);
    }
    // cross beams every 3.5 units, in a ring around the tunnel
    float bz = fract(zz / 3.5);
    float beam = 1.0 - smoothstep(0.052, 0.058, bz);
    float edgeHi = smoothstep(0.05, 0.058, bz) * (1.0 - smoothstep(0.058, 0.07, bz));
    float web = step(abs(bz - 0.022), 0.004);
    surf = mix(surf, vec3(0.07, 0.03, 0.01) + vec3(1.0, 0.5, 0.15) * (edgeHi * 0.55 + web * 0.3), max(beam, edgeHi));

    float fade = smoothstep(0.015, 0.16, d) * mix(0.35, 1.0, smoothstep(0.08, 0.6, d));
    vec3 rain = surf;

    // flares: electrical bursts and solar eruptions
    vec3 fcol = vec3(0.0);
    float glow = 0.0;
    for (int i = 0; i < 3; i++) {
        float kind = uFA[i].w;
        if (kind < 0.5) continue;
        vec2 dq = q - uFA[i].xy;
        float r = length(dq);
        float ang = atan(dq.y, dq.x);
        float age = uFA[i].z;
        float sd = uFS[i];
        if (kind < 1.5) {
            float t = age / 0.8;
            if (t < 1.0) {
                float env = pow(1.0 - t, 1.6);
                float fl = 0.55 + 0.45 * step(0.45, hash1(floor(age * 45.0) + sd * 9.0));
                float jag = vnoise(r * 70.0 + sd * 13.0 + floor(age * 28.0) * 3.7) + 0.5 * (vnoise(r * 160.0 + sd * 5.0 + floor(age * 28.0)) - 0.5);
                float a2 = ang + (jag - 0.5) * 0.30 * min(r * 5.0, 1.0);
                float u = (a2 * 2.5 + sd * 6.2832) / 3.14159;
                float angDiff = abs(fract(u + 0.5) - 0.5) * 3.14159 / 2.5;
                float w = 0.006 + 0.004 * env;
                float bolt = exp(-sq(r * angDiff / w)) * exp(-r * 3.2) * smoothstep(0.0, 0.03, r);
                float core = exp(-r * r * 900.0) * 1.8 + exp(-r * r * 60.0) * 0.35;
                fcol += vec3(1.0, 0.72, 0.38) * env * (bolt * 1.6 + core) * fl;
                glow += env * exp(-r * r * 5.0) * 0.9 * fl;
            }
        } else {
            float t = age / 4.0;
            if (t < 1.0) {
                float env = smoothstep(0.0, 0.1, t) * (1.0 - smoothstep(0.25, 1.0, t));
                float core = exp(-r * r * (400.0 - 250.0 * t)) * 1.3;
                float corona = exp(-r * 2.8) * 0.32;
                float R0 = 0.05 + 0.32 * pow(t, 0.55);
                float ring = exp(-sq((r - R0) / 0.014));
                float a0 = sd * 6.2832;
                float sector = pow(max(0.5 + 0.5 * cos(ang - a0 + 0.6 * sin(r * 30.0 + age * 2.0)), 0.0), 6.0);
                float arc = ring * sector * 1.3
                          + exp(-sq((r - R0 * 0.62) / 0.02)) * pow(max(0.5 + 0.5 * cos(ang - a0 - 0.9), 0.0), 10.0);
                fcol += env * (vec3(1.0, 0.62, 0.24) * (core + corona + arc) + vec3(1.0, 0.85, 0.6) * core * 0.4);
                glow += env * exp(-r * r * 2.2) * 1.2;
            }
        }
    }

    vec3 col = vec3(0.012, 0.006, 0.002);
    col += vec3(0.9, 0.33, 0.06) * (0.03 + 0.12 * smoothstep(0.0, 0.7, d));          // warm haze
    col += rain * fade * 1.3 * (1.0 + 2.2 * glow);
    col += vec3(1.0, 0.42, 0.08) * exp(-sq((d - 0.10) / 0.08)) * 0.22;              // halo round the void
    col += fcol;
    col *= smoothstep(0.0, 0.07, d);                                                  // black at the vanishing point
    col *= 1.0 - 0.18 * dot(p / vec2(1.0, 2.2), p / vec2(1.0, 2.2));
    col += (hash(gl_FragCoord.xy) - 0.5) / 255.0;
    gl_FragColor = vec4(col, 1.0);
}
