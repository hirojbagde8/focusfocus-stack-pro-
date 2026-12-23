#include <android/bitmap.h>
#include <jni.h>

#include <cstring>
#include <new>
#include <vector>

#include "focus_stacker.h"
#include "photo_editor.h"
#include "preview_analysis.h"

using fstack::Stacker;

namespace {

class LockedBitmap {
public:
    LockedBitmap(JNIEnv* env, jobject bitmap) : env_(env), bitmap_(bitmap) {
        if (!bitmap || AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
        if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return;
        void* p = nullptr;
        if (AndroidBitmap_lockPixels(env, bitmap, &p) == ANDROID_BITMAP_RESULT_SUCCESS) pixels = static_cast<uint8_t*>(p);
    }
    ~LockedBitmap() { if (pixels) AndroidBitmap_unlockPixels(env_, bitmap_); }
    LockedBitmap(const LockedBitmap&) = delete;
    LockedBitmap& operator=(const LockedBitmap&) = delete;

    AndroidBitmapInfo info{};
    uint8_t* pixels = nullptr;

private:
    JNIEnv* env_;
    jobject bitmap_;
};

void raise(JNIEnv* env, const char* type, const char* message) {
    if (jclass c = env->FindClass(type)) env->ThrowNew(c, message);
}

// Runs native work, turning failures into Java exceptions.
template <class F>
void guarded(JNIEnv* env, F&& f) {
    try { f(); }
    catch (const std::bad_alloc&) { raise(env, "java/lang/OutOfMemoryError", "Not enough memory for this stack"); }
    catch (const std::exception& e) { raise(env, "java/lang/IllegalStateException", e.what()); }
}

bool usable(JNIEnv* env, const LockedBitmap& b) {
    if (b.pixels) return true;
    raise(env, "java/lang/IllegalArgumentException", "Bitmap must be a software ARGB_8888 bitmap");
    return false;
}

inline Stacker* stacker(jlong h) { return reinterpret_cast<Stacker*>(h); }

}  // namespace

#define NATIVE(ret, name) extern "C" JNIEXPORT ret JNICALL Java_io_github_hirojbagde8_focusstackpro_stack_NativeStacker_##name

NATIVE(jlong, create)(JNIEnv* env, jclass, jint frames, jint width, jint height, jint method, jint radius,
                      jint smoothing, jboolean align, jint anchor, jboolean matchExposure) {
    Stacker* s = nullptr;
    guarded(env, [&] {
        fstack::Options o;
        o.method = static_cast<fstack::Method>(method);
        o.radius = radius;
        o.smoothing = smoothing;
        o.align = align;
        o.anchor = anchor;
        o.matchExposure = matchExposure;
        s = new Stacker(o, frames, width, height);
    });
    return reinterpret_cast<jlong>(s);
}

NATIVE(void, destroy)(JNIEnv*, jclass, jlong handle) { delete stacker(handle); }

NATIVE(jboolean, addAlignmentFrame)(JNIEnv* env, jclass, jlong handle, jobject bitmap) {
    LockedBitmap b(env, bitmap);
    if (!usable(env, b)) return JNI_FALSE;
    bool ok = false;
    guarded(env, [&] {
        ok = stacker(handle)->addAlignmentFrame(b.pixels, int(b.info.width), int(b.info.height), b.info.stride);
    });
    return ok ? JNI_TRUE : JNI_FALSE;
}

NATIVE(void, finishAlignment)(JNIEnv* env, jclass, jlong handle) {
    guarded(env, [&] { stacker(handle)->finishAlignment(); });
}

NATIVE(void, addFrame)(JNIEnv* env, jclass, jlong handle, jint pass, jint index, jobject bitmap) {
    LockedBitmap b(env, bitmap);
    if (!usable(env, b)) return;
    guarded(env, [&] {
        stacker(handle)->addFrame(pass, index, b.pixels, int(b.info.width), int(b.info.height), b.info.stride);
    });
}

NATIVE(void, finishPass)(JNIEnv* env, jclass, jlong handle, jint pass) {
    guarded(env, [&] { stacker(handle)->finishPass(pass); });
}

NATIVE(jint, outputWidth)(JNIEnv*, jclass, jlong handle) { return stacker(handle)->outputWidth(); }
NATIVE(jint, outputHeight)(JNIEnv*, jclass, jlong handle) { return stacker(handle)->outputHeight(); }

NATIVE(void, render)(JNIEnv* env, jclass, jlong handle, jobject bitmap, jint rotation, jfloat light,
                     jfloat sharpness, jfloat clarity, jfloat colour, jfloat noise) {
    LockedBitmap b(env, bitmap);
    if (!usable(env, b)) return;
    const Stacker* s = stacker(handle);
    const bool turned = rotation % 180 != 0;
    if (int(b.info.width) != (turned ? s->outputHeight() : s->outputWidth()) ||
        int(b.info.height) != (turned ? s->outputWidth() : s->outputHeight())) {
        raise(env, "java/lang/IllegalArgumentException", "Output bitmap has the wrong size");
        return;
    }
    guarded(env, [&] { s->render(b.pixels, b.info.stride, rotation, {light, sharpness, clarity, colour, noise}); });
}

NATIVE(jboolean, isUsed)(JNIEnv*, jclass, jlong handle, jint index) { return stacker(handle)->isUsed(index) ? JNI_TRUE : JNI_FALSE; }
NATIVE(jint, sharpestFrame)(JNIEnv*, jclass, jlong handle) { return stacker(handle)->sharpestFrame(); }

NATIVE(void, renderDepth)(JNIEnv* env, jclass, jlong handle, jobject bitmap, jint rotation, jboolean grey) {
    LockedBitmap b(env, bitmap);
    if (!usable(env, b)) return;
    const Stacker* s = stacker(handle);
    const bool turned = rotation % 180 != 0;
    if (int(b.info.width) != (turned ? s->outputHeight() : s->outputWidth()) / 2 ||
        int(b.info.height) != (turned ? s->outputWidth() : s->outputHeight()) / 2) {
        raise(env, "java/lang/IllegalArgumentException", "Depth bitmap has the wrong size");
        return;
    }
    guarded(env, [&] {
        if (grey) s->renderDepthGrey(b.pixels, b.info.stride, rotation);
        else s->renderDepth(b.pixels, b.info.stride, rotation);
    });
}

// ---------------------------------------------------------------- repair brush

NATIVE(void, loadBrush)(JNIEnv* env, jclass, jlong handle, jint index, jobject frame) {
    LockedBitmap f(env, frame);
    if (!usable(env, f)) return;
    guarded(env, [&] { stacker(handle)->loadBrush(index, f.pixels, int(f.info.width), int(f.info.height), f.info.stride); });
}

NATIVE(void, paint)(JNIEnv* env, jclass, jlong handle, jfloatArray points, jfloat radius, jint rotation) {
    const jsize n = env->GetArrayLength(points);
    std::vector<float> xy(n);
    env->GetFloatArrayRegion(points, 0, n, xy.data());
    guarded(env, [&] { stacker(handle)->paint(xy.data(), n / 2, radius, rotation); });
}

NATIVE(jboolean, undoPaint)(JNIEnv*, jclass, jlong handle) { return stacker(handle)->undoPaint() ? JNI_TRUE : JNI_FALSE; }

NATIVE(void, renderFrame)(JNIEnv* env, jclass, jlong handle, jint index, jobject frame, jobject out, jint rotation) {
    LockedBitmap f(env, frame), o(env, out);
    if (!usable(env, f) || !usable(env, o)) return;
    const Stacker* s = stacker(handle);
    const bool turned = rotation % 180 != 0;
    if (int(o.info.width) != (turned ? s->outputHeight() : s->outputWidth()) ||
        int(o.info.height) != (turned ? s->outputWidth() : s->outputHeight())) {
        raise(env, "java/lang/IllegalArgumentException", "Output bitmap has the wrong size");
        return;
    }
    guarded(env, [&] {
        s->renderFrame(index, f.pixels, int(f.info.width), int(f.info.height), f.info.stride,
                       o.pixels, o.info.stride, rotation);
    });
}

NATIVE(void, analysePreview)(JNIEnv* env, jclass, jobject luma, jint width, jint height, jint stride, jint rotation,
                             jboolean mirror, jint threshold, jint colour, jboolean zebra, jobject overlay, jintArray histogram,
                             jfloatArray tiles) {
    const auto* y = static_cast<const uint8_t*>(env->GetDirectBufferAddress(luma));
    const jlong capacity = env->GetDirectBufferCapacity(luma);
    if (!y || width < 8 || height < 8 || stride < width || width > 4096) return;
    if (capacity >= 0 && capacity < jlong(stride) * (height - 1) + width) return;
    LockedBitmap b(env, overlay);
    const bool turned = rotation % 180 != 0;
    const bool draw = b.pixels && int(b.info.width) == (turned ? height : width) &&
                      int(b.info.height) == (turned ? width : height);
    int32_t bins[fstack::kHistogramBins];
    float sharp[fstack::kTilesX * fstack::kTilesY];
    fstack::analysePreview(y, width, height, size_t(stride), rotation, mirror, threshold, uint32_t(colour), zebra,
                           draw ? reinterpret_cast<uint32_t*>(b.pixels) : nullptr, b.info.stride / 4, bins, sharp);
    env->SetIntArrayRegion(histogram, 0, fstack::kHistogramBins, bins);
    env->SetFloatArrayRegion(tiles, 0, fstack::kTilesX * fstack::kTilesY, sharp);
}

// Packs a camera frame (any chroma layout) into NV21, the layout Android's JPEG encoder takes.
NATIVE(jboolean, toNv21)(JNIEnv* env, jclass, jobject yb, jint yStride, jobject ub, jobject vb, jint cStride, jint cStep,
                         jint w, jint h, jbyteArray out) {
    const auto* y = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yb));
    const auto* u = static_cast<const uint8_t*>(env->GetDirectBufferAddress(ub));
    const auto* v = static_cast<const uint8_t*>(env->GetDirectBufferAddress(vb));
    const int cw = w / 2, ch = h / 2;
    if (!y || !u || !v || w < 2 || h < 2 || yStride < w || cStep < 1 || cStride < (cw - 1) * cStep + 1) return JNI_FALSE;
    const jlong lastChroma = jlong(cStride) * (ch - 1) + jlong(cStep) * (cw - 1) + 1;
    if (env->GetDirectBufferCapacity(yb) < jlong(yStride) * (h - 1) + w || env->GetDirectBufferCapacity(ub) < lastChroma ||
        env->GetDirectBufferCapacity(vb) < lastChroma || env->GetArrayLength(out) < w * h + 2 * cw * ch) return JNI_FALSE;
    auto* o = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(out, nullptr));
    if (!o) return JNI_FALSE;
    for (int r = 0; r < h; ++r) memcpy(o + size_t(r) * w, y + size_t(r) * yStride, size_t(w));
    uint8_t* c = o + size_t(w) * h;
    for (int r = 0; r < ch; ++r) {
        const uint8_t *pu = u + size_t(r) * cStride, *pv = v + size_t(r) * cStride;
        for (int x = 0; x < cw; ++x) {
            *c++ = pv[size_t(x) * cStep];
            *c++ = pu[size_t(x) * cStep];
        }
    }
    env->ReleasePrimitiveArrayCritical(out, o, 0);
    return JNI_TRUE;
}

