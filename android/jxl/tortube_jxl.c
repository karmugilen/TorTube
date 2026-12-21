/*
 * TorTube Native Progressive JPEG XL JNI Bridge (libtortube_jxl.so)
 *
 * Uses dlopen("libjxl.so") at runtime (already packaged by jxl-coder) to expose:
 *  1. True progressive VarDCT JPEG XL encoding (DC 1:8 + progressive AC + QProgressive AC + center-first groups)
 *  2. True partial-stream progressive JPEG XL decoding via JxlDecoderFlushImage(),
 *     rendering usable DC and intermediate AC passes from incomplete byte prefixes.
 */

#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <dlfcn.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include <jxl/decode.h>
#include <jxl/encode.h>
#include <jxl/color_encoding.h>

#define LOG_TAG "TorTubeJxl"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

/* Function pointer types matching libjxl C ABI (JXL_0) */
typedef uint32_t (*fn_JxlDecoderVersion)(void);
typedef JxlDecoder* (*fn_JxlDecoderCreate)(const JxlMemoryManager*);
typedef void (*fn_JxlDecoderDestroy)(JxlDecoder*);
typedef JxlDecoderStatus (*fn_JxlDecoderSubscribeEvents)(JxlDecoder*, int);
typedef JxlDecoderStatus (*fn_JxlDecoderSetProgressiveDetail)(JxlDecoder*, JxlProgressiveDetail);
typedef JxlDecoderStatus (*fn_JxlDecoderSetInput)(JxlDecoder*, const uint8_t*, size_t);
typedef void (*fn_JxlDecoderCloseInput)(JxlDecoder*);
typedef JxlDecoderStatus (*fn_JxlDecoderProcessInput)(JxlDecoder*);
typedef JxlDecoderStatus (*fn_JxlDecoderGetBasicInfo)(const JxlDecoder*, JxlBasicInfo*);
typedef JxlDecoderStatus (*fn_JxlDecoderImageOutBufferSize)(const JxlDecoder*, const JxlPixelFormat*, size_t*);
typedef JxlDecoderStatus (*fn_JxlDecoderSetImageOutBuffer)(JxlDecoder*, const JxlPixelFormat*, void*, size_t);
typedef JxlDecoderStatus (*fn_JxlDecoderFlushImage)(JxlDecoder*);

typedef JxlEncoder* (*fn_JxlEncoderCreate)(const JxlMemoryManager*);
typedef void (*fn_JxlEncoderDestroy)(JxlEncoder*);
typedef void (*fn_JxlEncoderInitBasicInfo)(JxlBasicInfo*);
typedef JxlEncoderStatus (*fn_JxlEncoderSetBasicInfo)(JxlEncoder*, const JxlBasicInfo*);
typedef void (*fn_JxlColorEncodingSetToSRGB)(JxlColorEncoding*, JXL_BOOL);
typedef JxlEncoderStatus (*fn_JxlEncoderSetColorEncoding)(JxlEncoder*, const JxlColorEncoding*);
typedef JxlEncoderFrameSettings* (*fn_JxlEncoderFrameSettingsCreate)(JxlEncoder*, const JxlEncoderFrameSettings*);
typedef JxlEncoderStatus (*fn_JxlEncoderFrameSettingsSetOption)(JxlEncoderFrameSettings*, JxlEncoderFrameSettingId, int64_t);
typedef float (*fn_JxlEncoderDistanceFromQuality)(float);
typedef JxlEncoderStatus (*fn_JxlEncoderSetFrameDistance)(JxlEncoderFrameSettings*, float);
typedef JxlEncoderStatus (*fn_JxlEncoderAddImageFrame)(const JxlEncoderFrameSettings*, const JxlPixelFormat*, const void*, size_t);
typedef void (*fn_JxlEncoderCloseInput)(JxlEncoder*);
typedef JxlEncoderStatus (*fn_JxlEncoderProcessOutput)(JxlEncoder*, uint8_t**, size_t*);
typedef JxlEncoderStatus (*fn_JxlEncoderUseContainer)(JxlEncoder*, JXL_BOOL);

