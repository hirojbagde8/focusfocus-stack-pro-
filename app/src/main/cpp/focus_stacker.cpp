#include "focus_stacker.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <functional>
#include <thread>

namespace fstack {
namespace {

constexpr int kScale = 64;                 // fixed-point units per 8-bit step
constexpr float kMaxValue = 255.f * kScale;

inline int clampi(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }
inline float clampf(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }
inline float smoothstep(float a, float b, float x) {
    const float t = clampf((x - a) / (b - a), 0.f, 1.f);
    return t * t * (3.f - 2.f * t);
}

// Runs fn(begin, end) over [0, n) in chunks spread across threads.
template <class F>
void parallel(int threads, int n, int chunk, F&& fn) {
    if (n <= 0) return;
    const int jobs = (n + chunk - 1) / chunk;
    const int workers = std::min(threads, jobs);
    if (workers <= 1) { fn(0, n); return; }
    std::atomic<int> next{0};
    auto run = [&] {
        for (;;) {
            const int j = next.fetch_add(1);
            if (j >= jobs) return;
            fn(j * chunk, std::min(n, (j + 1) * chunk));
        }
    };
    std::vector<std::thread> pool;
    pool.reserve(workers - 1);
    for (int i = 1; i < workers; ++i) pool.emplace_back(run);
    run();
    for (auto& t : pool) t.join();
}

// ---------------------------------------------------------------- filters

// 5-tap binomial blur and 2:1 decimation, even samples kept.
template <class In, class Out, class Acc>
void downsample(const Plane<In>& s, Plane<Out>& d, int threads, Acc round, int shift) {
    d = Plane<Out>((s.w + 1) / 2, (s.h + 1) / 2);
    parallel(threads, d.h, 32, [&](int y0, int y1) {
        std::vector<Acc> tmp(s.w + 8);
        Acc* t = tmp.data() + 4;
        for (int y = y0; y < y1; ++y) {
            const int c = 2 * y;
            const In* a = s.row(clampi(c - 2, 0, s.h - 1));
            const In* b = s.row(clampi(c - 1, 0, s.h - 1));
            const In* m = s.row(clampi(c, 0, s.h - 1));
            const In* e = s.row(clampi(c + 1, 0, s.h - 1));
            const In* f = s.row(clampi(c + 2, 0, s.h - 1));
            for (int x = 0; x < s.w; ++x)
                t[x] = Acc(a[x]) + Acc(f[x]) + 4 * (Acc(b[x]) + Acc(e[x])) + 6 * Acc(m[x]);
            t[-1] = t[-2] = t[0];
            t[s.w] = t[s.w + 1] = t[s.w + 2] = t[s.w - 1];
            Out* o = d.row(y);
            for (int x = 0; x < d.w; ++x) {
                const Acc* p = t + 2 * x;
                const Acc v = p[-2] + p[2] + 4 * (p[-1] + p[1]) + 6 * p[0] + round;
                if constexpr (std::is_integral<Acc>::value) o[x] = Out(v >> shift);
                else o[x] = Out(v * Acc(1.0 / 256.0));
            }
        }
    });
}

inline void down16(const Plane<int16_t>& s, Plane<int16_t>& d, int threads) {
    downsample<int16_t, int16_t, int32_t>(s, d, threads, 128, 8);
}
inline void downf(const Plane<float>& s, Plane<float>& d, int threads) {
    downsample<float, float, float>(s, d, threads, 0.f, 0);
}

// One row of the 2x expansion of c, matching downsample()'s sample positions.
void expandRow(const Plane<int16_t>& c, int y, int w, int32_t* out, int32_t* tmp) {
    const int k = y >> 1;
    const int16_t* m = c.row(clampi(k, 0, c.h - 1));
    const int16_t* n = c.row(clampi(k + 1, 0, c.h - 1));
    int32_t* t = tmp + 2;
    if (y & 1) {
        for (int x = 0; x < c.w; ++x) t[x] = 4 * (int32_t(m[x]) + n[x]);
    } else {
        const int16_t* p = c.row(clampi(k - 1, 0, c.h - 1));
        for (int x = 0; x < c.w; ++x) t[x] = int32_t(p[x]) + n[x] + 6 * int32_t(m[x]);
    }
    t[-1] = t[0];
    t[c.w] = t[c.w + 1] = t[c.w - 1];
    const int half = w / 2;
    for (int x = 0; x < half; ++x) {
        out[2 * x] = (t[x - 1] + t[x + 1] + 6 * t[x] + 32) >> 6;
        out[2 * x + 1] = (4 * (t[x] + t[x + 1]) + 32) >> 6;
    }
    if (w & 1) out[w - 1] = (t[half - 1] + t[half + 1] + 6 * t[half] + 32) >> 6;
}

// 5-tap binomial blur without decimation.
void smooth(Plane<float>& p, int threads) {
    const Plane<float> s = std::move(p);
    p = Plane<float>(s.w, s.h);
    parallel(threads, s.h, 32, [&](int y0, int y1) {
        std::vector<float> tmp(s.w + 4);
        float* t = tmp.data() + 2;
        for (int y = y0; y < y1; ++y) {
            const float *a = s.row(clampi(y - 2, 0, s.h - 1)), *b = s.row(clampi(y - 1, 0, s.h - 1)), *m = s.row(y),
                        *c = s.row(clampi(y + 1, 0, s.h - 1)), *d = s.row(clampi(y + 2, 0, s.h - 1));
            for (int x = 0; x < s.w; ++x) t[x] = a[x] + d[x] + 4 * (b[x] + c[x]) + 6 * m[x];
            t[-1] = t[-2] = t[0];
            t[s.w] = t[s.w + 1] = t[s.w - 1];
            float* o = p.row(y);
            for (int x = 0; x < s.w; ++x)
                o[x] = (t[x - 2] + t[x + 2] + 4 * (t[x - 1] + t[x + 1]) + 6 * t[x]) * (1.f / 256.f);
        }
    });
}

// Box blur with replicated borders, done in place; two calls approximate a Gaussian.
void boxBlur(Plane<float>& p, int r, int threads) {
    if (r <= 0) return;
    const int w = p.w, h = p.h;
    const float norm = 1.f / float(2 * r + 1);
    parallel(threads, h, 32, [&](int y0, int y1) {
        std::vector<float> line(w + 2 * r + 1);
        for (int y = y0; y < y1; ++y) {
            float* s = p.row(y);
            for (int x = -r; x <= w + r; ++x) line[x + r] = s[clampi(x, 0, w - 1)];
            double acc = 0;
            for (int x = 0; x < 2 * r + 1; ++x) acc += line[x];
            for (int x = 0; x < w; ++x) {
                s[x] = float(acc) * norm;
                acc += double(line[x + 2 * r + 1]) - line[x];
            }
        }
    });
    parallel(threads, w, 64, [&](int x0, int x1) {
        const int n = x1 - x0;
        std::vector<float> col(size_t(n) * (h + 2 * r + 1));
        for (int y = -r; y <= h + r; ++y)
            std::memcpy(&col[size_t(y + r) * n], p.row(clampi(y, 0, h - 1)) + x0, n * sizeof(float));
        std::vector<double> acc(n, 0.0);
        for (int y = 0; y < 2 * r + 1; ++y)
            for (int x = 0; x < n; ++x) acc[x] += col[size_t(y) * n + x];
        for (int y = 0; y < h; ++y) {
            float* o = p.row(y) + x0;
            const float* in = &col[size_t(y + 2 * r + 1) * n];
            const float* out = &col[size_t(y) * n];
            for (int x = 0; x < n; ++x) {
                o[x] = float(acc[x]) * norm;
                acc[x] += double(in[x]) - out[x];
            }
        }
    });
}

// ---------------------------------------------------------------- alignment

inline float bilinear(const Plane<float>& p, float x, float y) {
    const int ix = int(x), iy = int(y);
    const float fx = x - ix, fy = y - iy;
    const float* a = p.row(iy) + ix;
    const float* b = a + p.w;
    return (a[0] * (1 - fx) + a[1] * fx) * (1 - fy) + (b[0] * (1 - fx) + b[1] * fx) * fy;
}

bool solve(int n, double* a, double* b) {  // Gaussian elimination with partial pivoting
    for (int i = 0; i < n; ++i) {
        int p = i;
        for (int r = i + 1; r < n; ++r)
            if (std::fabs(a[r * n + i]) > std::fabs(a[p * n + i])) p = r;
        if (std::fabs(a[p * n + i]) < 1e-12) return false;
        if (p != i) {
            for (int c = 0; c < n; ++c) std::swap(a[i * n + c], a[p * n + c]);
            std::swap(b[i], b[p]);
        }
        for (int r = i + 1; r < n; ++r) {
            const double f = a[r * n + i] / a[i * n + i];
            for (int c = i; c < n; ++c) a[r * n + c] -= f * a[i * n + c];
            b[r] -= f * b[i];
        }
    }
    for (int i = n - 1; i >= 0; --i) {
        for (int c = i + 1; c < n; ++c) b[i] -= a[i * n + c] * b[c];
        b[i] /= a[i * n + i];
    }
    return true;
}

struct Geometry {  // maps pixels of one pyramid level to normalised coordinates
    double scale, ox, oy;
    double u(double x) const { return x * scale + ox; }
    double v(double y) const { return y * scale + oy; }
    double x(double u_) const { return (u_ - ox) / scale; }
    double y(double v_) const { return (v_ - oy) / scale; }
};

// Refines h so that image(h(x)) matches target(x). Returns the mean robust residual.
// Every step-th pixel in both directions takes part.
double refine(const Plane<float>& target, const Plane<float>& image, const Geometry& g, Homography& h,
              bool projective, int iterations, int step, int threads) {
    const int w = target.w, ht = target.h;
    constexpr int kMax = 10;
    const int geo = projective ? 8 : 4, n = geo + 2;
    double gain = 1, bias = 0, sigma = 12, meanResidual = 0;
    for (int it = 0; it < iterations; ++it) {
        struct Sums { double a[kMax * kMax] = {}, b[kMax] = {}, r = 0, c = 0; };
        const int rows = (ht - 2) / step;
        const int chunk = std::max(4, rows / 32);
        std::vector<Sums> parts(rows / chunk + 1);
        const float fg = float(gain), fb = float(bias), is = float(1.0 / sigma), ig = float(0.25 / g.scale);
        // Local change of the warp per pixel, for sampling the gradient of the warped image.
        const float xx = float(h.m[0]), xy = float(h.m[1]), yx = float(h.m[3]), yy = float(h.m[4]);
        parallel(threads, rows, chunk, [&](int r0, int r1) {
            Sums& s = parts[r0 / chunk];
            for (int r = r0; r < r1; ++r) {
                const int y = 1 + r * step;
                const float *t = target.row(y), *tu = target.row(y - 1), *td = target.row(y + 1);
                const double vd = g.v(y);
                const float v = float(vd);
                const double nx = h.m[1] * vd + h.m[2], ny = h.m[4] * vd + h.m[5], nw = h.m[7] * vd + h.m[8];
                float acc[kMax * kMax] = {}, rhs[kMax] = {}, res = 0;
                int count = 0;
                for (int x = 1 + (r % step); x < w - 1; x += step) {
                    const double ud = g.u(x);
                    const double iw = 1.0 / (h.m[6] * ud + nw);
                    const float sx = float(g.x((h.m[0] * ud + nx) * iw)), sy = float(g.y((h.m[3] * ud + ny) * iw));
                    if (!(sx >= 3 && sy >= 3 && sx < w - 4 && sy < ht - 4)) continue;
                    const float u = float(ud), i = bilinear(image, sx, sy);
                    const float ix = bilinear(image, sx + xx, sy + yx) - bilinear(image, sx - xx, sy - yx);
                    const float iy = bilinear(image, sx + xy, sy + yy) - bilinear(image, sx - xy, sy - yy);
                    const float e = fg * i + fb - t[x];
                    const float q = e * is, wq = 1.f / (1.f + q * q), wt = wq * wq;
                    // Averaging both gradients doubles the convergence rate.
                    const float gx = (fg * ix + t[x + 1] - t[x - 1]) * ig;
                    const float gy = (fg * iy + td[x] - tu[x]) * ig;
                    float j[kMax];
                    if (projective) {
                        const float k = gx * u + gy * v;
                        j[0] = gx * u; j[1] = gx * v; j[2] = gx;
                        j[3] = gy * u; j[4] = gy * v; j[5] = gy;
                        j[6] = -u * k; j[7] = -v * k;
                    } else {
                        j[0] = gx * u + gy * v; j[1] = gy * u - gx * v; j[2] = gx; j[3] = gy;
                    }
                    j[geo] = i; j[geo + 1] = 1;
                    for (int a = 0; a < n; ++a) {
                        const float wa = wt * j[a];
                        for (int b = a; b < n; ++b) acc[a * n + b] += wa * j[b];
                        rhs[a] -= wa * e;
                    }
                    res += std::fabs(e); ++count;
                }
                for (int k = 0; k < n * n; ++k) s.a[k] += acc[k];
                for (int k = 0; k < n; ++k) s.b[k] += rhs[k];
                s.r += res; s.c += count;
            }
        });
        Sums all;
        for (const Sums& s : parts) {
            for (int k = 0; k < n * n; ++k) all.a[k] += s.a[k];
            for (int k = 0; k < n; ++k) all.b[k] += s.b[k];
            all.r += s.r; all.c += s.c;
        }
        if (all.c < 200) return 1e9;
        meanResidual = all.r / all.c;
        sigma = clampf(float(3.0 * meanResidual), 1.5f, 40.f);
        for (int a = 0; a < n; ++a) for (int b = 0; b < a; ++b) all.a[a * n + b] = all.a[b * n + a];
        for (int a = 0; a < n; ++a) all.a[a * n + a] *= 1.0 + 1e-5;
        if (projective) {  // keep the perspective terms calm when the scene cannot pin them down
            all.a[6 * n + 6] += 1e-3 * all.a[0];
            all.a[7 * n + 7] += 1e-3 * all.a[4 * n + 4];
        }
        double b[kMax];
        std::copy(all.b, all.b + n, b);
        if (!solve(n, all.a, b)) break;
        Homography d;
        if (projective) {
            d.m[0] += b[0]; d.m[1] = b[1]; d.m[2] = b[2];
            d.m[3] = b[3]; d.m[4] += b[4]; d.m[5] = b[5];
            d.m[6] = b[6]; d.m[7] = b[7];
        } else {
            d.m[0] += b[0]; d.m[1] = -b[1]; d.m[2] = b[2];
            d.m[3] = b[1]; d.m[4] += b[0]; d.m[5] = b[3];
        }
        h = h * d;
        for (double& m : h.m) m /= h.m[8];
        gain = clampf(float(gain + b[geo]), 0.4f, 2.5f);
        bias = clampf(float(bias + b[geo + 1]), -60.f, 60.f);
        // Largest movement of an image corner in pixels of this level.
        double move = 0;
        for (int k = 0; k < 4; ++k) {
            const double u = (k & 1) ? 1 : -1, v = (k & 2) ? double(ht) / w : -double(ht) / w;
            double ou, ov;
            d.apply(u, v, ou, ov);
            move = std::max(move, std::hypot(ou - u, ov - v) / g.scale);
        }
        if (move < 0.01 && it > 0) break;
    }
    return meanResidual;
}

// Correlation between target and image after warping, over the area they share. -1 if they share little.
double agreement(const Plane<float>& t, const Plane<float>& i, const Geometry& g, const Homography& h) {
    double st = 0, si = 0, stt = 0, sii = 0, sti = 0, c = 0;
    for (int y = 1; y < t.h - 1; ++y) {
        for (int x = 1; x < t.w - 1; ++x) {
            double u, v;
            h.apply(g.u(x), g.v(y), u, v);
            const float sx = float(g.x(u)), sy = float(g.y(v));
            if (!(sx >= 0 && sy >= 0 && sx < i.w - 1.01f && sy < i.h - 1.01f)) continue;
            const double a = t.row(y)[x], b = bilinear(i, sx, sy);
            st += a; si += b; stt += a * a; sii += b * b; sti += a * b; ++c;
        }
    }
    if (c < 0.3 * t.w * t.h) return -1;
    const double vt = stt - st * st / c, vi = sii - si * si / c;
    if (vt / c < 0.5 || vi / c < 0.5) return 1;  // blank pictures agree by definition
    return (sti - st * si / c) / std::sqrt(vt * vi);
}

// Exhaustive translation search on the coarsest level, by normalised correlation.
void coarseShift(const Plane<float>& t, const Plane<float>& i, int& bx, int& by) {
    const int rx = t.w / 4, ry = t.h / 4;
    double best = -2;
    bx = by = 0;
    for (int dy = -ry; dy <= ry; ++dy) {
        for (int dx = -rx; dx <= rx; ++dx) {
            const int x0 = std::max(0, -dx), x1 = std::min(t.w, i.w - dx);
            const int y0 = std::max(0, -dy), y1 = std::min(t.h, i.h - dy);
            double st = 0, si = 0, stt = 0, sii = 0, sti = 0;
            for (int y = y0; y < y1; ++y) {
                const float *a = t.row(y), *b = i.row(y + dy) + dx;
                for (int x = x0; x < x1; ++x) {
                    st += a[x]; si += b[x]; stt += a[x] * a[x]; sii += b[x] * b[x]; sti += a[x] * b[x];
                }
            }
            const double c = double(x1 - x0) * (y1 - y0);
            const double cov = sti - st * si / c, vt = stt - st * st / c, vi = sii - si * si / c;
            // Slight preference for small shifts avoids jumping between repeats of a pattern.
            const double score = cov / std::sqrt(std::max(1e-9, vt * vi)) - 0.002 * std::hypot(dx, dy);
            if (score > best) { best = score; bx = dx; by = dy; }
        }
    }
}

// ---------------------------------------------------------------- resampling

struct Kernel {  // Lanczos-3, 512 phases
    float w[513][6];
    Kernel() {
        for (int p = 0; p <= 512; ++p) {
            const double f = p / 512.0;
            double sum = 0, c[6];
            for (int k = 0; k < 6; ++k) {
                const double x = f - (k - 2);
                const double px = M_PI * x;
                c[k] = std::fabs(x) < 1e-9 ? 1.0
                     : std::fabs(x) >= 3 ? 0.0 : 3 * std::sin(px) * std::sin(px / 3) / (px * px);
                sum += c[k];
            }
            for (int k = 0; k < 6; ++k) w[p][k] = float(c[k] / sum);
        }
    }
};
const Kernel& kernel() { static const Kernel k; return k; }

typedef float Vec4 __attribute__((vector_size(16)));
typedef uint8_t Byte4 __attribute__((vector_size(4)));

inline Vec4 loadPixel(const uint8_t* p) {
    Byte4 b;
    std::memcpy(&b, p, 4);
    return __builtin_convertvector(b, Vec4);
}

struct RowMapper {  // homography evaluated along one output row
    double a, b, c, d, e, f, g, h, i;
    double hw, hh;
    RowMapper(const Homography& H, int W, int Ht) {
        const double s = W / 2.0;
        a = H.m[0]; b = H.m[1]; c = H.m[2]; d = H.m[3]; e = H.m[4]; f = H.m[5];
        g = H.m[6]; h = H.m[7]; i = H.m[8];
        hw = s; hh = Ht / 2.0;
    }
    inline void map(double x, double y, float& sx, float& sy) const {
        const double u = (x + 0.5 - hw) / hw, v = (y + 0.5 - hh) / hw;
        const double w = 1.0 / (g * u + h * v + i);
        sx = float((a * u + b * v + c) * w * hw + hw - 0.5);
        sy = float((d * u + e * v + f) * w * hw + hh - 0.5);
    }
};

}  // namespace

// ---------------------------------------------------------------- homography

Homography Homography::operator*(const Homography& o) const {
    Homography r;
    for (int i = 0; i < 3; ++i)
        for (int j = 0; j < 3; ++j)
            r.m[i * 3 + j] = m[i * 3] * o.m[j] + m[i * 3 + 1] * o.m[3 + j] + m[i * 3 + 2] * o.m[6 + j];
    return r;
}

Homography Homography::inverse() const {
    Homography r;
    r.m[0] = m[4] * m[8] - m[5] * m[7]; r.m[1] = m[2] * m[7] - m[1] * m[8]; r.m[2] = m[1] * m[5] - m[2] * m[4];
    r.m[3] = m[5] * m[6] - m[3] * m[8]; r.m[4] = m[0] * m[8] - m[2] * m[6]; r.m[5] = m[2] * m[3] - m[0] * m[5];
    r.m[6] = m[3] * m[7] - m[4] * m[6]; r.m[7] = m[1] * m[6] - m[0] * m[7]; r.m[8] = m[0] * m[4] - m[1] * m[3];
    const double s = r.m[8];
    for (double& v : r.m) v /= s;
    return r;
}

// ---------------------------------------------------------------- stacker: alignment

Stacker::Stacker(const Options& options, int frameCount, int fullWidth, int fullHeight)
    : opt_(options), n_(frameCount), fullW_(fullWidth), fullH_(fullHeight) {
    opt_.radius = clampi(opt_.radius, 1, 16);
    opt_.smoothing = clampi(opt_.smoothing, 0, 10);
    threads_ = opt_.threads > 0 ? opt_.threads : clampi(int(std::thread::hardware_concurrency()), 1, 8);
    toFrame_.assign(n_, Homography());
    gain_.assign(n_, {1.f, 1.f, 1.f});
    used_.assign(n_, 1);
    usedCount_ = n_;
    crop_ = {0, 0, fullW_, fullH_};
    reference_ = n_ / 2;
}

bool Stacker::addAlignmentFrame(const uint8_t* rgba, int w, int h, size_t stride) {
    const double k = std::max(1.0, std::round(double(fullW_) / w));  // decode reduction factor
    std::vector<AlignLevel> cur(1);
    cur[0].img = Plane<float>(w, h);
    std::vector<uint8_t> rgb(size_t(w) * h * 3);
    parallel(threads_, h, 32, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const uint8_t* s = rgba + y * stride;
            uint8_t* c = &rgb[size_t(y) * w * 3];
            float* o = cur[0].img.row(y);
            for (int x = 0; x < w; ++x) {
                c[3 * x] = s[4 * x]; c[3 * x + 1] = s[4 * x + 1]; c[3 * x + 2] = s[4 * x + 2];
                o[x] = 0.299f * s[4 * x] + 0.587f * s[4 * x + 1] + 0.114f * s[4 * x + 2];
            }
        }
    });
    smooth(cur[0].img, threads_);  // calms noise and compression blocks before matching
    while (std::min(cur.back().img.w, cur.back().img.h) >= 80) {
        AlignLevel next;
        downf(cur.back().img, next.img, threads_);
        cur.push_back(std::move(next));
    }

    auto geometry = [&](int level) {
        const double f = double(1 << level) * k, half = fullW_ / 2.0;
        return Geometry{f / half, (0.5 * k - half) / half, (0.5 * k - fullH_ / 2.0) / half};
    };
    // Lines the new frame up with the latest member of a group.
    auto match = [&](const Group& to, Homography& step) {
        const auto& from = to.levels;
        if (from[0].img.w != w || from[0].img.h != h) return false;
        if (!opt_.align) return true;
        const int top = int(cur.size()) - 1;
        int dx, dy;
        coarseShift(from[top].img, cur[top].img, dx, dy);
        step.m[2] = dx * geometry(top).scale;
        step.m[5] = dy * geometry(top).scale;
        double residual = 0;
        for (int l = top; l >= 0; --l) {
            // Odd steps visit every phase of the 8x8 JPEG grid, whose fixed pattern would bias the fit.
            const int skip = std::max(1, int(std::lround(std::sqrt(cur[l].img.size() / 300000.0)))) | 1;
            const int depth = top - l;
            if (depth < 3) refine(from[l].img, cur[l].img, geometry(l), step, false, 12, 1, threads_);
            if (depth >= 2 || l == 0)
                residual = refine(from[l].img, cur[l].img, geometry(l), step, true, 10, skip, threads_);
        }
        const double scale = std::sqrt(std::fabs(step.m[0] * step.m[4] - step.m[1] * step.m[3]));
        if (!(residual < 1e8 && std::isfinite(scale) && scale > 0.7 && scale < 1.4 && std::fabs(step.m[2]) < 0.7 &&
              std::fabs(step.m[5]) < 0.7 && std::fabs(step.m[6]) < 0.2 && std::fabs(step.m[7]) < 0.2)) return false;
        const int check = std::max(0, top - 1);  // coarse enough for a change of focus not to matter
        return agreement(from[check].img, cur[check].img, geometry(check), step) > 0.7;
    };

    const int index = int(chain_.size());
    int found = -1;
    Homography step;
    for (int g = int(groups_.size()) - 1; g >= 0 && found < 0; --g) {
        step = Homography();
        if (match(groups_[g], step)) found = g;
    }
    if (found < 0) {
        const bool first = groups_.empty();
        if (groups_.size() >= 3) {  // keep memory in check: forget the weakest group
            auto weakest = std::min_element(groups_.begin(), groups_.end(),
                                            [](const Group& a, const Group& b) { return a.count < b.count; });
            const int gone = int(weakest - groups_.begin());
            groups_.erase(weakest);
            for (int& g : groupOf_) g = g == gone ? -1 : (g > gone ? g - 1 : g);
        }
        Group fresh;
        fresh.levels = std::move(cur);
        fresh.rgb = std::move(rgb);
        fresh.count = 1;
        fresh.latest = index;
        groups_.push_back(std::move(fresh));
        groupOf_.push_back(int(groups_.size()) - 1);
        chain_.push_back(Homography());
        chainGain_.push_back({1.f, 1.f, 1.f});
        return first;
    }

    Group& group = groups_[found];
    if (opt_.matchExposure) {
        // Mean colour over the shared, unclipped area; defocus leaves it unchanged.
        const Geometry g = geometry(0);
        double a[3] = {}, b[3] = {};
        for (int y = 4; y < h - 4; y += 4) {
            for (int x = 4; x < w - 4; x += 4) {
                double su, sv;
                step.apply(g.u(x), g.v(y), su, sv);
                const int ix = int(std::lround(g.x(su))), iy = int(std::lround(g.y(sv)));
                if (ix < 0 || iy < 0 || ix >= w || iy >= h) continue;
                const uint8_t* p = &group.rgb[(size_t(y) * w + x) * 3];
                const uint8_t* q = &rgb[(size_t(iy) * w + ix) * 3];
                if (std::max({p[0], p[1], p[2], q[0], q[1], q[2]}) > 248) continue;
                for (int c = 0; c < 3; ++c) { a[c] += p[c]; b[c] += q[c]; }
            }
        }
        for (int c = 0; c < 3; ++c)
            if (a[c] > 0 && b[c] > 0) group.gain[c] *= clampf(float(a[c] / b[c]), 0.5f, 2.f);
    }
    group.toLatest = step * group.toLatest;
    for (double& m : group.toLatest.m) m /= group.toLatest.m[8];
    group.levels = std::move(cur);
    group.rgb = std::move(rgb);
    group.latest = index;
    ++group.count;
    groupOf_.push_back(found);
    chain_.push_back(group.toLatest);
    chainGain_.push_back(group.gain);
    return true;
}

