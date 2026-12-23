#include "photo_editor.h"

#include <array>
#include <numeric>

#include "image_ops.h"

namespace fstack {
namespace {

constexpr float R = 0.299f, G = 0.587f, B = 0.114f;

struct Curves {  // between screen values and linear light
    float toLinear[256];
    float toScreen[4097];
    Curves() {
        for (int i = 0; i < 256; ++i) {
            const double v = i / 255.0;
            toLinear[i] = float(v <= 0.04045 ? v / 12.92 : std::pow((v + 0.055) / 1.055, 2.4));
        }
        for (int i = 0; i <= 4096; ++i) {  // indexed by the square root, which spreads out the shadows
            const double r = i / 4096.0, v = r * r;
            toScreen[i] = float(v <= 0.0031308 ? v * 12.92 : 1.055 * std::pow(v, 1 / 2.4) - 0.055);
        }
    }
    float screen(float linear) const {
        const float p = std::sqrt(clampf(linear, 0.f, 1.f)) * 4096.f;
        const int i = std::min(int(p), 4095);
        return toScreen[i] + (toScreen[i + 1] - toScreen[i]) * (p - i);
    }
    float linear(float screen) const {
        const float p = clampf(screen, 0.f, 1.f) * 255.f;
        const int i = std::min(int(p), 254);
        return toLinear[i] + (toLinear[i + 1] - toLinear[i]) * (p - i);
    }
};
const Curves& curves() { static const Curves c; return c; }

struct Sampler {  // bilinear read of a smaller plane, for full-size pixel positions
    const Plane<float>& p;
    float sx, sy;
    Sampler(const Plane<float>& plane, int w, int h) : p(plane), sx(float(plane.w) / w), sy(float(plane.h) / h) {}
    struct Row { const float *a, *b; float f; };
    Row row(int y) const {
        const float v = clampf((y + 0.5f) * sy - 0.5f, 0.f, p.h - 1.f);
        const int i = std::min(int(v), std::max(0, p.h - 2));
        return {p.row(i), p.row(std::min(i + 1, p.h - 1)), v - i};
    }
    float at(const Row& r, int x) const {
        const float u = clampf((x + 0.5f) * sx - 0.5f, 0.f, p.w - 1.f);
        const int i = std::min(int(u), std::max(0, p.w - 2)), j = std::min(i + 1, p.w - 1);
        const float f = u - i;
        return (r.a[i] * (1 - f) + r.a[j] * f) * (1 - r.f) + (r.b[i] * (1 - f) + r.b[j] * f) * r.f;
    }
};

// Mean over k x k blocks of f(pixel).
template <class F>
Plane<float> pool(const Picture& s, int k, int threads, F&& f) {
    Plane<float> d((s.w + k - 1) / k, (s.h + k - 1) / k);
    parallel(threads, d.h, 16, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) for (int x = 0; x < d.w; ++x) {
            float sum = 0;
            int n = 0;
            for (int j = y * k; j < std::min(s.h, (y + 1) * k); ++j) {
                const uint8_t* p = s.px + size_t(j) * s.stride + size_t(x) * k * 4;
                for (int i = x * k; i < std::min(s.w, (x + 1) * k); ++i, p += 4) { sum += f(p); ++n; }
            }
            d.row(y)[x] = sum / n;
        }
    });
    return d;
}

inline float lumaOf(const uint8_t* p) { return (R * p[0] + G * p[1] + B * p[2]) * (1.f / 255.f); }

// Edge-preserving smoothing of a guide by itself: result = a * guide + b.
void smoothCoefficients(const Plane<float>& g, int r, float eps, int threads, Plane<float>& a, Plane<float>& b) {
    a = Plane<float>(g.w, g.h); b = Plane<float>(g.w, g.h);
    for (size_t i = 0; i < g.size(); ++i) { b.d[i] = g.d[i]; a.d[i] = g.d[i] * g.d[i]; }
    boxBlur(b, r, threads); boxBlur(a, r, threads);
    for (size_t i = 0; i < g.size(); ++i) {
        const float var = std::max(0.f, a.d[i] - b.d[i] * b.d[i]), k = var / (var + eps);
        a.d[i] = k;
        b.d[i] *= 1 - k;
    }
    boxBlur(a, r, threads); boxBlur(b, r, threads);
}

Plane<float> blurred(Plane<float> p, int r, int threads) {
    boxBlur(p, r, threads); boxBlur(p, r, threads);
    return p;
}

