// MPEG-1/2 video software decoder JNI (FFmpeg libavcodec, LGPL-2.1+).
// Decodes to YUV frames held in slots; renders to ANativeWindow as RGBA8888
// with simple line-blend deinterlacing for interlaced frames.
#include <jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libavutil/imgutils.h>
#include <libavutil/pixdesc.h>

#define MAX_SLOTS 8
#define MAX_PENDING 8

typedef struct {
    AVCodecContext *codec;
    AVCodecParserContext *parser;
    AVPacket *pkt;
    AVFrame *slots[MAX_SLOTS];
    AVFrame *pending[MAX_PENDING];
    int pending_count;
    pthread_mutex_t lock;
} Ctx;

static void clear_pending(Ctx *c) {
    for (int i = 0; i < c->pending_count; i++) av_frame_free(&c->pending[i]);
    c->pending_count = 0;
}

static void push_pending(Ctx *c, AVFrame *f) {
    if (c->pending_count >= MAX_PENDING) {
        // Drop oldest to bound latency.
        av_frame_free(&c->pending[0]);
        memmove(&c->pending[0], &c->pending[1], sizeof(AVFrame *) * (MAX_PENDING - 1));
        c->pending_count = MAX_PENDING - 1;
    }
    c->pending[c->pending_count++] = f;
}

JNIEXPORT jlong JNICALL
Java_com_toromame_edcbtsviewer_Mpeg2Sw_nativeInit(JNIEnv *env, jobject thiz, jint threads) {
    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_MPEG2VIDEO);
    if (!codec) return 0;
    Ctx *c = calloc(1, sizeof(Ctx));
    if (!c) return 0;
    pthread_mutex_init(&c->lock, NULL);
    c->codec = avcodec_alloc_context3(codec);
    c->parser = av_parser_init(AV_CODEC_ID_MPEG2VIDEO);
    c->pkt = av_packet_alloc();
    if (!c->codec || !c->parser || !c->pkt) goto fail;
    c->codec->thread_count = threads > 0 ? threads : 1;
    c->codec->thread_type = FF_THREAD_SLICE;
    // Low delay: output frames as soon as reorder buffer allows.
    c->codec->flags |= AV_CODEC_FLAG_LOW_DELAY;
    if (avcodec_open2(c->codec, codec, NULL) < 0) goto fail;
    return (jlong)(intptr_t)c;
fail:
    if (c->parser) av_parser_close(c->parser);
    if (c->codec) avcodec_free_context(&c->codec);
    if (c->pkt) av_packet_free(&c->pkt);
    pthread_mutex_destroy(&c->lock);
    free(c);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_toromame_edcbtsviewer_Mpeg2Sw_nativeReset(JNIEnv *env, jobject thiz, jlong handle) {
    Ctx *c = (Ctx *)(intptr_t)handle;
    if (!c) return;
    pthread_mutex_lock(&c->lock);
    avcodec_flush_buffers(c->codec);
    av_parser_close(c->parser);
    c->parser = av_parser_init(AV_CODEC_ID_MPEG2VIDEO);
    clear_pending(c);
    pthread_mutex_unlock(&c->lock);
}