void Stacker::finishAlignment() {
    if (int(chain_.size()) == n_) {
        int main = 0;
        for (int g = 1; g < int(groups_.size()); ++g) if (groups_[g].count > groups_[main].count) main = g;
        usedCount_ = 0;
        std::vector<int> members;
        for (int i = 0; i < n_; ++i) {
            used_[i] = groupOf_[i] == main;
            if (used_[i]) { members.push_back(i); ++usedCount_; }
        }
        const int middle = members[members.size() / 2];
        // The frame with the narrowest view is covered by all the others, so little gets cropped.
        double bestScale = -1;
        int narrow = middle;
        std::vector<double> scales(n_);
        for (int i : members) {
            const auto& m = chain_[i].m;
            scales[i] = std::sqrt(std::fabs(m[0] * m[4] - m[1] * m[3]));
            if (scales[i] > bestScale) { bestScale = scales[i]; narrow = i; }
        }
        reference_ = bestScale / scales[middle] < 1.002 ? middle : narrow;
        const Homography inv = chain_[reference_].inverse();
        for (int i : members) {
            toFrame_[i] = i == reference_ ? Homography() : chain_[i] * inv;
            for (int c = 0; c < 3; ++c) {
                const float g = chainGain_[i][c] / chainGain_[reference_][c];
                gain_[i][c] = std::fabs(g - 1.f) < 0.003f ? 1.f : g;
            }
        }
    }
    groups_.clear();
    computeCrop();
}

