// Small image-processing toolkit shared by the stacking engine and the photo editor.
#pragma once

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <memory>
#include <thread>
#include <type_traits>
#include <vector>

namespace fstack {

template <class T>
struct Plane {
    int w = 0, h = 0;
    std::unique_ptr<T[]> d;
    Plane() = default;
    Plane(int w_, int h_) : w(w_), h(h_), d(new T[size_t(w_) * h_]) {}
    T* row(int y) { return d.get() + size_t(y) * w; }
    const T* row(int y) const { return d.get() + size_t(y) * w; }
    size_t size() const { return size_t(w) * h; }
    void fill(T v) { for (size_t i = 0, n = size(); i < n; ++i) d[i] = v; }
    void reset() { w = h = 0; d.reset(); }
    bool empty() const { return !d; }
};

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

inline int defaultThreads() { return clampi(int(std::thread::hardware_concurrency()), 1, 8); }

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

// Box blur with replicated borders, done in place; two calls approximate a Gaussian.
inline void boxBlur(Plane<float>& p, int r, int threads) {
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
inline const Kernel& kernel() { static const Kernel k; return k; }

typedef float Vec4 __attribute__((vector_size(16)));
typedef uint8_t Byte4 __attribute__((vector_size(4)));

inline Vec4 loadPixel(const uint8_t* p) {
    Byte4 b;
    std::memcpy(&b, p, 4);
    return __builtin_convertvector(b, Vec4);
}

}  // namespace fstack