// ---------------------------------------------------------------- photo editor

#define EDITOR(ret, name) extern "C" JNIEXPORT ret JNICALL Java_io_github_hirojbagde8_focusstackpro_edit_NativeEditor_##name

namespace {
fstack::Picture picture(const LockedBitmap& b) { return {b.pixels, int(b.info.width), int(b.info.height), b.info.stride}; }
}

EDITOR(jint, adjustmentCount)(JNIEnv*, jclass) { return fstack::kAdjustmentCount; }

EDITOR(void, adjust)(JNIEnv* env, jclass, jobject src, jobject depth, jfloatArray settings, jfloat scale, jobject dst) {
    LockedBitmap s(env, src), d(env, depth), o(env, dst);
    if (!usable(env, s) || !usable(env, o)) return;
    if (s.info.width != o.info.width || s.info.height != o.info.height || env->GetArrayLength(settings) != fstack::kAdjustmentCount) {
        raise(env, "java/lang/IllegalArgumentException", "Sizes do not match");
        return;
    }
    fstack::Adjustments a;
    env->GetFloatArrayRegion(settings, 0, fstack::kAdjustmentCount, reinterpret_cast<jfloat*>(&a));
    guarded(env, [&] { fstack::adjust(picture(s), d.pixels ? picture(d) : fstack::Picture{}, a, scale, picture(o)); });
}

