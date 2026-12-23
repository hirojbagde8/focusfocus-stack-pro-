// Focus Stack Pro - on-device focus stacking engine.
// Plain C++17 with no Android or third-party dependencies, so it can be tested on a desktop.
#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <vector>

#include "image_ops.h"

namespace fstack {

enum class Method : int {
    Detail = 0,    // multi-scale fusion steered by the depth map: finest detail, clean background
    DepthMap = 1,  // each pixel comes from the frame the depth map points at: most natural colour
    Pyramid = 2,   // pure multi-scale fusion: hair, bristles and crossing edges
};

struct Options {
    Method method = Method::Detail;
    int radius = 4;      // 1..16, size of the neighbourhood used to judge sharpness
    int smoothing = 2;   // 0..10, smoothness of the depth map
    bool align = true;
    int anchor = -1;     // frame the others are lined up with; -1 picks the one that needs least cropping
    bool matchExposure = true;
    int threads = 0;     // 0 = pick automatically
};

// Row-major 3x3 homography in resolution-independent coordinates:
// u = (x - width / 2) / (width / 2), v = (y - height / 2) / (width / 2), pixel centres at +0.5.
struct Homography {
    double m[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    void apply(double u, double v, double& ou, double& ov) const {
        const double w = m[6] * u + m[7] * v + m[8];
        ou = (m[0] * u + m[1] * v + m[2]) / w;
        ov = (m[3] * u + m[4] * v + m[5]) / w;
    }
    Homography operator*(const Homography& o) const;
    Homography inverse() const;
};

// How the finished picture is developed. Everything is 0..1 except colour, which is -1..1.
struct Finish {
    float light = 0.f;      // evens out exposure: lifts dull, dark stacks and leaves good ones alone
    float sharpness = 0.f;
    float clarity = 0.f;    // local contrast
    float colour = 0.f;
    float noise = 0.f;      // clean-up of grain and colour blotches
};

struct Rect { int x = 0, y = 0, w = 0, h = 0; };

using Plane3 = std::array<Plane<int16_t>, 3>;

class Stacker {
public:
    Stacker(const Options& options, int frameCount, int fullWidth, int fullHeight);

    // Step 1: call once per frame, in order, with a reduced-size copy (long side about 1500-2200 px).
    // Returns false when the frame does not fit any earlier one, for example because of a big jump.
    bool addAlignmentFrame(const uint8_t* rgba, int w, int h, size_t stride);
    void finishAlignment();

    // Step 2: for each pass, feed every full-size frame in order, then call finishPass().
    int passCount() const { return 2; }
    void addFrame(int pass, int index, const uint8_t* rgba, int w, int h, size_t stride);
    void finishPass(int pass);

    // Step 3: results. rotation is 0, 90, 180 or 270 degrees clockwise.
    int outputWidth() const { return crop_.w; }
    int outputHeight() const { return crop_.h; }
    Rect crop() const { return crop_; }
    int referenceFrame() const { return reference_; }
    // False for frames that did not fit the others and were left out.
    bool isUsed(int index) const { return index >= 0 && index < n_ && used_[index]; }
    // The frame that holds more in-focus detail than any other.
    int sharpestFrame() const { return sharpest_; }
    void render(uint8_t* rgba, size_t stride, int rotation, const Finish& finish) const;
    void renderDepth(uint8_t* rgba, size_t stride, int rotation) const;
    // The depth map as plain grey: 0 is the nearest frame, 255 the farthest.
    void renderDepthGrey(uint8_t* rgba, size_t stride, int rotation) const;
    // One original frame, aligned and cropped like the result, for before/after comparison.
    void renderFrame(int index, const uint8_t* rgba, int w, int h, size_t stride,
                     uint8_t* out, size_t outStride, int rotation) const;

    // Repair by hand: copies parts of one original frame into the result along a brush stroke.
    void loadBrush(int index, const uint8_t* rgba, int w, int h, size_t stride);
    int brushFrame() const { return brushFrame_; }
    // xy holds count points in the upright picture (0..1); radius is a share of its shorter side.
    void paint(const float* xy, int count, float radius, int rotation);
    bool undoPaint();
    int paintCount() const { return int(undo_.size()); }

    const std::vector<Homography>& transforms() const { return toFrame_; }

private:
    struct AlignLevel { Plane<float> img; };
    // Frames that fit together. The largest group becomes the stack.
    struct Group {
        std::vector<AlignLevel> levels;   // latest member, which the next frame is matched to
        std::vector<uint8_t> rgb;
        Homography toLatest;              // first member -> latest member
        std::array<float, 3> gain{1.f, 1.f, 1.f};
        int count = 0, latest = 0;
    };
    struct Level {
        int w = 0, h = 0;
        Plane3 cur;            // Gaussian, then Laplacian, of the frame being added
        Plane3 fused;          // running weighted mean of Laplacian coefficients
        Plane<float> weight;   // running sum of weights
        float noise = 0;
    };

    struct Patch { Rect area; std::array<std::vector<int16_t>, 3> pixels; };

    void computeCrop();
    void analyseFrame(int index, const uint8_t* rgba, int w, int h, size_t stride);
    void finishDepth();
    void fuseDepthFrame(int index, const uint8_t* rgba, int w, int h, size_t stride);
    void fusePyramidFrame(int index, const uint8_t* rgba, int w, int h, size_t stride);
    void collapsePyramid();
    void warpColour(int index, const uint8_t* rgba, int w, int h, size_t stride, Plane3& out) const;
    void warpLuma(int index, const uint8_t* rgba, int w, int h, size_t stride, Plane<int16_t>& out) const;

    Options opt_;
    int n_, fullW_, fullH_, threads_;
    int reference_ = 0;
    Rect crop_;

    // Alignment state
    std::vector<Group> groups_;
    std::vector<int> groupOf_;
    std::vector<Homography> chain_;               // first frame of its group -> frame i
    std::vector<std::array<float, 3>> chainGain_;
    std::vector<Homography> toFrame_;             // reference -> frame i
    std::vector<std::array<float, 3>> gain_;
    std::vector<char> used_;
    int usedCount_ = 0, sharpest_ = 0;

    // Depth state, all at half resolution
    Plane<float> best_, before_, after_, last_, sum_;
    Plane<int16_t> bestIndex_;
    Plane<uint8_t> guide_;
    Plane<float> depth_, confidence_;
    Plane<int16_t> luma_;
    int analysed_ = 0, lastAnalysed_ = -1;

    // Fusion state
    std::vector<Level> levels_;
    Plane3 result_;                                // fixed point, 64 units per 8-bit step
    Plane<float> resultWeight_;
    Plane3 brush_;
    int brushFrame_ = -1;
    std::vector<Patch> undo_;
};

}  // namespace fstack