// Returns LongArray: [status, width, height, slot, ptsUs]
// status: 0 = frame ready, 1 = no frame yet, -1 = error
JNIEXPORT jlongArray JNICALL
Java_com_toromame_edcbtsviewer_Mpeg2Sw_nativeDecode(JNIEnv *env, jobject thiz, jlong handle,
        jobject input, jint length, jlong ptsUs) {
    Ctx *c = (Ctx *)(intptr_t)handle;
    jlong result[5] = {1, 0, 0, -1, ptsUs};
    jlongArray out = (*env)->NewLongArray(env, 5);
    if (!c) { result[0] = -1; goto done; }
    uint8_t *data = (*env)->GetDirectBufferAddress(env, input);
    if (!data && length > 0) { result[0] = -1; goto done; }

    pthread_mutex_lock(&c->lock);
    // Feed through parser (samples may contain partial/multiple pictures).
    uint8_t *in = data;
    int in_len = length;
    int first = 1;
    while (in_len > 0) {
        uint8_t *out_data = NULL;
        int out_size = 0;
        int consumed = av_parser_parse2(c->parser, c->codec, &out_data, &out_size,
                                        in, in_len,
                                        first ? ptsUs : AV_NOPTS_VALUE,
                                        AV_NOPTS_VALUE, 0);
        first = 0;
        if (consumed < 0) break;
        in += consumed;
        in_len -= consumed;
        if (out_size > 0) {
            c->pkt->data = out_data;
            c->pkt->size = out_size;
            c->pkt->pts = c->parser->pts;
            c->pkt->dts = c->parser->dts;
            for (;;) {
                int ret = avcodec_send_packet(c->codec, c->pkt);
                if (ret == AVERROR(EAGAIN)) {
                    // Drain one frame and retry sending the same packet.
                    AVFrame *f = av_frame_alloc();
                    if (!f) break;
                    if (avcodec_receive_frame(c->codec, f) < 0) {
                        av_frame_free(&f);
                        break;
                    }
                    push_pending(c, f);
                    continue;
                }
                // Corrupt packet (ret < 0): skip it, keep going (live stream).
                break;
            }
            for (;;) {
                AVFrame *f = av_frame_alloc();
                if (!f) break;
                if (avcodec_receive_frame(c->codec, f) < 0) { av_frame_free(&f); break; }
                push_pending(c, f);
            }
        }
        if (consumed == 0 && out_size == 0) break;
    }

    if (c->pending_count > 0) {
        AVFrame *f = c->pending[0];
        memmove(&c->pending[0], &c->pending[1], sizeof(AVFrame *) * (c->pending_count - 1));
        c->pending_count--;
        int slot = -1;
        for (int i = 0; i < MAX_SLOTS; i++) {
            if (!c->slots[i]) { slot = i; break; }
        }
        if (slot < 0) {
            av_frame_free(&f);
            result[0] = 1;
        } else {
            c->slots[slot] = f;
            result[0] = 0;
            result[1] = f->width;
            result[2] = f->height;
            result[3] = slot;
            result[4] = (f->pts != AV_NOPTS_VALUE) ? f->pts : ptsUs;
        }
    }
    pthread_mutex_unlock(&c->lock);
done:
    (*env)->SetLongArrayRegion(env, out, 0, 5, result);
    return out;
}

static inline uint8_t clamp8(int v) { return v < 0 ? 0 : (v > 255 ? 255 : (uint8_t)v); }

// YUV -> RGBA8888, optionally downscaled to fit max_w x max_h (compositor upscales).
// Fixed-point only; chroma shared per pixel pair at full resolution.
static void convert_frame(AVFrame *f, uint8_t *dst, int dst_stride, int dw, int dh) {
    const AVPixFmtDescriptor *desc = av_pix_fmt_desc_get(f->format);
    int chroma_x = desc ? desc->log2_chroma_w : 1;
    int chroma_y = desc ? desc->log2_chroma_h : 1;
    int bt709 = (f->colorspace == AVCOL_SPC_BT709);
    int full = (f->color_range == AVCOL_RANGE_JPEG);
    int interlaced = (f->flags & AV_FRAME_FLAG_INTERLACED) != 0;
    int w = f->width, h = f->height;
    // Deinterlace blend only near full height; downscaling mixes fields enough.
    int blend = interlaced && dh * 4 >= h * 3;
    for (int dy = 0; dy < dh; dy++) {
        int y0 = (int)((long long)dy * h / dh);
        int y1 = y0;
        if (blend && h > 2) y1 = (y0 % 2 == 0) ? (y0 + 1 < h ? y0 + 1 : y0) : y0 - 1;
        const uint8_t *Y0 = f->data[0] + y0 * f->linesize[0];
        const uint8_t *Y1 = f->data[0] + y1 * f->linesize[0];
        const uint8_t *U0 = f->data[1] + (y0 >> chroma_y) * f->linesize[1];
        const uint8_t *U1 = f->data[1] + (y1 >> chroma_y) * f->linesize[1];
        const uint8_t *V0 = f->data[2] + (y0 >> chroma_y) * f->linesize[2];
        const uint8_t *V1 = f->data[2] + (y1 >> chroma_y) * f->linesize[2];
        uint8_t *row = dst + dy * dst_stride;
        for (int dx = 0; dx < dw; dx++) {
            int x = (dw == w) ? dx : (int)((long long)dx * w / dw);
            int cx = x >> chroma_x;
            int yy = blend ? (Y0[x] + Y1[x]) >> 1 : Y0[x];
            int uu = (blend ? (U0[cx] + U1[cx]) >> 1 : U0[cx]) - 128;
            int vv = (blend ? (V0[cx] + V1[cx]) >> 1 : V0[cx]) - 128;
            int r, g, b;
            if (full) {
                if (bt709) {
                    r = yy + ((103206 * vv) >> 16);
                    g = yy - ((12277 * uu + 30679 * vv) >> 16);
                    b = yy + ((121609 * uu) >> 16);
                } else {
                    r = yy + ((91881 * vv) >> 16);
                    g = yy - ((22554 * uu + 46802 * vv) >> 16);
                    b = yy + ((116130 * uu) >> 16);
                }
            } else {
                int c = (yy - 16) * 76309 >> 16;
                if (bt709) {
                    r = c + ((117489 * vv) >> 16);
                    g = c - ((13975 * uu + 34925 * vv) >> 16);
                    b = c + ((138438 * uu) >> 16);
                } else {
                    r = c + ((104597 * vv) >> 16);
                    g = c - ((25675 * uu + 53279 * vv) >> 16);
                    b = c + ((132252 * uu) >> 16);
                }
            }
            row[dx * 4 + 0] = clamp8(r);
            row[dx * 4 + 1] = clamp8(g);
            row[dx * 4 + 2] = clamp8(b);
            row[dx * 4 + 3] = 255;
        }
    }
}