typedef struct {
    int initialized;
    int available;
    void* handle;

    fn_JxlDecoderVersion DecoderVersion;
    fn_JxlDecoderCreate DecoderCreate;
    fn_JxlDecoderDestroy DecoderDestroy;
    fn_JxlDecoderSubscribeEvents DecoderSubscribeEvents;
    fn_JxlDecoderSetProgressiveDetail DecoderSetProgressiveDetail;
    fn_JxlDecoderSetInput DecoderSetInput;
    fn_JxlDecoderCloseInput DecoderCloseInput;
    fn_JxlDecoderProcessInput DecoderProcessInput;
    fn_JxlDecoderGetBasicInfo DecoderGetBasicInfo;
    fn_JxlDecoderImageOutBufferSize DecoderImageOutBufferSize;
    fn_JxlDecoderSetImageOutBuffer DecoderSetImageOutBuffer;
    fn_JxlDecoderFlushImage DecoderFlushImage;

    fn_JxlEncoderCreate EncoderCreate;
    fn_JxlEncoderDestroy EncoderDestroy;
    fn_JxlEncoderInitBasicInfo EncoderInitBasicInfo;
    fn_JxlEncoderSetBasicInfo EncoderSetBasicInfo;
    fn_JxlColorEncodingSetToSRGB ColorEncodingSetToSRGB;
    fn_JxlEncoderSetColorEncoding EncoderSetColorEncoding;
    fn_JxlEncoderFrameSettingsCreate EncoderFrameSettingsCreate;
    fn_JxlEncoderFrameSettingsSetOption EncoderFrameSettingsSetOption;
    fn_JxlEncoderDistanceFromQuality EncoderDistanceFromQuality;
    fn_JxlEncoderSetFrameDistance EncoderSetFrameDistance;
    fn_JxlEncoderAddImageFrame EncoderAddImageFrame;
    fn_JxlEncoderCloseInput EncoderCloseInput;
    fn_JxlEncoderProcessOutput EncoderProcessOutput;
    fn_JxlEncoderUseContainer EncoderUseContainer;
} JxlApi;

static JxlApi g_jxl = {0};