void Stacker::computeCrop() {
    double x0 = 0, y0 = 0, x1 = fullW_, y1 = fullH_;
    const double limX = fullW_ * 0.35, limY = fullH_ * 0.35;
    std::vector<RowMapper> maps;
    for (int i = 0; i < n_; ++i) if (used_[i]) maps.emplace_back(toFrame_[i], fullW_, fullH_);
    auto outside = [&](double x, double y) {
        for (const auto& m : maps) {
            float sx, sy;
            m.map(x - 0.5, y - 0.5, sx, sy);
            if (sx < -0.75f || sy < -0.75f || sx > fullW_ - 0.25f || sy > fullH_ - 0.25f) return true;
        }
        return false;
    };
    const double sx = std::max(1.0, fullW_ / 1000.0), sy = std::max(1.0, fullH_ / 1000.0);
    for (bool moved = true; moved;) {
        moved = false;
        bool l = false, r = false, t = false, b = false;
        for (int k = 1; k < 16; ++k) {  // corners are judged by the sides they belong to
            const double f = k / 16.0, x = x0 + (x1 - x0) * f, y = y0 + (y1 - y0) * f;
            l |= outside(x0, y); r |= outside(x1, y); t |= outside(x, y0); b |= outside(x, y1);
        }
        if (!(l || r || t || b)) {
            if (outside(x0, y0)) l = t = true;
            if (outside(x1, y0)) r = t = true;
            if (outside(x0, y1)) l = b = true;
            if (outside(x1, y1)) r = b = true;
        }
        if (l && x0 < limX) { x0 += sx; moved = true; }
        if (r && x1 > fullW_ - limX) { x1 -= sx; moved = true; }
        if (t && y0 < limY) { y0 += sy; moved = true; }
        if (b && y1 > fullH_ - limY) { y1 -= sy; moved = true; }
    }
    crop_.x = int(std::ceil(x0)); crop_.y = int(std::ceil(y0));
    crop_.w = (int(std::floor(x1)) - crop_.x) & ~1;
    crop_.h = (int(std::floor(y1)) - crop_.y) & ~1;
}