float grainOf(const Picture& s) {  // typical noise in the calmest tenth of the picture, 0..1 scale
    std::vector<float> blocks;
    for (int y = 6; y + 8 < s.h; y += std::max(7, s.h / 60)) for (int x = 6; x + 8 < s.w; x += std::max(7, s.w / 60)) {
        float e = 0;
        for (int j = 0; j < 5; ++j) for (int i = 0; i < 5; ++i) {
            const uint8_t* p = s.px + size_t(y + j) * s.stride + size_t(x + i) * 4;
            const float v = lumaOf(p) - 0.25f * (lumaOf(p - 4) + lumaOf(p + 4) + lumaOf(p - s.stride) + lumaOf(p + s.stride));
            e += v * v;
        }
        blocks.push_back(e / 25);
    }
    if (blocks.size() < 20) return 0.004f;
    std::nth_element(blocks.begin(), blocks.begin() + blocks.size() / 10, blocks.end());
    return clampf(std::sqrt(blocks[blocks.size() / 10]), 0.0015f, 0.05f);
}

}  // namespace

void adjust(const Picture& src, const Picture& depth, const Adjustments& a, float scale, const Picture& dst, int threads) {
    if (threads <= 0) threads = defaultThreads();
    const int w = src.w, h = src.h, side = std::min(w, h);
    const Curves& C = curves();

    // ---- helper planes, only where a setting needs them
    Plane<float> baseA, baseB, wide, haze, fine[2], farMask, farBlur[3];
    const bool local = a.highlights != 0 || a.shadows != 0;
    if (local || a.clarity != 0 || a.dehaze != 0) {
        const int k = std::max(1, side / 500);
        const Plane<float> small = pool(src, k, threads, lumaOf);
        if (local) smoothCoefficients(small, std::max(2, std::min(small.w, small.h) / 22), 0.012f, threads, baseA, baseB);
        if (a.clarity != 0) {
            Plane<float> copy(small.w, small.h);
            std::copy(small.d.get(), small.d.get() + small.size(), copy.d.get());
            wide = blurred(std::move(copy), std::max(2, std::min(small.w, small.h) / 28), threads);
        }
        if (a.dehaze != 0) {
            haze = pool(src, k, threads, [](const uint8_t* p) { return std::min({p[0], p[1], p[2]}) * (1.f / 255.f); });
            haze = blurred(std::move(haze), std::max(2, std::min(small.w, small.h) / 18), threads);
        }
    }
    Plane<float> luma;
    const bool detail = a.sharpness != 0 || a.texture != 0 || a.noise > 0;
    if (detail) {
        luma = Plane<float>(w, h);
        parallel(threads, h, 32, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) {
                const uint8_t* p = src.px + size_t(y) * src.stride;
                float* o = luma.row(y);
                for (int x = 0; x < w; ++x, p += 4) o[x] = lumaOf(p);
            }
        });
        auto copy = [&] { Plane<float> c(w, h); std::copy(luma.d.get(), luma.d.get() + luma.size(), c.d.get()); return c; };
        if (a.sharpness != 0 || a.noise > 0) fine[0] = blurred(copy(), 1, threads);
        if (a.texture != 0) fine[1] = blurred(copy(), std::max(2, int(std::lround(4 * scale))), threads);
    }
    const float grain = detail ? grainOf(src) : 0.f;
    Plane<float> chroma[2];
    if (a.noise > 0) {  // colour blotches are wide and faint: smooth them within areas of similar brightness
        const int k = 2, r = std::max(2, int(std::lround((3 + 7 * a.noise) * std::max(0.35f, scale))));
        const Plane<float> guide = pool(src, k, threads, lumaOf);
        Plane<float> mg(guide.w, guide.h), vg(guide.w, guide.h);
        for (size_t i = 0; i < guide.size(); ++i) { mg.d[i] = guide.d[i]; vg.d[i] = guide.d[i] * guide.d[i]; }
        boxBlur(mg, r, threads); boxBlur(vg, r, threads);
        for (int c = 0; c < 2; ++c) {
            const int channel = c == 0 ? 0 : 2;
            Plane<float> v = pool(src, k, threads, [channel](const uint8_t* p) { return p[channel] * (1.f / 255.f) - lumaOf(p); });
            Plane<float> m(v.w, v.h), g(v.w, v.h);
            for (size_t i = 0; i < v.size(); ++i) { m.d[i] = v.d[i]; g.d[i] = v.d[i] * guide.d[i]; }
            boxBlur(m, r, threads); boxBlur(g, r, threads);
            for (size_t i = 0; i < v.size(); ++i) {
                const float s = (g.d[i] - mg.d[i] * m.d[i]) / (vg.d[i] - mg.d[i] * mg.d[i] + 0.0004f + 0.02f * grain);
                g.d[i] = s; m.d[i] -= s * mg.d[i];
            }
            boxBlur(g, r, threads); boxBlur(m, r, threads);
            for (size_t i = 0; i < v.size(); ++i) {
                const float smooth = g.d[i] * guide.d[i] + m.d[i], d = std::fabs(v.d[i] - smooth);
                v.d[i] += std::min(1.f, 1.6f * a.noise) * clampf(2.f - d / (0.045f + 4 * grain), 0.f, 1.f) * (smooth - v.d[i]);
            }
            chroma[c] = std::move(v);
        }
    }
    const bool far = depth.px && depth.w > 1 && depth.h > 1 &&
                     (a.farLight != 0 || a.farBlur > 0 || a.farColour != 0 || a.showFar > 0);
    if (far) {
        const int mw = std::max(2, w / 2), mh = std::max(2, h / 2);
        farMask = Plane<float>(mw, mh);
        const float start = clampf(a.farStart, 0.02f, 0.98f), soft = 0.10f;
        parallel(threads, mh, 32, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) for (int x = 0; x < mw; ++x) {
                const int dx = std::min(x * depth.w / mw, depth.w - 1), dy = std::min(y * depth.h / mh, depth.h - 1);
                const float d = depth.px[size_t(dy) * depth.stride + size_t(dx) * 4] * (1.f / 255.f);
                farMask.row(y)[x] = smoothstep(start - soft, start + soft, d);
            }
        });
        boxBlur(farMask, std::max(1, std::min(mw, mh) / 400), threads);
        if (a.farBlur > 0) {
            // Blur only what lies in the background, so the subject's colours do not bleed into it.
            const int k = std::max(1, side / 700);
            Plane<float> weight((w + k - 1) / k, (h + k - 1) / k);
            const Sampler m(farMask, weight.w, weight.h);
            for (int y = 0; y < weight.h; ++y) { const auto r = m.row(y); for (int x = 0; x < weight.w; ++x) weight.row(y)[x] = m.at(r, x) + 1e-4f; }
            const int radius = std::max(1, int(std::min(weight.w, weight.h) * 0.045f * a.farBlur));
            for (int c = 0; c < 3; ++c) {
                farBlur[c] = pool(src, k, threads, [&C, c](const uint8_t* p) { return C.toLinear[p[c]]; });
                for (size_t i = 0; i < weight.size(); ++i) farBlur[c].d[i] *= weight.d[i];
            }
            for (int pass = 0; pass < 3; ++pass) {
                for (auto& p : farBlur) boxBlur(p, radius, threads);
                boxBlur(weight, radius, threads);
            }
            for (auto& p : farBlur) for (size_t i = 0; i < weight.size(); ++i) p.d[i] /= weight.d[i];
        }
    }

    // ---- fixed curves
    const float ev = std::exp2(a.exposure * 2.f);
    float gain[3] = {std::exp2(0.55f * a.warmth + 0.12f * a.tint), std::exp2(-0.22f * a.tint), std::exp2(-0.65f * a.warmth + 0.12f * a.tint)};
    const float keep = 1.f / (0.2126f * gain[0] + 0.7152f * gain[1] + 0.0722f * gain[2]);  // same brightness
    for (float& g : gain) g *= keep * ev;
    const float brightest = std::max({gain[0], gain[1], gain[2]});
    const bool lightShift = std::fabs(brightest - 1) > 1e-4f || std::fabs(gain[1] - 1) > 1e-4f;
    const float knee = brightest > 1.0001f ? clampf(1.f / brightest, 0.55f, 0.92f) : 1.f;
    auto roll = [&](float v) {  // brightened highlights ease towards white instead of clipping
        return v <= knee ? v : knee + (1 - knee) * (1 - std::exp(-(v - knee) / (1 - knee)));
    };
    std::vector<float> tone(1025);
    {
        const float white = 1 - 0.22f * a.whites, black = -0.14f * a.blacks;
        for (int i = 0; i <= 1024; ++i) {
            float v = i / 1024.f;
            v = clampf((v - black * (1 - v) * (1 - v)) / (1 + (white - 1) * v * v), 0.f, 1.f);
            const float s = v * v * (3 - 2 * v);
            v = a.contrast >= 0 ? v + 0.85f * a.contrast * (s - v) : v + 0.55f * a.contrast * (v - 0.5f);
            tone[i] = clampf(v * (1 - 0.22f * a.fade) + 0.11f * a.fade, 0.f, 1.f);
        }
    }
    const bool toned = a.whites != 0 || a.blacks != 0 || a.contrast != 0 || a.fade != 0;
    auto curve = [&](float v) {
        const float p = clampf(v, 0.f, 1.f) * 1024.f;
        const int i = std::min(int(p), 1023);
        return tone[i] + (tone[i + 1] - tone[i]) * (p - i);
    };
    bool mixing = false;
    for (float m : a.mixer) mixing |= m != 0;
    static const float centres[9] = {0, 30, 60, 120, 180, 225, 275, 320, 360};
    float airlight = 0.75f;
    for (size_t i = 0; i < haze.size(); ++i) airlight = std::max(airlight, std::min(1.f, haze.d[i]));

    const bool tinted = a.shadowTint[0] != 0 || a.shadowTint[1] != 0 || a.shadowTint[2] != 0 ||
                        a.highlightTint[0] != 0 || a.highlightTint[1] != 0 || a.highlightTint[2] != 0;
    const float denoise = a.noise * std::max(0.4f, scale);
    parallel(threads, h, 16, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* s = src.px + size_t(y) * src.stride;
            uint8_t* o = dst.px + size_t(y) * dst.stride;
            Sampler::Row ra{}, rb{}, rw{}, rh{}, rm{}, rf[3]{}, rc[2]{};
            if (local) { ra = Sampler(baseA, w, h).row(y); rb = Sampler(baseB, w, h).row(y); }
            if (!wide.empty()) rw = Sampler(wide, w, h).row(y);
            if (!haze.empty()) rh = Sampler(haze, w, h).row(y);
            if (far) rm = Sampler(farMask, w, h).row(y);
            if (!farBlur[0].empty()) for (int c = 0; c < 3; ++c) rf[c] = Sampler(farBlur[c], w, h).row(y);
            if (a.noise > 0) for (int c = 0; c < 2; ++c) rc[c] = Sampler(chroma[c], w, h).row(y);
            for (int x = 0; x < w; ++x, s += 4, o += 4) {
                const float Y0 = lumaOf(s);
                float v[3] = {s[0] * (1.f / 255.f), s[1] * (1.f / 255.f), s[2] * (1.f / 255.f)};
                const float m = far ? Sampler(farMask, w, h).at(rm, x) : 0.f;

                if (a.noise > 0) {
                    const float cr = Sampler(chroma[0], w, h).at(rc[0], x), cb = Sampler(chroma[1], w, h).at(rc[1], x);
                    const float e = Y0 - fine[0].row(y)[x], t = 1.8f * grain;
                    const float Y = Y0 - 0.9f * denoise * e * (t * t) / (e * e + t * t);
                    v[0] = Y + cr; v[2] = Y + cb; v[1] = Y - (R * cr + B * cb) / G;
                }
                if (a.dehaze != 0) {
                    const float d = Sampler(haze, w, h).at(rh, x);
                    if (a.dehaze > 0) {
                        const float t = std::max(0.25f, 1 - 0.85f * a.dehaze * d / airlight);
                        for (float& c : v) c = (c - airlight) / t + airlight;
                    } else {
                        for (float& c : v) c += -0.5f * a.dehaze * (0.85f - c) * (0.4f + 0.6f * d);
                    }
                }
                if (lightShift || m > 0) {
                    float l[3];
                    for (int c = 0; c < 3; ++c) l[c] = C.linear(v[c]);
                    if (!farBlur[0].empty() && m > 0)
                        for (int c = 0; c < 3; ++c) l[c] += std::min(1.f, m * 1.15f) * (Sampler(farBlur[c], w, h).at(rf[c], x) - l[c]);
                    const float back = m > 0 ? std::exp2(2.4f * a.farLight * m) : 1.f;
                    for (int c = 0; c < 3; ++c) v[c] = C.screen(roll(l[c] * gain[c] * back));
                }
                if (local) {
                    // Decide by the brightness of the surroundings, so texture inside them keeps its contrast.
                    const float base = clampf(Sampler(baseA, w, h).at(ra, x) * Y0 + Sampler(baseB, w, h).at(rb, x), 0.f, 1.f);
                    const float low = 1 - smoothstep(0.05f, 0.60f, base), high = smoothstep(0.42f, 0.95f, base);
                    const float g = std::exp2(1.25f * a.shadows * low * (0.35f + 0.65f * smoothstep(0.f, 0.10f, base)) + 0.85f * a.highlights * high);
                    // Darkened highlights stay anchored at white; grey "whites" look dirty.
                    const float peak = clampf(std::max({v[0], v[1], v[2]}), 0.f, 1.f), p2 = peak * peak, near = p2 * p2 * p2 * p2;
                    const float down = g < 1 ? g + (1 - g) * 0.88f * near : 1.f;
                    for (float& c : v) {
                        if (g < 1) c *= down;
                        else if (c > 0 && c < 1) c = 1 - std::pow(1 - c, 1 + (g - 1) * 0.9f);  // never pushes past white
                    }
                }
                float add = 0;
                if (!wide.empty()) {
                    const float e = Y0 - Sampler(wide, w, h).at(rw, x);
                    add += 0.85f * a.clarity * e / (1 + 3.5f * std::fabs(e)) * (1 - 0.6f * std::fabs(2 * Y0 - 1));
                }
                if (a.texture != 0) {
                    const float e = Y0 - fine[1].row(y)[x], t = 1.2f * grain;
                    add += (a.texture > 0 ? 1.5f : 0.8f) * a.texture * e * (e * e / (e * e + t * t)) / (1 + 5 * std::fabs(e));
                }
                if (a.sharpness != 0) {
                    const float e = Y0 - fine[0].row(y)[x], t = 1.5f * grain;
                    add += (a.sharpness > 0 ? 2.6f : 0.9f) * std::max(0.5f, scale) * a.sharpness * e * (a.sharpness > 0 ? e * e / (e * e + t * t) : 1.f) / (1 + 7 * std::fabs(e));
                }
                if (add != 0) for (float& c : v) c += add;
                if (toned) for (float& c : v) c = curve(c);

                float Y = R * v[0] + G * v[1] + B * v[2];
                float sat = 1 + (a.saturation > 0 ? 1.1f : 1.f) * a.saturation;
                const float top = std::max({v[0], v[1], v[2]}), low = std::min({v[0], v[1], v[2]}), spread = top - low;
                if (a.vibrance != 0) sat *= 1 + 0.9f * a.vibrance * (1 - clampf(spread / (top + 0.02f), 0.f, 1.f));
                if (m > 0) sat *= 1 + a.farColour * m;
                if (mixing && spread > 0.004f) {
                    float hue = top == v[0] ? 60 * (v[1] - v[2]) / spread : top == v[1] ? 120 + 60 * (v[2] - v[0]) / spread : 240 + 60 * (v[0] - v[1]) / spread;
                    if (hue < 0) hue += 360;
                    int k = 0;
                    while (k < 7 && hue >= centres[k + 1]) ++k;
                    const float f = smoothstep(0.f, 1.f, (hue - centres[k]) / (centres[k + 1] - centres[k]));
                    const int n = (k + 1) % 8;
                    const float amount = smoothstep(0.02f, 0.16f, spread / (top + 0.02f));  // greys belong to no colour
                    const float turn = amount * 34.f * (a.mixer[k] * (1 - f) + a.mixer[n] * f);
                    const float more = amount * (a.mixer[8 + k] * (1 - f) + a.mixer[8 + n] * f);
                    const float lift = amount * (a.mixer[16 + k] * (1 - f) + a.mixer[16 + n] * f);
                    if (turn != 0) {
                        hue = std::fmod(hue + turn + 360.f, 360.f) / 60.f;
                        const int i = int(hue);
                        const float q = hue - i, up = low + spread * q, down = top - spread * q;
                        const float t[6][3] = {{top, up, low}, {down, top, low}, {low, top, up}, {low, down, top}, {up, low, top}, {top, low, down}};
                        const float Y1 = R * t[i % 6][0] + G * t[i % 6][1] + B * t[i % 6][2];
                        for (int c = 0; c < 3; ++c) v[c] = t[i % 6][c] + 0.7f * (Y - Y1);
                        Y = R * v[0] + G * v[1] + B * v[2];
                    }
                    sat *= 1 + more;
                    if (lift != 0) { const float g = std::exp2(0.9f * lift); for (float& c : v) c *= g; Y *= g; }
                }
                sat *= 1 - a.mono;
                if (sat != 1) for (float& c : v) c = Y + (c - Y) * sat;
                if (tinted) {
                    const float dark = (1 - Y) * (1 - Y), light = Y * Y;
                    for (int c = 0; c < 3; ++c) v[c] += a.shadowTint[c] * dark * std::min(1.f, 0.3f + 4 * Y) + a.highlightTint[c] * light;
                }
                if (a.vignette != 0) {
                    const float u = (x + 0.5f) / w, t = (y + 0.5f) / h;
                    const float fx = 2 * (a.frame[0] * u + a.frame[1] * t + a.frame[2]) - 1, fy = 2 * (a.frame[3] * u + a.frame[4] * t + a.frame[5]) - 1;
                    const float d = smoothstep(0.35f, 1.55f, std::sqrt(fx * fx + fy * fy));
                    const float g = std::exp2(1.9f * a.vignette * d);
                    for (float& c : v) c = a.vignette > 0 ? 1 - (1 - std::min(1.f, c)) / g : c * g;
                }
                if (a.showFar > 0 && m > 0) {
                    v[0] += a.showFar * m * 0.55f * (0.62f - v[0]); v[1] += a.showFar * m * 0.55f * (0.22f - v[1]); v[2] += a.showFar * m * 0.55f * (0.86f - v[2]);
                }
                for (int c = 0; c < 3; ++c) o[c] = uint8_t(clampf(v[c] * 255.f + 0.5f, 0.f, 255.f));
                o[3] = 255;
            }
        }
    });
}

