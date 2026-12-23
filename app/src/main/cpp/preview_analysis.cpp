#include "preview_analysis.h"

#include <algorithm>
#include <cstdlib>
#include <cstring>

namespace fstack {

void analysePreview(const uint8_t* luma, int w, int h, size_t stride, int rotation, bool mirror, int threshold,
                    uint32_t colour, bool zebra, uint32_t* overlay, size_t os, int32_t* histogram, float* tiles) {
    std::memset(histogram, 0, sizeof(int32_t) * kHistogramBins);
    std::fill(tiles, tiles + kTilesX * kTilesY, 0.f);
    const int ow = rotation % 180 == 0 ? w : h, oh = rotation % 180 == 0 ? h : w;
    if (overlay) for (int y = 0; y < oh; ++y) std::memset(overlay + y * os, 0, size_t(ow) * 4);
    int tx[4096];
    for (int x = 0; x < w && x < 4096; ++x) tx[x] = std::min(x * kTilesX / w, kTilesX - 1);
    for (int y = 2; y < h - 2; ++y) {
        const uint8_t* p = luma + y * stride;
        const uint8_t *u = p - stride, *d = p + stride;
        float* row = tiles + std::min(y * kTilesY / h, kTilesY - 1) * kTilesX;
        for (int x = 2; x < w - 2; ++x) {
            ++histogram[p[x] >> 2];
            // Second difference along both axes and both diagonals: strong only on in-focus detail.
            const int cross = 4 * p[x] - p[x - 1] - p[x + 1] - u[x] - d[x];
            const int diag = 4 * p[x] - u[x - 1] - u[x + 1] - d[x - 1] - d[x + 1];
            const int e = std::abs(cross) + (std::abs(diag) >> 1);
            const bool striped = zebra && p[x] >= 250 && ((x + y) & 15) < 6;
            if (e >= 12) row[tx[x]] += float(e) * e;
            const bool sharp = e >= threshold;
            if (overlay && (sharp || striped)) {
                int ox, oy;
                switch (rotation) {
                    case 90: ox = h - 1 - y; oy = x; break;
                    case 180: ox = w - 1 - x; oy = h - 1 - y; break;
                    case 270: ox = y; oy = w - 1 - x; break;
                    default: ox = x; oy = y;
                }
                if (mirror) ox = ow - 1 - ox;
                overlay[size_t(oy) * os + ox] = sharp ? colour : 0xC04040FFu;  // ABGR
            }
        }
    }
}

}  // namespace fstack