// ---------------------------------------------------------------- stacker: resampling

namespace {

bool isIdentity(const Homography& h) {
    const Homography i;
    for (int k = 0; k < 9; ++k) if (std::fabs(h.m[k] - i.m[k]) > 1e-9) return false;
    return true;
}

// Calls put(row, x, pixel) for every output pixel, sampling with Lanczos-3.
template <class Put>
void resample(const Homography& H, const Rect& crop, const uint8_t* rgba, int w, int h, size_t stride,
              int threads, Put&& put) {
    if (isIdentity(H)) {
        parallel(threads, crop.h, 16, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) {
                const uint8_t* s = rgba + size_t(y + crop.y) * stride + size_t(crop.x) * 4;
                for (int x = 0; x < crop.w; ++x) put(y, x, loadPixel(s + 4 * x));
            }
        });
        return;
    }
    const Kernel& K = kernel();
    const RowMapper map(H, w, h);
    parallel(threads, crop.h, 16, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            for (int x = 0; x < crop.w; ++x) {
                float sx, sy;
                map.map(x + crop.x, y + crop.y, sx, sy);
                sx = clampf(sx, -1.f, float(w)); sy = clampf(sy, -1.f, float(h));
                const int ix = int(std::floor(sx)), iy = int(std::floor(sy));
                const float* wx = K.w[int((sx - ix) * 512.f + 0.5f)];
                const float* wy = K.w[int((sy - iy) * 512.f + 0.5f)];
                Vec4 acc = {0, 0, 0, 0};
                if (ix >= 2 && iy >= 2 && ix < w - 3 && iy < h - 3) {
                    const uint8_t* p = rgba + size_t(iy - 2) * stride + size_t(ix - 2) * 4;
                    for (int r = 0; r < 6; ++r, p += stride) {
                        const Vec4 line = loadPixel(p) * wx[0] + loadPixel(p + 4) * wx[1] +
                                          loadPixel(p + 8) * wx[2] + loadPixel(p + 12) * wx[3] +
                                          loadPixel(p + 16) * wx[4] + loadPixel(p + 20) * wx[5];
                        acc += line * wy[r];
                    }
                } else {
                    for (int r = 0; r < 6; ++r) {
                        const uint8_t* p = rgba + size_t(clampi(iy - 2 + r, 0, h - 1)) * stride;
                        Vec4 line = {0, 0, 0, 0};
                        for (int c = 0; c < 6; ++c) line += loadPixel(p + 4 * clampi(ix - 2 + c, 0, w - 1)) * wx[c];
                        acc += line * wy[r];
                    }
                }
                put(y, x, acc);
            }
        }
    });
}

void ensure(Plane<int16_t>& p, int w, int h) { if (p.w != w || p.h != h) p = Plane<int16_t>(w, h); }

}  // namespace

void Stacker::warpColour(int index, const uint8_t* rgba, int w, int h, size_t stride, Plane3& out) const {
    for (auto& p : out) ensure(p, crop_.w, crop_.h);
    const float g0 = gain_[index][0] * kScale, g1 = gain_[index][1] * kScale, g2 = gain_[index][2] * kScale;
    int16_t *r = out[0].d.get(), *g = out[1].d.get(), *b = out[2].d.get();
    const size_t cw = crop_.w;
    resample(toFrame_[index], crop_, rgba, w, h, stride, threads_, [=](int y, int x, Vec4 v) {
        const size_t o = size_t(y) * cw + x;
        r[o] = int16_t(clampf(v[0] * g0, 0.f, kMaxValue) + 0.5f);
        g[o] = int16_t(clampf(v[1] * g1, 0.f, kMaxValue) + 0.5f);
        b[o] = int16_t(clampf(v[2] * g2, 0.f, kMaxValue) + 0.5f);
    });
}