void suggest(const Picture& src, float out[9], int threads) {
    if (threads <= 0) threads = defaultThreads();
    (void)threads;
    std::array<double, 256> hist{};
    double count = 0, mean[3] = {}, neutral = 0, colourful = 0;
    const int step = std::max(1, std::min(src.w, src.h) / 500);
    for (int y = 0; y < src.h; y += step) for (int x = 0; x < src.w; x += step) {
        const uint8_t* p = src.px + size_t(y) * src.stride + size_t(x) * 4;
        hist[clampi(int(lumaOf(p) * 255.f), 0, 255)] += 1;
        ++count;
        const int top = std::max({p[0], p[1], p[2]}), low = std::min({p[0], p[1], p[2]});
        colourful += double(top - low) / (top + 8);
        if (top > 80 && top < 240 && top - low < 0.15 * top) {  // near-grey pixels tell the colour of the light
            for (int c = 0; c < 3; ++c) mean[c] += p[c];
            ++neutral;
        }
    }
    auto at = [&](double q) {
        double sum = 0;
        for (int i = 0; i < 256; ++i) if ((sum += hist[i]) >= q * count) return i / 255.f;
        return 1.f;
    };
    const Curves& C = curves();
    const float dark = at(0.005), middle = at(0.5), bright = at(0.995), low = at(0.12), high = at(0.90);
    // Bring the middle most of the way to a normal brightness without pushing highlights past white.
    const float want = std::log2(std::max(0.002f, C.linear(0.44f)) / std::max(0.002f, C.linear(middle)));
    const float room = std::log2(1.0f / std::max(0.02f, C.linear(bright)));
    float ev = want > 0 ? std::min(want * 0.6f, room + 0.55f) : std::max(want * 0.5f, -1.f);
    const float flat = clampf(1 - (at(0.97) - at(0.03)) / 0.45f, 0.f, 1.f);  // little contrast leaves room to brighten
    ev = clampf(ev + 0.4f * std::max(0.f, room) * flat, -0.9f, 1.7f);
    if (std::fabs(ev) < 0.08f) ev = 0;
    const float shift = std::exp2(ev);
    auto after = [&](float v) { return C.screen(std::min(1.f, C.linear(v) * shift)); };
    out[0] = ev / 2;
    out[6] = out[7] = 0;
    out[5] = -clampf((after(dark) - 0.015f) / 0.14f, 0.f, 0.75f);
    out[4] = clampf((0.965f - after(bright)) / 0.22f, 0.f, 0.8f);
    out[3] = clampf((0.17f - after(low)) * 2.6f, 0.f, 0.45f);
    out[2] = -clampf((after(high) - 0.82f) * 2.f, 0.f, 0.3f);
    const float span = after(at(0.95)) - after(at(0.05));
    out[1] = clampf((0.72f - span) * 0.75f, 0.f, 0.5f);
    out[8] = clampf(0.34f - float(colourful / std::max(1.0, count)), 0.f, 0.28f);
    if (neutral > 0.12 * count) {  // correct half of a mild cast; strong colour is probably meant
        const float r = float(mean[0] / neutral), g = float(mean[1] / neutral), b = float(mean[2] / neutral);
        out[6] = clampf(-0.5f * std::log2(C.linear(r / 255) / C.linear(b / 255)) / 1.2f, -0.16f, 0.16f);
        out[7] = clampf(0.5f * std::log2(C.linear(g / 255) / std::sqrt(C.linear(r / 255) * C.linear(b / 255))) / 0.34f, -0.10f, 0.10f);
    }
}

