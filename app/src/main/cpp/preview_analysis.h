// Live viewfinder analysis: focus peaking, brightness histogram and per-tile sharpness.
#pragma once
#include <cstddef>
#include <cstdint>

namespace fstack {

constexpr int kHistogramBins = 64;
constexpr int kTilesX = 12;
constexpr int kTilesY = 9;

// y: luminance plane in sensor orientation. overlay (may be null) is RGBA and already rotated, so it
// is height x width for 90 and 270 degrees. zebra adds stripes where the picture burns out to white. tiles are kTilesX * kTilesY values in sensor orientation.
void analysePreview(const uint8_t* y, int w, int h, size_t stride, int rotation, bool mirror, int threshold,
                    uint32_t colour, bool zebra, uint32_t* overlay, size_t overlayStridePx, int32_t* histogram, float* tiles);

}  // namespace fstack
