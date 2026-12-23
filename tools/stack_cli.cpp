// Desktop runner for the stacking engine, used by the tests. Reads and writes binary PPM files.
// stack_cli method radius smoothing align sharpness out.ppm depth.ppm transforms.txt frame0.ppm frame1.ppm ...
#include "../app/src/main/cpp/focus_stacker.h"

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <string>

struct Image { int w = 0, h = 0; std::vector<uint8_t> rgba; };

static Image load(const char* path) {
    Image im;
    FILE* f = fopen(path, "rb");
    if (!f || fscanf(f, "P6 %d %d 255", &im.w, &im.h) != 2) { fprintf(stderr, "cannot read %s\n", path); exit(1); }
    fgetc(f);
    std::vector<uint8_t> rgb(size_t(im.w) * im.h * 3);
    if (fread(rgb.data(), 1, rgb.size(), f) != rgb.size()) exit(1);
    fclose(f);
    im.rgba.resize(size_t(im.w) * im.h * 4);
    for (size_t i = 0; i < size_t(im.w) * im.h; ++i) {
        for (int c = 0; c < 3; ++c) im.rgba[4 * i + c] = rgb[3 * i + c];
        im.rgba[4 * i + 3] = 255;
    }
    return im;
}

static void save(const char* path, const std::vector<uint8_t>& rgba, int w, int h) {
    FILE* f = fopen(path, "wb");
    fprintf(f, "P6 %d %d 255\n", w, h);
    std::vector<uint8_t> rgb(size_t(w) * h * 3);
    for (size_t i = 0; i < size_t(w) * h; ++i) for (int c = 0; c < 3; ++c) rgb[3 * i + c] = rgba[4 * i + c];
    fwrite(rgb.data(), 1, rgb.size(), f);
    fclose(f);
}

static Image shrink(const Image& s, int k) {
    Image d;
    d.w = s.w / k; d.h = s.h / k;
    d.rgba.resize(size_t(d.w) * d.h * 4);
    for (int y = 0; y < d.h; ++y) for (int x = 0; x < d.w; ++x) for (int c = 0; c < 4; ++c) {
        int v = 0;
        for (int j = 0; j < k; ++j) for (int i = 0; i < k; ++i) v += s.rgba[(size_t(y * k + j) * s.w + x * k + i) * 4 + c];
        d.rgba[(size_t(y) * d.w + x) * 4 + c] = uint8_t((v + k * k / 2) / (k * k));
    }
    return d;
}

int main(int argc, char** argv) {
    if (argc < 10) { fprintf(stderr, "usage: see source\n"); return 2; }
    fstack::Options o;
    o.method = fstack::Method(atoi(argv[1]));
    o.radius = atoi(argv[2]);
    o.smoothing = atoi(argv[3]);
    o.align = o.matchExposure = atoi(argv[4]) != 0;
    // One number is sharpness; "light:sharpness:clarity:colour:noise" sets everything.
    fstack::Finish finish;
    if (sscanf(argv[5], "%f:%f:%f:%f:%f", &finish.light, &finish.sharpness, &finish.clarity, &finish.colour, &finish.noise) != 5)
        finish = {0.f, float(atof(argv[5])), 0.f, 0.f, 0.f};
    const int first = 9, n = argc - first;
    using clk = std::chrono::steady_clock;
    auto ms = [](clk::duration d) { return (long)std::chrono::duration_cast<std::chrono::milliseconds>(d).count(); };
    Image im = load(argv[first]);
    fstack::Stacker st(o, n, im.w, im.h);
    clk::duration ta{}, tp[2]{};
    for (int i = 0; i < n; ++i) {
        Image s = load(argv[first + i]);
        int k = 1;
        while (std::max(s.w, s.h) / k > 2200) k *= 2;
        if (k > 1) s = shrink(s, k);
        auto t = clk::now();
        if (!st.addAlignmentFrame(s.rgba.data(), s.w, s.h, size_t(s.w) * 4)) printf("frame %d not registered\n", i);
        ta += clk::now() - t;
    }
    st.finishAlignment();
    for (int p = 0; p < st.passCount(); ++p) {
        for (int i = 0; i < n; ++i) {
            Image s = load(argv[first + i]);
            auto t = clk::now();
            st.addFrame(p, i, s.rgba.data(), s.w, s.h, size_t(s.w) * 4);
            tp[p] += clk::now() - t;
        }
        auto t = clk::now();
        st.finishPass(p);
        tp[p] += clk::now() - t;
    }
    const auto c = st.crop();
    std::vector<uint8_t> out(size_t(c.w) * c.h * 4);
    st.render(out.data(), size_t(c.w) * 4, 0, finish);
    save(argv[6], out, c.w, c.h);
    std::vector<uint8_t> dep(size_t(c.w / 2) * (c.h / 2) * 4);
    if (getenv("GREY")) st.renderDepthGrey(dep.data(), size_t(c.w / 2) * 4, 0);
    else st.renderDepth(dep.data(), size_t(c.w / 2) * 4, 0);
    save(argv[7], dep, c.w / 2, c.h / 2);
    FILE* f = fopen(argv[8], "w");
    fprintf(f, "%d %d %d %d %d\n", st.referenceFrame(), c.x, c.y, c.w, c.h);
    for (auto& h : st.transforms()) { for (double v : h.m) fprintf(f, "%.12g ", v); fprintf(f, "\n"); }
    fclose(f);
    for (int i = 0; i < n; ++i) if (!st.isUsed(i)) printf("frame %d left out\n", i);
    printf("sharpest %d ref %d crop %d,%d %dx%d of %dx%d | align %ld ms, analyse %ld ms, fuse %ld ms for %d frames\n",
           st.sharpestFrame(), st.referenceFrame(), c.x, c.y, c.w, c.h, im.w, im.h, ms(ta), ms(tp[0]), ms(tp[1]), n);
    return 0;
}