// ---------------------------------------------------------------- healing

namespace {

struct Disc { int cx, cy, r; };
Disc discOf(const Picture& p, float x, float y, float radius) {
    return {clampi(int(x * p.w), 0, p.w - 1), clampi(int(y * p.h), 0, p.h - 1), std::max(2, int(std::lround(radius * std::min(p.w, p.h))))};
}
inline const uint8_t* pixel(const Picture& p, int x, int y) {
    return p.px + size_t(clampi(y, 0, p.h - 1)) * p.stride + size_t(clampi(x, 0, p.w - 1)) * 4;
}

}  // namespace

void findPatch(const Picture& p, float x, float y, float radius, float& fromX, float& fromY) {
    const Disc d = discOf(p, x, y, radius);
    const int step = std::max(1, d.r / 10), outer = d.r + std::max(3, d.r / 2);
    double best = 1e30;
    int bx = 0, by = 0;
    for (int ring = 0; ring < 5; ++ring) {
        const float dist = d.r * (2.3f + 0.75f * ring) + 2;
        const int spokes = 20 + 6 * ring;
        for (int k = 0; k < spokes; ++k) {
            const float t = 6.2831853f * (k + 0.5f * (ring & 1)) / spokes;
            const int ox = int(std::lround(dist * std::cos(t))), oy = int(std::lround(dist * std::sin(t)));
            if (d.cx + ox - outer < 0 || d.cy + oy - outer < 0 || d.cx + ox + outer >= p.w || d.cy + oy + outer >= p.h) continue;
            // The rim must match the spot's surroundings, and the patch itself should be calm.
            double rim = 0, bias[3] = {}, inside = 0, mean = 0;
            int n = 0, m = 0;
            for (int j = -outer; j <= outer; j += step) for (int i = -outer; i <= outer; i += step) {
                const int q = i * i + j * j;
                const uint8_t* from = pixel(p, d.cx + ox + i, d.cy + oy + j);
                if (q > outer * outer) continue;
                if (q > d.r * d.r) {
                    const uint8_t* to = pixel(p, d.cx + i, d.cy + j);
                    for (int c = 0; c < 3; ++c) { const double e = double(to[c]) - from[c]; rim += e * e; bias[c] += e; }
                    ++n;
                } else {
                    const double v = lumaOf(from) * 255;
                    inside += v * v; mean += v; ++m;
                }
            }
            if (!n || !m) continue;
            double shift = 0;
            for (double b : bias) shift += b * b / n;
            const double score = (rim - 0.75 * shift) / n + 0.35 * (inside / m - (mean / m) * (mean / m)) + 6.0 * ring;
            if (score < best) { best = score; bx = ox; by = oy; }
        }
    }
    if (best > 1e29) {  // close to a border: take whatever side has room
        bx = d.cx > p.w / 2 ? -int(2.3f * d.r) - 2 : int(2.3f * d.r) + 2;
    }
    fromX = float(d.cx + bx + 0.5f) / p.w;
    fromY = float(d.cy + by + 0.5f) / p.h;
}

