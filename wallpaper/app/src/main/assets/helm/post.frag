#version 300 es
precision highp float;
out vec4 o;
uniform sampler2D uScene;
uniform vec2 uRes;
uniform float uTime, uFlashP;
float hash(vec2 p) { return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453); }
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec3 c = texture(uScene, uv).rgb;
    vec3 b = textureLod(uScene, uv, 2.0).rgb * 0.3 + textureLod(uScene, uv, 3.0).rgb * 0.3
           + textureLod(uScene, uv, 4.5).rgb * 0.25 + textureLod(uScene, uv, 6.0).rgb * 0.15;
    c += max(b - 0.7, 0.0) * 1.5 * clamp(1.0 - 1.4 * uFlashP, 0.0, 1.0);
    c = c / (1.0 + max(c - 1.0, 0.0));
    c += (hash(gl_FragCoord.xy + fract(uTime * 12.0) * 97.0) - 0.5) * 0.04;
    vec2 v = uv - 0.5; c *= 1.0 - dot(v, v) * 0.6;
    o = vec4(clamp(c, 0.0, 1.0), 1.0);
}