void Stacker::warpLuma(int index, const uint8_t* rgba, int w, int h, size_t stride, Plane<int16_t>& out) const {
    ensure(out, crop_.w, crop_.h);
    const float a = 0.299f * gain_[index][0] * kScale, b = 0.587f * gain_[index][1] * kScale,
                c = 0.114f * gain_[index][2] * kScale;
    int16_t* d = out.d.get();
    const size_t cw = crop_.w;
    resample(toFrame_[index], crop_, rgba, w, h, stride, threads_, [=](int y, int x, Vec4 v) {
        d[size_t(y) * cw + x] = int16_t(clampf(v[0] * a + v[1] * b + v[2] * c, 0.f, kMaxValue) + 0.5f);
    });
}

// ---------------------------------------------------------------- stacker: passes

void Stacker::addFrame(int pass, int index, const uint8_t* rgba, int w, int h, size_t stride) {
    if (!isUsed(index) || w != fullW_ || h != fullH_) return;
    if (pass == 0) analyseFrame(index, rgba, w, h, stride);
    else if (opt_.method == Method::DepthMap) fuseDepthFrame(index, rgba, w, h, stride);
    else fusePyramidFrame(index, rgba, w, h, stride);
}

void Stacker::finishPass(int pass) {
    if (pass == 0) finishDepth();
    else if (opt_.method != Method::DepthMap) collapsePyramid();
    if (pass == 1) resultWeight_.reset();
}

// Pass 1: how sharp is this frame around every pixel, compared with the ones before it?
void Stacker::analyseFrame(int index, const uint8_t* rgba, int w, int h, size_t stride) {
    warpLuma(index, rgba, w, h, stride, luma_);
    Plane<int16_t> half, quarter;
    down16(luma_, half, threads_);
    down16(half, quarter, threads_);
    const int hw = half.w, hh = half.h;
    Plane<float> focus(hw, hh);
    const float inv = 1.f / (float(kScale) * kScale);
    parallel(threads_, hh, 16, [&](int y0, int y1) {
        std::vector<int32_t> up0(luma_.w + 4), up1(luma_.w + 4), mid(hw + 4), tmp(luma_.w + 8);
        for (int y = y0; y < y1; ++y) {
            // Fine band: full resolution minus its low-pass, pooled over 2x2 pixels.
            const int a = 2 * y, b = std::min(2 * y + 1, luma_.h - 1);
            expandRow(half, a, luma_.w, up0.data(), tmp.data());
            expandRow(half, b, luma_.w, up1.data(), tmp.data());
            expandRow(quarter, y, hw, mid.data(), tmp.data());
            const int16_t *r0 = luma_.row(a), *r1 = luma_.row(b), *m = half.row(y);
            float* o = focus.row(y);
            for (int x = 0; x < hw; ++x) {
                const int x0 = 2 * x, x1 = std::min(2 * x + 1, luma_.w - 1);
                const float p = float(r0[x0] - up0[x0]), q = float(r0[x1] - up0[x1]);
                const float r = float(r1[x0] - up1[x0]), s = float(r1[x1] - up1[x1]);
                const float c = float(m[x] - mid[x]);
                o[x] = (0.25f * (p * p + q * q + r * r + s * s) + c * c) * inv;
            }
        }
    });
    const int r = std::max(1, (opt_.radius + 1) / 2);
    boxBlur(focus, r, threads_);
    boxBlur(focus, r, threads_);

    if (best_.empty()) {
        best_ = Plane<float>(hw, hh); before_ = Plane<float>(hw, hh); after_ = Plane<float>(hw, hh);
        last_ = Plane<float>(hw, hh); sum_ = Plane<float>(hw, hh);
        bestIndex_ = Plane<int16_t>(hw, hh); guide_ = Plane<uint8_t>(hw, hh);
        best_.fill(-1.f); before_.fill(0.f); after_.fill(0.f); last_.fill(0.f); sum_.fill(0.f);
        bestIndex_.fill(0);
    }
    const int previous = lastAnalysed_;
    lastAnalysed_ = index;
    ++analysed_;
    parallel(threads_, hh, 32, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            float *bf = best_.row(y), *pf = before_.row(y), *nf = after_.row(y), *lf = last_.row(y), *sf = sum_.row(y);
            int16_t* bi = bestIndex_.row(y);
            uint8_t* gd = guide_.row(y);
            const float* f = focus.row(y);
            const int16_t* m = half.row(y);
            for (int x = 0; x < hw; ++x) {
                sf[x] += f[x];
                if (f[x] > bf[x]) {
                    bf[x] = f[x]; bi[x] = int16_t(index); pf[x] = lf[x]; nf[x] = 0;
                    gd[x] = uint8_t(m[x] / kScale);
                } else if (bi[x] == previous) {
                    nf[x] = f[x];
                }
                lf[x] = f[x];
            }
        }
    });
}

void Stacker::finishDepth() {
    const int w = best_.w, h = best_.h;
    luma_.reset();
    last_.reset();
    depth_ = Plane<float>(w, h);
    confidence_ = Plane<float>(w, h);

    // Sensor noise, taken from the least detailed parts of the picture.
    std::vector<float> sample;
    for (int y = 0; y < h; y += 7) for (int x = 0; x < w; x += 7) sample.push_back(sum_.row(y)[x] / std::max(1, analysed_));
    std::nth_element(sample.begin(), sample.begin() + sample.size() / 20, sample.end());
    const float noise = clampf(sample[sample.size() / 20], 0.05f, 200.f);

    // A blurred bright edge spills weak contrast into the smooth area beside it, which would read as
    // the wrong depth. Such spill is faint next to the edge itself, so compare with the surroundings.
    Plane<float> around(w, h);
    std::copy(best_.d.get(), best_.d.get() + best_.size(), around.d.get());
    const int reach = clampi(std::min(w, h) / 30, 8, 48);
    boxBlur(around, reach, threads_);
    boxBlur(around, reach / 2, threads_);

    parallel(threads_, h, 32, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            for (int x = 0; x < w; ++x) {
                const float b = best_.row(y)[x], p = before_.row(y)[x], q = after_.row(y)[x];
                const int i = bestIndex_.row(y)[x];
                float sub = 0;
                if (i > 0 && i < n_ - 1) {  // parabola through the log-sharpness of three frames
                    const float lb = std::log(b + 1e-3f), lp = std::log(p + 1e-3f), lq = std::log(q + 1e-3f);
                    const float den = lp - 2 * lb + lq;
                    if (den < -1e-5f) sub = clampf(0.5f * (lp - lq) / den, -0.5f, 0.5f);
                }
                depth_.row(y)[x] = i + sub;
                const float mean = sum_.row(y)[x] / std::max(1, analysed_);
                const float peak = (b - mean) / (b + 1e-6f);
                confidence_.row(y)[x] = smoothstep(0.12f, 0.55f, peak) * smoothstep(1.2f, 6.f, b / noise) *
                                         smoothstep(0.1f, 0.7f, b / (around.row(y)[x] + 1e-6f));
            }
        }
    });
    std::vector<double> share(n_, 0.0);
    for (int y = 0; y < h; y += 3) for (int x = 0; x < w; x += 3) share[bestIndex_.row(y)[x]] += confidence_.row(y)[x];
    sharpest_ = int(std::max_element(share.begin(), share.end()) - share.begin());
    if (!used_[sharpest_]) sharpest_ = reference_;
    best_.reset(); before_.reset(); after_.reset(); sum_.reset(); bestIndex_.reset();

    if (n_ > 1) {
        // Fill areas without detail from their surroundings, coarse to fine.
        struct L { Plane<float> v, c; };
        std::vector<L> pyr;
        {
            L l0{Plane<float>(w, h), Plane<float>(w, h)};
            for (size_t i = 0; i < l0.v.size(); ++i) {
                const float c = confidence_.d[i] + 1e-5f;
                l0.c.d[i] = c; l0.v.d[i] = c * depth_.d[i];
            }
            pyr.push_back(std::move(l0));
        }
        while (std::min(pyr.back().v.w, pyr.back().v.h) > 4) {
            L n;
            downf(pyr.back().v, n.v, threads_);
            downf(pyr.back().c, n.c, threads_);
            pyr.push_back(std::move(n));
        }
        Plane<float> filled(pyr.back().v.w, pyr.back().v.h);
        for (size_t i = 0; i < filled.size(); ++i) filled.d[i] = pyr.back().v.d[i] / pyr.back().c.d[i];
        for (int l = int(pyr.size()) - 2; l >= 0; --l) {
            Plane<float> fine(pyr[l].v.w, pyr[l].v.h);
            parallel(threads_, fine.h, 32, [&](int y0, int y1) {
                for (int y = y0; y < y1; ++y) {
                    const float sy = std::min(y * 0.5f, filled.h - 1.f);
                    const int iy = std::min(int(sy), filled.h - 2);
                    const float fy = sy - iy;
                    for (int x = 0; x < fine.w; ++x) {
                        const float sx = std::min(x * 0.5f, filled.w - 1.f);
                        const int ix = std::min(int(sx), filled.w - 2);
                        const float fx = sx - ix;
                        const float *a = filled.row(iy) + ix, *b = filled.row(iy + 1) + ix;
                        const float coarse = (a[0] * (1 - fx) + a[1] * fx) * (1 - fy) + (b[0] * (1 - fx) + b[1] * fx) * fy;
                        const float c = pyr[l].c.row(y)[x];
                        const float t = std::min(1.f, c * 1.5f);
                        fine.row(y)[x] = t * (pyr[l].v.row(y)[x] / c) + (1 - t) * coarse;
                    }
                }
            });
            filled = std::move(fine);
        }
        depth_ = std::move(filled);
        pyr.clear();

        if (opt_.smoothing > 0) {
            // Confidence-weighted guided filter: smooth surfaces, edges kept where the picture has edges.
            const int r = 1 + opt_.smoothing;
            const float eps = 0.0006f * opt_.smoothing;
            Plane<float> sw(w, h), si(w, h), sd(w, h), sii(w, h), sid(w, h);
            parallel(threads_, h, 32, [&](int y0, int y1) {
                for (size_t i = size_t(y0) * w, e = size_t(y1) * w; i < e; ++i) {
                    const float c = confidence_.d[i] + 0.02f, g = guide_.d[i] / 255.f, d = depth_.d[i];
                    sw.d[i] = c; si.d[i] = c * g; sd.d[i] = c * d; sii.d[i] = c * g * g; sid.d[i] = c * g * d;
                }
            });
            for (auto* p : {&sw, &si, &sd, &sii, &sid}) boxBlur(*p, r, threads_);
            parallel(threads_, h, 32, [&](int y0, int y1) {
                for (size_t i = size_t(y0) * w, e = size_t(y1) * w; i < e; ++i) {
                    const float k = 1.f / sw.d[i], mi = si.d[i] * k, md = sd.d[i] * k;
                    const float a = (sid.d[i] * k - mi * md) / (sii.d[i] * k - mi * mi + eps);
                    si.d[i] = a; sd.d[i] = md - a * mi;
                }
            });
            boxBlur(si, r, threads_);
            boxBlur(sd, r, threads_);
            const float top = float(n_ - 1);
            parallel(threads_, h, 32, [&](int y0, int y1) {
                for (size_t i = size_t(y0) * w, e = size_t(y1) * w; i < e; ++i)
                    depth_.d[i] = clampf(si.d[i] * guide_.d[i] / 255.f + sd.d[i], 0.f, top);
            });
        }
    }
    guide_.reset();
}

