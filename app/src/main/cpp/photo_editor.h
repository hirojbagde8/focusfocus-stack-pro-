// Photo editing: light, colour, detail, depth-based background, filters, healing, crop and straighten.
#pragma once

#include <cstddef>
#include <cstdint>

namespace fstack {

struct Picture {  // RGBA, 8 bits per channel
    uint8_t* px = nullptr;
    int w = 0, h = 0;
    size_t stride = 0;
};

// Every setting runs from -1 to 1 (or 0 to 1) and leaves the picture alone at zero.
// The order is shared with EditorEngine.kt, which passes the settings as one array of floats.
struct Adjustments {
    float exposure, contrast, highlights, shadows, whites, blacks;
    float warmth, tint, saturation, vibrance;
    float sharpness, texture, clarity, dehaze, noise;
    float vignette, fade, mono;
    float shadowTint[3], highlightTint[3];
    float farLight, farBlur, farColour, farStart;     // applied beyond farStart (0..1) in the depth map
    float mixer[24];                                  // hue, saturation and lightness for eight colour families
    float frame[6];                                   // picture (0..1) -> cropped picture (0..1), for the vignette
    float showFar;                                    // tints the background area, as a guide
};
constexpr int kAdjustmentCount = sizeof(Adjustments) / sizeof(float);

// Applies the adjustments from src to dst, which have the same size. depth may be empty.
// scale is the size of src compared with the full picture, so previews look like the final result.
void adjust(const Picture& src, const Picture& depth, const Adjustments& a, float scale, const Picture& dst, int threads = 0);

// Suggests exposure, contrast, highlights, shadows, whites, blacks, warmth, tint and vibrance.
void suggest(const Picture& src, float out[9], int threads = 0);

// Healing: finds the best nearby patch for a spot, then blends it in without a visible seam.
// Positions are shares of the width and height, the radius is a share of the shorter side.
void findPatch(const Picture& p, float x, float y, float radius, float& fromX, float& fromY);
void heal(const Picture& p, float x, float y, float radius, float fromX, float fromY);

// Resamples src into dst with Lanczos-3. m maps dst pixels to src pixels: sx = m0 x + m1 y + m2, sy = m3 x + m4 y + m5.
void transform(const Picture& src, const Picture& dst, const double m[6], int threads = 0);

}  // namespace fstack