#define LOAD_SYM(field, name) \
    do { \
        g_jxl.field = (fn_##name)dlsym(g_jxl.handle, #name); \
        if (!g_jxl.field) { \
            LOGW("Missing symbol %s in libjxl.so", #name); \
            return 0; \
        } \
    } while (0)

static int ensure_jxl_loaded(void) {
    if (g_jxl.initialized) return g_jxl.available;
    g_jxl.initialized = 1;
    g_jxl.handle = dlopen("libjxl.so", RTLD_LAZY | RTLD_LOCAL);
    if (!g_jxl.handle) {
        LOGW("dlopen(libjxl.so) failed: %s", dlerror());
        return 0;
    }

    LOAD_SYM(DecoderVersion, JxlDecoderVersion);
    LOAD_SYM(DecoderCreate, JxlDecoderCreate);
    LOAD_SYM(DecoderDestroy, JxlDecoderDestroy);
    LOAD_SYM(DecoderSubscribeEvents, JxlDecoderSubscribeEvents);
    LOAD_SYM(DecoderSetProgressiveDetail, JxlDecoderSetProgressiveDetail);
    LOAD_SYM(DecoderSetInput, JxlDecoderSetInput);
    LOAD_SYM(DecoderCloseInput, JxlDecoderCloseInput);
    LOAD_SYM(DecoderProcessInput, JxlDecoderProcessInput);
    LOAD_SYM(DecoderGetBasicInfo, JxlDecoderGetBasicInfo);
    LOAD_SYM(DecoderImageOutBufferSize, JxlDecoderImageOutBufferSize);
    LOAD_SYM(DecoderSetImageOutBuffer, JxlDecoderSetImageOutBuffer);
    LOAD_SYM(DecoderFlushImage, JxlDecoderFlushImage);

    LOAD_SYM(EncoderCreate, JxlEncoderCreate);
    LOAD_SYM(EncoderDestroy, JxlEncoderDestroy);
    LOAD_SYM(EncoderInitBasicInfo, JxlEncoderInitBasicInfo);
    LOAD_SYM(EncoderSetBasicInfo, JxlEncoderSetBasicInfo);
    LOAD_SYM(ColorEncodingSetToSRGB, JxlColorEncodingSetToSRGB);
    LOAD_SYM(EncoderSetColorEncoding, JxlEncoderSetColorEncoding);
    LOAD_SYM(EncoderFrameSettingsCreate, JxlEncoderFrameSettingsCreate);
    LOAD_SYM(EncoderFrameSettingsSetOption, JxlEncoderFrameSettingsSetOption);
    LOAD_SYM(EncoderDistanceFromQuality, JxlEncoderDistanceFromQuality);
    LOAD_SYM(EncoderSetFrameDistance, JxlEncoderSetFrameDistance);
    LOAD_SYM(EncoderAddImageFrame, JxlEncoderAddImageFrame);
    LOAD_SYM(EncoderCloseInput, JxlEncoderCloseInput);
    LOAD_SYM(EncoderProcessOutput, JxlEncoderProcessOutput);
    LOAD_SYM(EncoderUseContainer, JxlEncoderUseContainer);

    g_jxl.available = 1;
    LOGI("Loaded libjxl.so progressive API (version=0x%06x)", g_jxl.DecoderVersion());
    return 1;
}

JNIEXPORT jboolean JNICALL
Java_kar_tortube_mesh_NativeProgressiveJxl_nativeIsAvailable(JNIEnv* env, jclass clazz) {
    (void)env;
    (void)clazz;
    return ensure_jxl_loaded() ? JNI_TRUE : JNI_FALSE;
}

/**
 * Encodes an ARGB_8888 Android Bitmap into a TRUE progressive VarDCT JPEG XL codestream:
 *  - Bare codestream (no container overhead, smallest possible prefix)
 *  - Progressive DC (1:8 preview at the start of the stream)
 *  - Progressive AC + Quantized Progressive AC (multi-pass LF -> mid-HF -> full-HF)
 *  - Center-first group order (center of frame sharpens first)
 */
JNIEXPORT jbyteArray JNICALL
Java_kar_tortube_mesh_NativeProgressiveJxl_nativeEncodeProgressive(
    JNIEnv* env,
    jclass clazz,
    jobject bitmap,
    jint quality,
    jint effort
) {
    (void)clazz;
    if (!bitmap || !ensure_jxl_loaded()) return NULL;

    AndroidBitmapInfo bmpInfo;
    if (AndroidBitmap_getInfo(env, bitmap, &bmpInfo) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return NULL;
    }
    if (bmpInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || bmpInfo.width == 0 || bmpInfo.height == 0) {
        return NULL;
    }

    void* pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return NULL;
    }

    /* Convert RGBA_8888 (stride may differ from width*4) to packed RGB888 for compact JXL */
    uint32_t w = bmpInfo.width;
    uint32_t h = bmpInfo.height;
    size_t rgbSize = (size_t)w * (size_t)h * 3u;
    uint8_t* rgb = (uint8_t*)malloc(rgbSize);
    if (!rgb) {
        AndroidBitmap_unlockPixels(env, bitmap);
        return NULL;
    }

    const uint8_t* srcBase = (const uint8_t*)pixels;
    for (uint32_t y = 0; y < h; y++) {
        const uint8_t* row = srcBase + (size_t)y * bmpInfo.stride;
        uint8_t* dst = rgb + (size_t)y * (size_t)w * 3u;
        for (uint32_t x = 0; x < w; x++) {
            dst[x * 3 + 0] = row[x * 4 + 0];
            dst[x * 3 + 1] = row[x * 4 + 1];
            dst[x * 3 + 2] = row[x * 4 + 2];
        }
    }
    AndroidBitmap_unlockPixels(env, bitmap);

    JxlEncoder* enc = g_jxl.EncoderCreate(NULL);
    if (!enc) {
        free(rgb);
        return NULL;
    }

    jbyteArray result = NULL;
    uint8_t* outBuf = NULL;

    do {
        g_jxl.EncoderUseContainer(enc, JXL_FALSE);

        JxlBasicInfo basicInfo;
        g_jxl.EncoderInitBasicInfo(&basicInfo);
        basicInfo.xsize = w;
        basicInfo.ysize = h;
        basicInfo.bits_per_sample = 8;
        basicInfo.num_color_channels = 3;
        basicInfo.num_extra_channels = 0;
        basicInfo.alpha_bits = 0;
        basicInfo.uses_original_profile = JXL_FALSE;

        if (g_jxl.EncoderSetBasicInfo(enc, &basicInfo) != JXL_ENC_SUCCESS) break;

        JxlColorEncoding colorEncoding;
        memset(&colorEncoding, 0, sizeof(colorEncoding));
        g_jxl.ColorEncodingSetToSRGB(&colorEncoding, JXL_FALSE);
        if (g_jxl.EncoderSetColorEncoding(enc, &colorEncoding) != JXL_ENC_SUCCESS) break;

        JxlEncoderFrameSettings* fs = g_jxl.EncoderFrameSettingsCreate(enc, NULL);
        if (!fs) break;

        int clampedEffort = effort < 1 ? 1 : (effort > 7 ? 7 : effort);
        float clampedQ = quality < 10 ? 10.0f : (quality > 100 ? 100.0f : (float)quality);
        float distance = g_jxl.EncoderDistanceFromQuality(clampedQ);

        g_jxl.EncoderSetFrameDistance(fs, distance);
        g_jxl.EncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_EFFORT, clampedEffort);
        g_jxl.EncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_DECODING_SPEED, 2);
        g_jxl.EncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_MODULAR, 0);
        /* True multi-pass progressive JPEG XL settings */
        g_jxl.EncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_PROGRESSIVE_DC, 1);
        g_jxl.EncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_PROGRESSIVE_AC, 1);
        g_jxl.EncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_QPROGRESSIVE_AC, 1);
        g_jxl.EncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_GROUP_ORDER, 1);

        JxlPixelFormat fmt = {3, JXL_TYPE_UINT8, JXL_NATIVE_ENDIAN, 0};
        if (g_jxl.EncoderAddImageFrame(fs, &fmt, rgb, rgbSize) != JXL_ENC_SUCCESS) break;
        g_jxl.EncoderCloseInput(enc);

        size_t cap = 32768;
        size_t used = 0;
        outBuf = (uint8_t*)malloc(cap);
        if (!outBuf) break;

        JxlEncoderStatus status = JXL_ENC_NEED_MORE_OUTPUT;
        while (status == JXL_ENC_NEED_MORE_OUTPUT) {
            if (used + 16384 > cap) {
                cap *= 2;
                if (cap > 2 * 1024 * 1024) {
                    status = JXL_ENC_ERROR;
                    break;
                }
                uint8_t* grown = (uint8_t*)realloc(outBuf, cap);
                if (!grown) {
                    status = JXL_ENC_ERROR;
                    break;
                }
                outBuf = grown;
            }
            uint8_t* nextOut = outBuf + used;
            size_t availOut = cap - used;
            status = g_jxl.EncoderProcessOutput(enc, &nextOut, &availOut);
            used = (size_t)(nextOut - outBuf);
        }

        if (status == JXL_ENC_SUCCESS && used > 0) {
            result = (*env)->NewByteArray(env, (jsize)used);
            if (result) {
                (*env)->SetByteArrayRegion(env, result, 0, (jsize)used, (const jbyte*)outBuf);
            }
        }
    } while (0);

    free(outBuf);
    g_jxl.EncoderDestroy(enc);
    free(rgb);
    return result;
}