// Pass 2, depth-map method: take each pixel from the frames nearest its depth.
void Stacker::fuseDepthFrame(int index, const uint8_t* rgba, int w, int h, size_t stride) {
    Plane3 cur;
    warpColour(index, rgba, w, h, stride, cur);
    const int cw = crop_.w, ch = crop_.h;
    if (resultWeight_.empty()) {
        for (auto& p : result_) { p = Plane<int16_t>(cw, ch); p.fill(0); }
        resultWeight_ = Plane<float>(cw, ch);
        resultWeight_.fill(0.f);
    }
    parallel(threads_, ch, 16, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float sy = std::min(y * 0.5f, depth_.h - 1.f);
            const int iy = std::min(int(sy), depth_.h - 2);
            const float fy = sy - iy;
            const float *a = depth_.row(iy), *b = depth_.row(iy + 1);
            const float* cf = confidence_.row(iy);
            float* wt = resultWeight_.row(y);
            int16_t* o[3] = {result_[0].row(y), result_[1].row(y), result_[2].row(y)};
            const int16_t* s[3] = {cur[0].row(y), cur[1].row(y), cur[2].row(y)};
            for (int x = 0; x < cw; ++x) {
                const int ix = std::min(x >> 1, depth_.w - 2);
                const float fx = std::min(x * 0.5f - ix, 1.f);
                const float d = (a[ix] * (1 - fx) + a[ix + 1] * fx) * (1 - fy) + (b[ix] * (1 - fx) + b[ix + 1] * fx) * fy;
                // Featureless areas average more frames, which lowers noise.
                const float reach = 1.f + 7.f * (1.f - cf[ix]);
                const float k = 1.f - std::fabs(d - index) / reach;
                if (k <= 0.f && n_ > 1) continue;
                const float kw = n_ > 1 ? k * k : 1.f;
                wt[x] += kw;
                const float t = kw / wt[x];
                for (int c = 0; c < 3; ++c) o[c][x] = int16_t(std::lround(o[c][x] + t * (s[c][x] - o[c][x])));
            }
        }
    });
}

// Pass 2, pyramid methods: at every scale, favour the frame with the most local contrast.
void Stacker::fusePyramidFrame(int index, const uint8_t* rgba, int w, int h, size_t stride) {
    if (levels_.empty()) {
        int lw = crop_.w, lh = crop_.h;
        for (;;) {
            Level l;
            l.w = lw; l.h = lh;
            for (auto& p : l.fused) { p = Plane<int16_t>(lw, lh); p.fill(0); }
            l.weight = Plane<float>(lw, lh);
            l.weight.fill(0.f);
            levels_.push_back(std::move(l));
            if (std::min(lw, lh) < 48 || levels_.size() >= 8) break;
            lw = (lw + 1) / 2; lh = (lh + 1) / 2;
        }
    }
    warpColour(index, rgba, w, h, stride, levels_[0].cur);
    const int count = int(levels_.size());
    for (int l = 0; l + 1 < count; ++l)
        for (int c = 0; c < 3; ++c) down16(levels_[l].cur[c], levels_[l + 1].cur[c], threads_);
    for (int l = 0; l + 1 < count; ++l) {
        Level& L = levels_[l];
        parallel(threads_, L.h, 32, [&](int y0, int y1) {
            std::vector<int32_t> up(L.w + 4), tmp(L.w + 8);
            for (int y = y0; y < y1; ++y)
                for (int c = 0; c < 3; ++c) {
                    expandRow(levels_[l + 1].cur[c], y, L.w, up.data(), tmp.data());
                    int16_t* p = L.cur[c].row(y);
                    for (int x = 0; x < L.w; ++x) p[x] = int16_t(p[x] - up[x]);
                }
        });
    }

    const bool guided = opt_.method == Method::Detail && !depth_.empty() && n_ > 2;
    const float inv = 1.f / (float(kScale) * kScale);
    for (int l = 0; l < count; ++l) {
        Level& L = levels_[l];
        const bool base = l == count - 1;
        // The base level holds overall brightness: weigh it by the contrast one level up.
        const Level& E = base && count > 1 ? levels_[l - 1] : L;
        const int r = clampi(1 + opt_.radius / 4, 1, 4);
        const int shiftE = &E == &L ? 0 : 1;

        auto energyRow = [&](int y, float* e) {  // squared detail, strongest channel
            const int16_t *a = E.cur[0].row(y), *b = E.cur[1].row(y), *c = E.cur[2].row(y);
            for (int x = 0; x < E.w; ++x) {
                const float p = float(a[x]) * a[x], q = float(b[x]) * b[x], s = float(c[x]) * c[x];
                e[x] = std::max(p, std::max(q, s)) * inv;
            }
        };
        if (L.noise == 0) {
            std::vector<float> e(E.w), sample;
            for (int y = 0; y < E.h; y += 5) {
                energyRow(y, e.data());
                for (int x = 4; x + 4 < E.w; x += 9) {
                    float m = 0;
                    for (int k = -4; k <= 4; ++k) m += e[x + k];
                    sample.push_back(m / 9);
                }
            }
            if (sample.size() > 20) {
                std::nth_element(sample.begin(), sample.begin() + sample.size() / 10, sample.end());
                L.noise = clampf(8.f * sample[sample.size() / 10], 0.2f, 3000.f);
            } else L.noise = 1.f;
        }
        const float noise = L.noise;
        const float dscale = 1.f / 2.f;  // depth map is at half resolution
        parallel(threads_, L.h, 16, [&](int y0, int y1) {
            const int ew = E.w, span = 2 * r + 1;
            std::vector<float> rows(size_t(span) * ew), sum(ew), line(ew + 2 * r), en(ew);
            int loaded = -1000000;
            for (int y = y0; y < y1; ++y) {
                const int cy = std::min(y << shiftE, E.h - 1);
                if (loaded != cy) {
                    std::fill(sum.begin(), sum.end(), 0.f);
                    for (int k = -r; k <= r; ++k) {
                        const int yy = clampi(cy + k, 0, E.h - 1);
                        float* rr = &rows[size_t(k + r) * ew];
                        energyRow(yy, rr);
                        const float wk = float(r + 1 - std::abs(k));
                        for (int x = 0; x < ew; ++x) sum[x] += wk * rr[x];
                    }
                    for (int x = -r; x < ew + r; ++x) line[x + r] = sum[clampi(x, 0, ew - 1)];
                    std::fill(en.begin(), en.end(), 0.f);
                    const float norm = 1.f / float((r + 1) * (r + 1) * (r + 1) * (r + 1));
                    for (int k = -r; k <= r; ++k) {
                        const float wk = float(r + 1 - std::abs(k)) * norm;
                        const float* src = &line[k + r];
                        for (int x = 0; x < ew; ++x) en[x] += wk * src[x];
                    }
                    loaded = cy;
                }
                float* wt = L.weight.row(y);
                int16_t* o[3] = {L.fused[0].row(y), L.fused[1].row(y), L.fused[2].row(y)};
                const int16_t* s[3] = {L.cur[0].row(y), L.cur[1].row(y), L.cur[2].row(y)};
                const float *dp = nullptr, *cp = nullptr;
                if (guided) {
                    const int dy = clampi(int(float(y << l) * dscale), 0, depth_.h - 1);
                    dp = depth_.row(dy); cp = confidence_.row(dy);
                }
                for (int x = 0; x < L.w; ++x) {
                    const float e = (en[std::min(x << shiftE, ew - 1)] + noise) * (1.f / 256.f);
                    // A steep power picks the sharpest frame where there is detail and averages the
                    // frames, which removes noise, where all of them are equally smooth.
                    float k = e * e * e;
                    k = k * k;
                    if (guided) {
                        // Trust the depth map where it is certain; elsewhere let contrast decide.
                        const int dx = std::min(int(float(x << l) * dscale), depth_.w - 1);
                        const float reach = 1.5f + 8.f * (1.f - cp[dx]) + 0.5f * l;
                        const float q = (dp[dx] - index) / reach;
                        const float g = 1.f / (1.f + q * q);
                        k *= g * g * g * g + 0.1f;
                    }
                    k += 1e-30f;
                    wt[x] += k;
                    const float t = k / wt[x];
                    for (int c = 0; c < 3; ++c) o[c][x] = int16_t(std::lround(o[c][x] + t * (s[c][x] - o[c][x])));
                }
            }
        });
    }
}

