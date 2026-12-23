// Desktop runner for the photo editor, used while tuning it. Reads and writes binary PPM files.
// edit_cli in.ppm out.ppm [depth.ppm|-] [index=value ...] [auto] [heal=x,y,r ...] [turn=degrees]
#include "../app/src/main/cpp/photo_editor.h"

#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

struct Image { int w = 0, h = 0; std::vector<uint8_t> d; fstack::Picture pic() { return {d.data(), w, h, size_t(w) * 4}; } };
static Image load(const char* path) {
    Image im;
    FILE* f = fopen(path, "rb");
    if (!f || fscanf(f, "P6 %d %d 255", &im.w, &im.h) != 2) { fprintf(stderr, "cannot read %s\n", path); exit(1); }
    fgetc(f);
    im.d.assign(size_t(im.w) * im.h * 4, 255);
    std::vector<uint8_t> row(size_t(im.w) * 3);
    for (int y = 0; y < im.h; ++y) {
        if (fread(row.data(), 1, row.size(), f) != row.size()) exit(1);
        for (int x = 0; x < im.w; ++x) memcpy(&im.d[(size_t(y) * im.w + x) * 4], &row[size_t(x) * 3], 3);
    }
    fclose(f);
    return im;
}
int main(int argc, char** argv) {
    Image in = load(argv[1]), depth;
    if (argc > 3 && strcmp(argv[3], "-")) depth = load(argv[3]);
    fstack::Adjustments a{};
    a.farStart = 0.5f; a.frame[0] = a.frame[4] = 1;
    float* v = reinterpret_cast<float*>(&a);
    double turn = 0;
    for (int i = 4; i < argc; ++i) {
        int k; float x, y, r;
        if (sscanf(argv[i], "heal=%f,%f,%f", &x, &y, &r) == 3) { float fx, fy; fstack::findPatch(in.pic(), x, y, r, fx, fy); printf("patch %.3f %.3f\n", fx, fy); fstack::heal(in.pic(), x, y, r, fx, fy); }
        else if (sscanf(argv[i], "turn=%f", &x) == 1) turn = x;
        else if (!strcmp(argv[i], "auto")) {
            float s[9]; fstack::suggest(in.pic(), s);
            a.exposure = s[0]; a.contrast = s[1]; a.highlights = s[2]; a.shadows = s[3]; a.whites = s[4]; a.blacks = s[5]; a.warmth = s[6]; a.tint = s[7]; a.vibrance = s[8];
            for (float q : s) printf("%.2f ", q);
            printf("\n");
        } else if (sscanf(argv[i], "%d=%f", &k, &x) == 2 && k < fstack::kAdjustmentCount) v[k] = x;
    }
    Image out = in;
    const auto t = std::chrono::steady_clock::now();
    fstack::adjust(in.pic(), depth.pic(), a, 1.f, out.pic());
    if (turn != 0) {
        Image flat = out;
        const double c = std::cos(turn * M_PI / 180), s = std::sin(turn * M_PI / 180), cx = in.w / 2.0, cy = in.h / 2.0;
        const double m[6] = {c, s, cx - c * cx - s * cy, -s, c, cy + s * cx - c * cy};
        fstack::transform(flat.pic(), out.pic(), m);
    }
    printf("%ld ms\n", long(std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t).count()));
    FILE* f = fopen(argv[2], "wb");
    fprintf(f, "P6 %d %d 255\n", out.w, out.h);
    for (size_t i = 0; i < size_t(out.w) * out.h; ++i) fwrite(&out.d[i * 4], 1, 3, f);
    fclose(f);
}