void heal(const Picture& p, float x, float y, float radius, float fromX, float fromY) {
    const Disc d = discOf(p, x, y, radius);
    const int ox = int(fromX * p.w) - d.cx, oy = int(fromY * p.h) - d.cy;
    // Colour difference along the rim, spread smoothly across the disc, removes the seam.
    constexpr int kRim = 48;
    float rx[kRim], ry[kRim], diff[kRim][3];
    const int band = std::max(1, d.r / 8);
    for (int k = 0; k < kRim; ++k) {
        const float t = 6.2831853f * k / kRim;
        rx[k] = std::cos(t); ry[k] = std::sin(t);
        float sum[3] = {};
        int n = 0;
        for (int e = 0; e <= band; ++e) for (int s = -1; s <= 1; ++s) {
            const float q = d.r + 1 + e, u = t + s * 0.04f;
            const int px = d.cx + int(std::lround(q * std::cos(u))), py = d.cy + int(std::lround(q * std::sin(u)));
            const uint8_t *to = pixel(p, px, py), *from = pixel(p, px + ox, py + oy);
            for (int c = 0; c < 3; ++c) sum[c] += float(to[c]) - from[c];
            ++n;
        }
        for (int c = 0; c < 3; ++c) diff[k][c] = sum[c] / n;
    }
    const int size = 2 * d.r + 1;
    std::vector<uint8_t> copy(size_t(size) * size * 3);
    for (int j = 0; j < size; ++j) for (int i = 0; i < size; ++i) {
        const uint8_t* f = pixel(p, d.cx - d.r + i + ox, d.cy - d.r + j + oy);
        std::copy(f, f + 3, &copy[(size_t(j) * size + i) * 3]);
    }
    parallel(defaultThreads(), size, 8, [&](int j0, int j1) {
        for (int j = j0; j < j1; ++j) {
            const int py = d.cy - d.r + j;
            if (py < 0 || py >= p.h) continue;
            for (int i = 0; i < size; ++i) {
                const int px = d.cx - d.r + i;
                if (px < 0 || px >= p.w) continue;
                const float u = float(i - d.r) / d.r, v = float(j - d.r) / d.r, q = std::sqrt(u * u + v * v);
                if (q >= 1) continue;
                float sum[3] = {}, total = 0;
                for (int k = 0; k < kRim; ++k) {
                    const float e = (u - rx[k]) * (u - rx[k]) + (v - ry[k]) * (v - ry[k]) + 1e-3f, wt = 1 / (e * e);
                    for (int c = 0; c < 3; ++c) sum[c] += wt * diff[k][c];
                    total += wt;
                }
                const float blend = 1 - smoothstep(0.82f, 1.f, q);
                uint8_t* o = p.px + size_t(py) * p.stride + size_t(px) * 4;
                const uint8_t* f = &copy[(size_t(j) * size + i) * 3];
                for (int c = 0; c < 3; ++c)
                    o[c] = uint8_t(clampf(o[c] + blend * (f[c] + sum[c] / total - o[c]) + 0.5f, 0.f, 255.f));
            }
        }
    });
}