JNIEXPORT jint JNICALL
Java_com_toromame_edcbtsviewer_Mpeg2Sw_nativeRender(JNIEnv *env, jobject thiz, jlong handle,
        jint slot, jobject surface, jint max_w, jint max_h) {
    Ctx *c = (Ctx *)(intptr_t)handle;
    if (!c || slot < 0 || slot >= MAX_SLOTS) return -1;
    ANativeWindow *win = ANativeWindow_fromSurface(env, surface);
    if (!win) return -1;
    int ret = -1;
    pthread_mutex_lock(&c->lock);
    AVFrame *f = c->slots[slot];
    if (f) {
        int dw = f->width, dh = f->height;
        if (max_w > 0 && max_h > 0 && (dw > max_w || dh > max_h)) {
            // Fit into view size, keep aspect, even dimensions.
            if ((long long)max_w * dh <= (long long)max_h * dw) {
                dw = max_w; dh = (int)((long long)f->height * max_w / f->width);
            } else {
                dh = max_h; dw = (int)((long long)f->width * max_h / f->height);
            }
            dw &= ~1; dh &= ~1;
            if (dw < 2) dw = 2;
            if (dh < 2) dh = 2;
        }
        ANativeWindow_setBuffersGeometry(win, dw, dh, WINDOW_FORMAT_RGBA_8888);
        ANativeWindow_Buffer buf;
        if (ANativeWindow_lock(win, &buf, NULL) == 0) {
            if (buf.format == WINDOW_FORMAT_RGBA_8888 || buf.format == WINDOW_FORMAT_RGBX_8888) {
                int cw = dw < buf.width ? dw : buf.width;
                int ch = dh < buf.height ? dh : buf.height;
                convert_frame(f, (uint8_t *)buf.bits, buf.stride * 4, cw, ch);
                ret = 0;
            }
            ANativeWindow_unlockAndPost(win);
        }
    }
    pthread_mutex_unlock(&c->lock);
    ANativeWindow_release(win);
    return ret;
}

JNIEXPORT void JNICALL
Java_com_toromame_edcbtsviewer_Mpeg2Sw_nativeReleaseFrame(JNIEnv *env, jobject thiz,
        jlong handle, jint slot) {
    Ctx *c = (Ctx *)(intptr_t)handle;
    if (!c || slot < 0 || slot >= MAX_SLOTS) return;
    pthread_mutex_lock(&c->lock);
    if (c->slots[slot]) av_frame_free(&c->slots[slot]);
    pthread_mutex_unlock(&c->lock);
}

JNIEXPORT void JNICALL
Java_com_toromame_edcbtsviewer_Mpeg2Sw_nativeClose(JNIEnv *env, jobject thiz, jlong handle) {
    Ctx *c = (Ctx *)(intptr_t)handle;
    if (!c) return;
    pthread_mutex_lock(&c->lock);
    clear_pending(c);
    for (int i = 0; i < MAX_SLOTS; i++) {
        if (c->slots[i]) av_frame_free(&c->slots[i]);
    }
    if (c->parser) av_parser_close(c->parser);
    if (c->codec) avcodec_free_context(&c->codec);
    if (c->pkt) av_packet_free(&c->pkt);
    pthread_mutex_unlock(&c->lock);
    pthread_mutex_destroy(&c->lock);
    free(c);
}
