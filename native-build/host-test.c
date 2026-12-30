// Replicates mpeg2sw.c decode loop (parser -> send -> receive, PTS passthrough)
#include <stdio.h>
#include <stdlib.h>
#include <libavcodec/avcodec.h>
int main(int argc, char **argv) {
    FILE *fp = fopen(argv[1], "rb");
    fseek(fp, 0, SEEK_END); long size = ftell(fp); fseek(fp, 0, SEEK_SET);
    uint8_t *buf = malloc(size + AV_INPUT_BUFFER_PADDING_SIZE);
    fread(buf, 1, size, fp); fclose(fp);
    memset(buf + size, 0, AV_INPUT_BUFFER_PADDING_SIZE);
    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_MPEG2VIDEO);
    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    ctx->thread_count = 4; ctx->thread_type = FF_THREAD_SLICE;
    ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
    avcodec_open2(ctx, codec, NULL);
    AVCodecParserContext *parser = av_parser_init(AV_CODEC_ID_MPEG2VIDEO);
    AVPacket *pkt = av_packet_alloc();
    // Feed in chunks like ExoPlayer samples (approx: 64KiB), PTS = chunk index * 100ms
    long frames = 0, firstPts = -1, lastPts = -1, prevPts = -1;
    int w = 0, h = 0, interlaced = 0, monotonic = 1;
    long pos = 0; long chunkPts = 0;
    while (pos < size) {
        long chunk = size - pos > 65536 ? 65536 : size - pos;
        uint8_t *in = buf + pos; int in_len = chunk; int first = 1;
        while (in_len > 0) {
            uint8_t *out = NULL; int out_size = 0;
            int consumed = av_parser_parse2(parser, ctx, &out, &out_size, in, in_len,
                                            first ? chunkPts : AV_NOPTS_VALUE, AV_NOPTS_VALUE, 0);
            first = 0;
            if (consumed < 0) break;
            in += consumed; in_len -= consumed;
            if (out_size > 0) {
                pkt->data = out; pkt->size = out_size;
                pkt->pts = parser->pts; pkt->dts = parser->dts;
                for (;;) { int r = avcodec_send_packet(ctx, pkt);
                    if (r == AVERROR(EAGAIN)) { AVFrame *f=av_frame_alloc();
                        if (avcodec_receive_frame(ctx,f)<0){av_frame_free(&f);break;}
                        frames++; w=f->width; h=f->height;
                        if (f->flags & AV_FRAME_FLAG_INTERLACED) interlaced++;
                        if (firstPts<0) firstPts=f->pts;
                        if (prevPts>=0 && f->pts<prevPts) monotonic=0;
                        prevPts=f->pts; lastPts=f->pts; av_frame_free(&f); continue; }
                    break; }
                for (;;) {
                    AVFrame *f = av_frame_alloc();
                    if (avcodec_receive_frame(ctx, f) < 0) { av_frame_free(&f); break; }
                    frames++; w = f->width; h = f->height;
                    if (f->flags & AV_FRAME_FLAG_INTERLACED) interlaced++;
                    if (firstPts < 0) firstPts = f->pts;
                    if (prevPts >= 0 && f->pts < prevPts) monotonic = 0;
                    prevPts = f->pts; lastPts = f->pts;
                    av_frame_free(&f);
                }
            }
            if (consumed == 0 && out_size == 0) break;
        }
        pos += chunk; chunkPts += 100000;
    }
    printf("frames=%ld %dx%d interlaced=%ld firstPts=%ld lastPts=%ld monotonic=%d\n",
           frames, w, h, interlaced, firstPts, lastPts, monotonic);
    return (frames >= 44 && w == 1440 && h == 1080) ? 0 : 1;
}
