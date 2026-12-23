#include <android/bitmap.h>
#include <jni.h>

#include <new>

#include "focus_stacker.h"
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
                      jint smoothing, jboolean align, jboolean matchExposure) {
    Stacker* s = nullptr;
    guarded(env, [&] {
        fstack::Options o;
        o.method = static_cast<fstack::Method>(method);
        o.radius = radius;
        o.smoothing = smoothing;
        o.align = align;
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

NATIVE(void, render)(JNIEnv* env, jclass, jlong handle, jobject bitmap, jint rotation, jfloat sharpness, jfloat clarity) {
    LockedBitmap b(env, bitmap);
    if (!usable(env, b)) return;
    const Stacker* s = stacker(handle);
    const bool turned = rotation % 180 != 0;
    if (int(b.info.width) != (turned ? s->outputHeight() : s->outputWidth()) ||
        int(b.info.height) != (turned ? s->outputWidth() : s->outputHeight())) {
        raise(env, "java/lang/IllegalArgumentException", "Output bitmap has the wrong size");
        return;
    }
    guarded(env, [&] { s->render(b.pixels, b.info.stride, rotation, sharpness, clarity); });
}

NATIVE(void, renderDepth)(JNIEnv* env, jclass, jlong handle, jobject bitmap, jint rotation) {
    LockedBitmap b(env, bitmap);
    if (!usable(env, b)) return;
    const Stacker* s = stacker(handle);
    const bool turned = rotation % 180 != 0;
    if (int(b.info.width) != (turned ? s->outputHeight() : s->outputWidth()) / 2 ||
        int(b.info.height) != (turned ? s->outputWidth() : s->outputHeight()) / 2) {
        raise(env, "java/lang/IllegalArgumentException", "Depth bitmap has the wrong size");
        return;
    }
    guarded(env, [&] { s->renderDepth(b.pixels, b.info.stride, rotation); });
}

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
                             jboolean mirror, jint threshold, jint colour, jobject overlay, jintArray histogram,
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
    fstack::analysePreview(y, width, height, size_t(stride), rotation, mirror, threshold, uint32_t(colour),
                           draw ? reinterpret_cast<uint32_t*>(b.pixels) : nullptr, b.info.stride / 4, bins, sharp);
    env->SetIntArrayRegion(histogram, 0, fstack::kHistogramBins, bins);
    env->SetFloatArrayRegion(tiles, 0, fstack::kTilesX * fstack::kTilesY, sharp);
}