void Stacker::collapsePyramid() {
    if (levels_.empty()) return;
    for (auto& l : levels_) { l.weight.reset(); for (auto& p : l.cur) p.reset(); }
    for (int l = int(levels_.size()) - 2; l >= 0; --l) {
        Level &L = levels_[l], &C = levels_[l + 1];
        parallel(threads_, L.h, 32, [&](int y0, int y1) {
            std::vector<int32_t> up(L.w + 4), tmp(L.w + 8);
            for (int y = y0; y < y1; ++y)
                for (int c = 0; c < 3; ++c) {
                    expandRow(C.fused[c], y, L.w, up.data(), tmp.data());
                    int16_t* p = L.fused[c].row(y);
                    for (int x = 0; x < L.w; ++x) p[x] = int16_t(clampi(p[x] + up[x], -8000, 24000));
                }
        });
        for (auto& p : C.fused) p.reset();
    }
    for (int c = 0; c < 3; ++c) result_[c] = std::move(levels_[0].fused[c]);
    levels_.clear();
}

// ---------------------------------------------------------------- stacker: output

namespace {

struct Placement {  // where output pixel (x, y) lands after rotation
    int w, h, rotation;
    size_t stride;
    inline uint8_t* at(uint8_t* base, int x, int y) const {
        switch (rotation) {
            case 90: return base + size_t(x) * stride + size_t(h - 1 - y) * 4;
            case 180: return base + size_t(h - 1 - y) * stride + size_t(w - 1 - x) * 4;
            case 270: return base + size_t(w - 1 - x) * stride + size_t(y) * 4;
            default: return base + size_t(y) * stride + size_t(x) * 4;
        }
    }
};

}  // namespace