EDITOR(jfloatArray, suggest)(JNIEnv* env, jclass, jobject src) {
    LockedBitmap s(env, src);
    if (!usable(env, s)) return nullptr;
    float out[9] = {};
    guarded(env, [&] { fstack::suggest(picture(s), out); });
    jfloatArray result = env->NewFloatArray(9);
    if (result) env->SetFloatArrayRegion(result, 0, 9, out);
    return result;
}

EDITOR(jfloatArray, findPatch)(JNIEnv* env, jclass, jobject src, jfloat x, jfloat y, jfloat radius) {
    LockedBitmap s(env, src);
    if (!usable(env, s)) return nullptr;
    float from[2] = {x, y};
    guarded(env, [&] { fstack::findPatch(picture(s), x, y, radius, from[0], from[1]); });
    jfloatArray result = env->NewFloatArray(2);
    if (result) env->SetFloatArrayRegion(result, 0, 2, from);
    return result;
}

EDITOR(void, heal)(JNIEnv* env, jclass, jobject bitmap, jfloat x, jfloat y, jfloat radius, jfloat fromX, jfloat fromY) {
    LockedBitmap b(env, bitmap);
    if (!usable(env, b)) return;
    guarded(env, [&] { fstack::heal(picture(b), x, y, radius, fromX, fromY); });
}

EDITOR(void, transform)(JNIEnv* env, jclass, jobject src, jobject dst, jdoubleArray matrix) {
    LockedBitmap s(env, src), o(env, dst);
    if (!usable(env, s) || !usable(env, o) || env->GetArrayLength(matrix) != 6) return;
    double m[6];
    env->GetDoubleArrayRegion(matrix, 0, 6, m);
    guarded(env, [&] { fstack::transform(picture(s), picture(o), m); });
}