// ---------------------------------------------------------------- geometry

void transform(const Picture& src, const Picture& dst, const double m[6], int threads) {
    if (threads <= 0) threads = defaultThreads();
    const Kernel& K = kernel();
    parallel(threads, dst.h, 16, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            uint8_t* o = dst.px + size_t(y) * dst.stride;
            for (int x = 0; x < dst.w; ++x, o += 4) {
                const double cx = x + 0.5, cy = y + 0.5;
                const float sx = clampf(float(m[0] * cx + m[1] * cy + m[2] - 0.5), 0.f, src.w - 1.f);
                const float sy = clampf(float(m[3] * cx + m[4] * cy + m[5] - 0.5), 0.f, src.h - 1.f);
                const int ix = int(sx), iy = int(sy);
                const float *wx = K.w[int((sx - ix) * 512.f + 0.5f)], *wy = K.w[int((sy - iy) * 512.f + 0.5f)];
                Vec4 sum = {0, 0, 0, 0};
                for (int r = 0; r < 6; ++r) {
                    const uint8_t* line = src.px + size_t(clampi(iy - 2 + r, 0, src.h - 1)) * src.stride;
                    Vec4 acc = {0, 0, 0, 0};
                    if (ix >= 2 && ix < src.w - 3) for (int c = 0; c < 6; ++c) acc += loadPixel(line + 4 * (ix - 2 + c)) * wx[c];
                    else for (int c = 0; c < 6; ++c) acc += loadPixel(line + 4 * clampi(ix - 2 + c, 0, src.w - 1)) * wx[c];
                    sum += acc * wy[r];
                }
                for (int c = 0; c < 3; ++c) o[c] = uint8_t(clampf(sum[c] + 0.5f, 0.f, 255.f));
                o[3] = 255;
            }
        }
    });
}

}  // namespace fstack