void Stacker::render(uint8_t* rgba, size_t stride, int rotation, const Finish& f) const {
    if (result_[0].empty()) return;
    const int w = crop_.w, h = crop_.h;
    const Placement place{w, h, rotation, stride};
    const float inv = 1.f / kScale;

    Plane<float> luma(w, h), wide;
    parallel(threads_, h, 32, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const int16_t *r = result_[0].row(y), *g = result_[1].row(y), *b = result_[2].row(y);
            float* o = luma.row(y);
            for (int x = 0; x < w; ++x) o[x] = (0.299f * r[x] + 0.587f * g[x] + 0.114f * b[x]) * inv;
        }
    });

    // Tone curve: spread the picture over the full range and bring the midtones up if they are dark.
    std::vector<float> tone(1025, 1.f);
    if (f.light > 0) {
        std::vector<double> histogram(256, 0.0);
        double count = 0;
        for (int y = 0; y < h; y += 3) for (int x = 0; x < w; x += 3) {
            histogram[clampi(int(luma.row(y)[x]), 0, 255)] += 1;
            ++count;
        }
        auto percentile = [&](double p) {
            double acc = 0;
            for (int i = 0; i < 256; ++i) if ((acc += histogram[i]) >= p * count) return float(i);
            return 255.f;
        };
        const float black = std::min(percentile(0.004) * 0.85f, 40.f);
        const float white = std::max(percentile(0.996), black + 50.f);
        const float gain = clampf(246.f / (white - black), 1.f, 2.6f);
        const float mid = clampf((percentile(0.5) - black) * gain / 255.f, 0.02f, 0.98f);
        // Move the middle part of the way to a normal brightness; night scenes keep their mood.
        const float goal = mid < 0.40f ? mid + 0.55f * (0.40f - mid) : mid;
        const float gamma = clampf(std::log(goal) / std::log(mid), 0.62f, 1.f);
        for (int i = 0; i <= 1024; ++i) {
            const float v = i * (255.f / 1024.f);
            const float t = clampf((v - black) * gain / 255.f, 0.f, 1.15f);
            const float curved = std::min(255.f, 255.f * std::pow(t, gamma));
            const float target = v + f.light * (curved - v);
            tone[i] = v < 1.f ? 1.f : clampf(target / v, 0.2f, 3.2f);
        }
        for (int i = 3; i >= 0; --i) tone[i] = tone[4];
    }

    // Grain left in the picture, from the calmest tenth of small blocks.
    float grain = 0.6f;
    {
        std::vector<float> blocks;
        for (int y = 8; y + 10 < h; y += 37) for (int x = 8; x + 10 < w; x += 41) {
            float e = 0;
            for (int j = 0; j < 6; ++j) for (int i = 0; i < 6; ++i) {
                const float *p = luma.row(y + j) + x + i, *u = luma.row(y + j - 1) + x + i, *d = luma.row(y + j + 1) + x + i;
                const float v = p[0] - 0.25f * (p[-1] + p[1] + u[0] + d[0]);
                e += v * v;
            }
            blocks.push_back(e / 36);
        }
        if (blocks.size() > 20) {
            std::nth_element(blocks.begin(), blocks.begin() + blocks.size() / 10, blocks.end());
            grain = clampf(std::sqrt(blocks[blocks.size() / 10]), 0.3f, 12.f);
        }
    }

    // Colour planes at half size, smoothed along the picture's own edges.
    Plane<float> chroma[2];
    if (f.noise > 0) {
        const int hw = (w + 1) / 2, hh = (h + 1) / 2, r = 3 + int(f.noise * 5.f);
        Plane<float> guide(hw, hh);
        for (auto& c : chroma) c = Plane<float>(hw, hh);
        parallel(threads_, hh, 32, [&](int y0, int y1) {
            for (int y = y0; y < y1; ++y) {
                const int a = 2 * y, b = std::min(a + 1, h - 1);
                for (int x = 0; x < hw; ++x) {
                    const int p = 2 * x, q = std::min(p + 1, w - 1);
                    auto pool = [&](const int16_t* m, const int16_t* n) { return 0.25f * inv * (float(m[p]) + m[q] + n[p] + n[q]); };
                    const float R = pool(result_[0].row(a), result_[0].row(b)), B = pool(result_[2].row(a), result_[2].row(b));
                    const float Y = 0.299f * R + 0.587f * pool(result_[1].row(a), result_[1].row(b)) + 0.114f * B;
                    guide.row(y)[x] = Y;
                    chroma[0].row(y)[x] = R - Y;
                    chroma[1].row(y)[x] = B - Y;
                }
            }
        });
        Plane<float> mg(hw, hh), vg(hw, hh);
        const size_t n = guide.size();
        for (size_t i = 0; i < n; ++i) { mg.d[i] = guide.d[i]; vg.d[i] = guide.d[i] * guide.d[i]; }
        boxBlur(mg, r, threads_);
        boxBlur(vg, r, threads_);
        const float eps = 6.f + 30.f * grain * f.noise;
        for (auto& c : chroma) {
            Plane<float> mc(hw, hh), mgc(hw, hh);
            for (size_t i = 0; i < n; ++i) { mc.d[i] = c.d[i]; mgc.d[i] = c.d[i] * guide.d[i]; }
            boxBlur(mc, r, threads_);
            boxBlur(mgc, r, threads_);
            for (size_t i = 0; i < n; ++i) {
                const float a = (mgc.d[i] - mg.d[i] * mc.d[i]) / (vg.d[i] - mg.d[i] * mg.d[i] + eps);
                mgc.d[i] = a;
                mc.d[i] -= a * mg.d[i];
            }
            boxBlur(mgc, r, threads_);
            boxBlur(mc, r, threads_);
            // Strong colour edges that luminance cannot explain stay as they are.
            const float keep = 10.f + 6.f * grain;
            for (size_t i = 0; i < n; ++i) {
                const float smooth = mgc.d[i] * guide.d[i] + mc.d[i], d = std::fabs(c.d[i] - smooth);
                const float t = std::min(1.f, 2.f * f.noise) * clampf(2.f - d / keep, 0.f, 1.f);
                c.d[i] = c.d[i] + t * (smooth - c.d[i]);
            }
        }
    }

    if (f.clarity > 0) {  // local contrast works on a quarter-size copy; the blur is wide anyway
        Plane<float> half;
        downf(luma, half, threads_);
        downf(half, wide, threads_);
        const int r = std::max(3, std::min(wide.w, wide.h) / 60);
        boxBlur(wide, r, threads_);
        boxBlur(wide, r, threads_);
    }
    const float floor = 0.6f + 1.1f * grain;                  // ripples below this are grain, not detail
    const float coring = 1.4f * grain, saturation = 1.f + (f.colour > 0 ? 0.6f : 1.f) * f.colour;
    parallel(threads_, h, 32, [&](int y0, int y1) {
        std::vector<float> v(w + 4), add(w);
        for (int y = y0; y < y1; ++y) {
            const int16_t *r = result_[0].row(y), *b = result_[2].row(y);
            const float* l = luma.row(y);
            std::fill(add.begin(), add.end(), 0.f);
            if (f.sharpness > 0 || f.noise > 0) {
                const float *a = luma.row(std::max(0, y - 2)), *b1 = luma.row(std::max(0, y - 1)),
                            *c = luma.row(std::min(h - 1, y + 1)), *d = luma.row(std::min(h - 1, y + 2));
                float* p = v.data() + 2;
                for (int x = 0; x < w; ++x) p[x] = (a[x] + d[x] + 4 * (b1[x] + c[x]) + 6 * l[x]) * (1.f / 16.f);
                p[-1] = p[-2] = p[0];
                p[w] = p[w + 1] = p[w - 1];
                for (int x = 0; x < w; ++x) {
                    const float blur = (p[x - 2] + p[x + 2] + 4 * (p[x - 1] + p[x + 1]) + 6 * p[x]) * (1.f / 16.f);
                    const float e = l[x] - blur, m = std::fabs(e);
                    // Leave grain alone and hold back on strong edges, which would ring.
                    const float gate = m * m / (m * m + floor * floor), limit = 1.f / (1.f + m * 0.03f);
                    add[x] = 1.8f * f.sharpness * e * gate * limit;
                    add[x] -= 0.85f * f.noise * e * (coring * coring) / (e * e + coring * coring);
                }
            }
            if (f.clarity > 0) {
                const float sy = std::min(y * 0.25f, wide.h - 1.f);
                const int iy = std::min(int(sy), wide.h - 2);
                const float fy = sy - iy;
                const float *a = wide.row(iy), *c = wide.row(iy + 1);
                for (int x = 0; x < w; ++x) {
                    const int ix = std::min(x >> 2, wide.w - 2);
                    const float fx = std::min(x * 0.25f - ix, 1.f);
                    const float m = (a[ix] * (1 - fx) + a[ix + 1] * fx) * (1 - fy) + (c[ix] * (1 - fx) + c[ix + 1] * fx) * fy;
                    const float mid = 1.f - std::fabs(l[x] - 127.5f) / 127.5f;
                    const float e = l[x] - m;
                    add[x] += 0.55f * f.clarity * e / (1.f + std::fabs(e) * 0.02f) * (0.35f + 0.65f * mid);
                }
            }
            const float cy = std::min(y * 0.5f, chroma[0].h - 1.f);
            const int cyi = std::max(0, std::min(int(cy), chroma[0].h - 2));
            const float cyf = cy - cyi;
            for (int x = 0; x < w; ++x) {
                float dr = r[x] * inv - l[x], db = b[x] * inv - l[x];
                if (f.noise > 0) {
                    const int ix = std::min(x >> 1, chroma[0].w - 2);
                    const float fx = std::min(x * 0.5f - ix, 1.f);
                    auto at = [&](const Plane<float>& c) {
                        const float *p = c.row(cyi) + ix, *q = c.row(cyi + 1) + ix;
                        return (p[0] * (1 - fx) + p[1] * fx) * (1 - cyf) + (q[0] * (1 - fx) + q[1] * fx) * cyf;
                    };
                    dr = at(chroma[0]);
                    db = at(chroma[1]);
                }
                const float dg = -(0.299f * dr + 0.114f * db) * (1.f / 0.587f);
                const float t = tone[clampi(int(l[x] * (1024.f / 255.f)), 0, 1024)];
                const float Y = (l[x] + add[x]) * t, c = t * saturation;
                uint8_t* o = place.at(rgba, x, y);
                o[0] = uint8_t(clampf(Y + dr * c + 0.5f, 0.f, 255.f));
                o[1] = uint8_t(clampf(Y + dg * c + 0.5f, 0.f, 255.f));
                o[2] = uint8_t(clampf(Y + db * c + 0.5f, 0.f, 255.f));
                o[3] = 255;
            }
        }
    });
}

void Stacker::renderFrame(int index, const uint8_t* rgba, int w, int h, size_t stride,
                          uint8_t* out, size_t outStride, int rotation) const {
    if (!isUsed(index) || w != fullW_ || h != fullH_) return;
    const Placement place{crop_.w, crop_.h, rotation, outStride};
    const auto g = gain_[index];
    resample(toFrame_[index], crop_, rgba, w, h, stride, threads_, [&](int y, int x, Vec4 v) {
        uint8_t* o = place.at(out, x, y);
        for (int c = 0; c < 3; ++c) o[c] = uint8_t(clampf(v[c] * g[c] + 0.5f, 0.f, 255.f));
        o[3] = 255;
    });
}

void Stacker::renderDepth(uint8_t* rgba, size_t stride, int rotation) const {
    if (depth_.empty()) return;
    // Output is the size of the depth map: half the picture in each direction.
    const Placement place{depth_.w, depth_.h, rotation, stride};
    static const float stops[6][3] = {{252, 236, 164}, {250, 164, 84}, {226, 84, 92},
                                      {142, 50, 126}, {66, 34, 110}, {14, 12, 34}};
    const float norm = n_ > 1 ? 5.f / (n_ - 1) : 0.f;
    parallel(threads_, depth_.h, 32, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y) {
            const float* d = depth_.row(y);
            for (int x = 0; x < depth_.w; ++x) {
                const float t = clampf(d[x] * norm, 0.f, 4.9999f);
                const int i = int(t);
                const float f = t - i;
                uint8_t* o = place.at(rgba, x, y);
                for (int c = 0; c < 3; ++c) o[c] = uint8_t(stops[i][c] * (1 - f) + stops[i + 1][c] * f + 0.5f);
                o[3] = 255;
            }
        }
    });
}

}  // namespace fstack