/**
 * Decodes either a FULL or PARTIAL (truncated prefix) JPEG XL bitstream into an ARGB_8888 Bitmap.
 *
 * When only a prefix of a progressive JXL file is provided:
 *  - Advances the decoder through all available DC / AC passes
 *  - On JXL_DEC_NEED_MORE_INPUT, invokes JxlDecoderFlushImage() to render the best
 *    progressive pass accumulated so far into the output Bitmap.
 *  - Returns NULL if not even the DC pass has arrived yet (caller keeps previous image/shimmer).
 *
 * outMeta[0] = width, outMeta[1] = height, outMeta[2] = isFullImage (1 = complete, 0 = progressive pass)
 */
JNIEXPORT jbyteArray JNICALL
Java_kar_tortube_mesh_NativeProgressiveJxl_nativeDecodeProgressive(
    JNIEnv* env,
    jclass clazz,
    jbyteArray jxlData,
    jintArray outMeta
) {
    (void)clazz;
    if (!jxlData || !outMeta || !ensure_jxl_loaded()) return NULL;

    jsize inLen = (*env)->GetArrayLength(env, jxlData);
    if (inLen < 16) return NULL;

    jbyte* inBytes = (*env)->GetByteArrayElements(env, jxlData, NULL);
    if (!inBytes) return NULL;

    JxlDecoder* dec = g_jxl.DecoderCreate(NULL);
    if (!dec) {
        (*env)->ReleaseByteArrayElements(env, jxlData, inBytes, JNI_ABORT);
        return NULL;
    }

    uint8_t* rgbaBuf = NULL;
    size_t rgbaSize = 0;
    uint32_t imgW = 0;
    uint32_t imgH = 0;
    int havePixels = 0;
    int isFull = 0;

    do {
        if (g_jxl.DecoderSubscribeEvents(
                dec,
                JXL_DEC_BASIC_INFO | JXL_DEC_FRAME_PROGRESSION | JXL_DEC_FULL_IMAGE
            ) != JXL_DEC_SUCCESS) {
            break;
        }
        g_jxl.DecoderSetProgressiveDetail(dec, kPasses);
        if (g_jxl.DecoderSetInput(dec, (const uint8_t*)inBytes, (size_t)inLen) != JXL_DEC_SUCCESS) {
            break;
        }

        JxlPixelFormat fmt = {4, JXL_TYPE_UINT8, JXL_NATIVE_ENDIAN, 0};

        while (1) {
            JxlDecoderStatus status = g_jxl.DecoderProcessInput(dec);
            if (status == JXL_DEC_BASIC_INFO) {
                JxlBasicInfo info;
                if (g_jxl.DecoderGetBasicInfo(dec, &info) != JXL_DEC_SUCCESS) break;
                if (info.xsize == 0 || info.ysize == 0 || info.xsize > 4096 || info.ysize > 4096) break;
                imgW = info.xsize;
                imgH = info.ysize;
            } else if (status == JXL_DEC_NEED_IMAGE_OUT_BUFFER) {
                if (g_jxl.DecoderImageOutBufferSize(dec, &fmt, &rgbaSize) != JXL_DEC_SUCCESS) break;
                if (rgbaSize == 0 || rgbaSize > 64u * 1024u * 1024u) break;
                rgbaBuf = (uint8_t*)malloc(rgbaSize);
                if (!rgbaBuf) break;
                if (g_jxl.DecoderSetImageOutBuffer(dec, &fmt, rgbaBuf, rgbaSize) != JXL_DEC_SUCCESS) break;
            } else if (status == JXL_DEC_FRAME_PROGRESSION) {
                /* A progressive milestone (DC or AC pass) is ready; flush it! */
                if (rgbaBuf && g_jxl.DecoderFlushImage(dec) == JXL_DEC_SUCCESS) {
                    havePixels = 1;
                }
            } else if (status == JXL_DEC_FULL_IMAGE) {
                havePixels = 1;
                isFull = 1;
                break;
            } else if (status == JXL_DEC_NEED_MORE_INPUT) {
                /* Partial stream ended: try flushing whatever progressive pass was decoded so far! */
                if (rgbaBuf && g_jxl.DecoderFlushImage(dec) == JXL_DEC_SUCCESS) {
                    havePixels = 1;
                }
                break;
            } else if (status == JXL_DEC_SUCCESS) {
                break;
            } else {
                /* Error */
                break;
            }
        }
    } while (0);

    g_jxl.DecoderDestroy(dec);
    (*env)->ReleaseByteArrayElements(env, jxlData, inBytes, JNI_ABORT);

    jbyteArray outPixels = NULL;
    if (havePixels && rgbaBuf && imgW > 0 && imgH > 0) {
        size_t expected = (size_t)imgW * (size_t)imgH * 4u;
        if (rgbaSize >= expected) {
            outPixels = (*env)->NewByteArray(env, (jsize)expected);
            if (outPixels) {
                (*env)->SetByteArrayRegion(env, outPixels, 0, (jsize)expected, (const jbyte*)rgbaBuf);
                jint meta[3] = {(jint)imgW, (jint)imgH, (jint)isFull};
                (*env)->SetIntArrayRegion(env, outMeta, 0, 3, meta);
            }
        }
    }

    free(rgbaBuf);
    return outPixels;
}
