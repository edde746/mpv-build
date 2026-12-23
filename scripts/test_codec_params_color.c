// The container's colour on its way into a decoder: what
// mp_codec_params_to_av() (patch 0257) says for a video, and what FFmpeg's
// decoders make of it against the bitstream's own signalling. The mpv and
// libplacebo types are reduced to the fields these functions read.
#include <assert.h>
#include <math.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>

#include <libavcodec/avcodec.h>
#include <libavutil/mastering_display_metadata.h>
#include <libavutil/mem.h>

#define MPMIN(a, b) ((a) < (b) ? (a) : (b))

enum stream_type { STREAM_VIDEO, STREAM_AUDIO, STREAM_SUB };
struct pl_cie_xy { float x, y; };
struct pl_raw_primaries { struct pl_cie_xy red, green, blue, white; };
struct pl_hdr_metadata {
    struct pl_raw_primaries prim;
    float min_luma, max_luma, max_cll, max_fall;
};
enum { UNKNOWN, PRIM_BT2020, TRC_PQ, SYS_BT2020_NC, LEVELS_LIMITED, LEVELS_FULL };
struct pl_color_space { int primaries, transfer; struct pl_hdr_metadata hdr; };
struct pl_color_repr { int sys, levels; };
struct mp_chmap { int num; };
struct mp_codec_params {
    enum stream_type type;
    const char *codec;
    unsigned codec_tag;
    unsigned char *extradata;
    int extradata_size, bits_per_coded_sample, disp_w, disp_h;
    int samplerate, bitrate, block_align;
    struct mp_chmap channels;
    struct pl_color_space color;
    struct pl_color_repr repr;
    AVCodecParameters *lav_codecpar;
};

static enum AVColorRange pl_levels_to_av(int v)
{
    return v == LEVELS_LIMITED ? AVCOL_RANGE_MPEG :
           v == LEVELS_FULL ? AVCOL_RANGE_JPEG : AVCOL_RANGE_UNSPECIFIED;
}
static enum AVColorSpace pl_system_to_av(int v)
{ return v == SYS_BT2020_NC ? AVCOL_SPC_BT2020_NCL : AVCOL_SPC_UNSPECIFIED; }
static enum AVColorPrimaries pl_primaries_to_av(int v)
{ return v == PRIM_BT2020 ? AVCOL_PRI_BT2020 : AVCOL_PRI_UNSPECIFIED; }
static enum AVColorTransferCharacteristic pl_transfer_to_av(int v)
{ return v == TRC_PQ ? AVCOL_TRC_SMPTE2084 : AVCOL_TRC_UNSPECIFIED; }

static enum AVMediaType mp_to_av_stream_type(int type)
{ return type == STREAM_VIDEO ? AVMEDIA_TYPE_VIDEO : AVMEDIA_TYPE_AUDIO; }
static enum AVCodecID mp_codec_to_av_codec_id(const char *codec)
{ return !strcmp(codec, "hevc") ? AV_CODEC_ID_HEVC : AV_CODEC_ID_H264; }
static void mp_chmap_to_av_layout(AVChannelLayout *dst, const struct mp_chmap *src)
{ (void)dst; (void)src; }

#include "codec_params.inc"
#include "test_codec_params_color_samples.h"

static bool near(AVRational q, double v)
{ return q.den && fabs(av_q2d(q) - v) <= 1e-6 * fmax(1, fabs(v)); }

// BT.2020 PQ mastered on a P3 display at 1000 cd/m2.
static struct mp_codec_params hdr10(const char *codec)
{
    return (struct mp_codec_params){
        .type = STREAM_VIDEO, .codec = codec, .disp_w = 64, .disp_h = 64,
        .repr = {.sys = SYS_BT2020_NC, .levels = LEVELS_FULL},
        .color = {
            .primaries = PRIM_BT2020, .transfer = TRC_PQ,
            .hdr = {
                .prim = {{0.68, 0.32}, {0.265, 0.69}, {0.15, 0.06}, {0.3127, 0.329}},
                .min_luma = 0.0001, .max_luma = 1000, .max_cll = 900, .max_fall = 41,
            },
        },
    };
}

static AVFrame *decode(const struct mp_codec_params *c, const uint8_t *data, size_t size)
{
    const AVCodec *codec = avcodec_find_decoder(mp_codec_to_av_codec_id(c->codec));
    AVCodecContext *avctx = avcodec_alloc_context3(codec);
    AVPacket *pkt = av_packet_alloc();
    AVFrame *frame = av_frame_alloc();
    assert(avctx && pkt && frame);
    assert(mp_set_avctx_codec_headers(avctx, c) == 0);
    assert(avcodec_open2(avctx, codec, NULL) == 0);
    assert(av_new_packet(pkt, size) == 0);
    memcpy(pkt->data, data, size);
    assert(avcodec_send_packet(avctx, pkt) == 0);
    assert(avcodec_send_packet(avctx, NULL) == 0);
    assert(avcodec_receive_frame(avctx, frame) == 0);
    av_packet_free(&pkt);
    avcodec_free_context(&avctx);
    return frame;
}

static const AVMasteringDisplayMetadata *mastering(const AVFrame *f)
{
    AVFrameSideData *sd = av_frame_get_side_data(f, AV_FRAME_DATA_MASTERING_DISPLAY_METADATA);
    return sd ? (void *)sd->data : NULL;
}
static const AVContentLightMetadata *light(const AVFrame *f)
{
    AVFrameSideData *sd = av_frame_get_side_data(f, AV_FRAME_DATA_CONTENT_LIGHT_LEVEL);
    return sd ? (void *)sd->data : NULL;
}

static void check_colour(const AVFrame *f, enum AVColorRange range, enum AVColorPrimaries prim,
                         enum AVColorTransferCharacteristic trc, enum AVColorSpace space)
{
    assert(f->color_range == range);
    assert(f->color_primaries == prim);
    assert(f->color_trc == trc);
    assert(f->colorspace == space);
}

int main(void)
{
    // Everything the container says.
    struct mp_codec_params c = hdr10("hevc");
    AVCodecParameters *avp = mp_codec_params_to_av(&c);
    assert(avp && avp->width == 64 && avp->height == 64);
    assert(avp->color_range == AVCOL_RANGE_JPEG && avp->color_primaries == AVCOL_PRI_BT2020 &&
           avp->color_trc == AVCOL_TRC_SMPTE2084 && avp->color_space == AVCOL_SPC_BT2020_NCL);
    assert(avp->nb_coded_side_data == 2);
    const AVPacketSideData *sd = av_packet_side_data_get(avp->coded_side_data,
        avp->nb_coded_side_data, AV_PKT_DATA_MASTERING_DISPLAY_METADATA);
    const AVMasteringDisplayMetadata *m = (void *)sd->data;
    assert(m->has_primaries && m->has_luminance);
    assert(near(m->display_primaries[0][0], 0.68) && near(m->display_primaries[0][1], 0.32) &&
           near(m->display_primaries[1][0], 0.265) && near(m->display_primaries[1][1], 0.69) &&
           near(m->display_primaries[2][0], 0.15) && near(m->display_primaries[2][1], 0.06) &&
           near(m->white_point[0], 0.3127) && near(m->white_point[1], 0.329));
    assert(near(m->max_luminance, 1000) && near(m->min_luminance, 0.0001));
    sd = av_packet_side_data_get(avp->coded_side_data, avp->nb_coded_side_data,
                                 AV_PKT_DATA_CONTENT_LIGHT_LEVEL);
    const AVContentLightMetadata *l = (void *)sd->data;
    assert(l->MaxCLL == 900 && l->MaxFALL == 41);
    avcodec_parameters_free(&avp);

    // A container that says nothing says nothing to the decoder either, and
    // half a chromaticity set is none.
    c = (struct mp_codec_params){.type = STREAM_VIDEO, .codec = "hevc"};
    c.color.hdr.prim.red = (struct pl_cie_xy){0.68, 0.32};
    avp = mp_codec_params_to_av(&c);
    assert(avp && !avp->nb_coded_side_data);
    assert(avp->color_range == AVCOL_RANGE_UNSPECIFIED &&
           avp->color_primaries == AVCOL_PRI_UNSPECIFIED &&
           avp->color_trc == AVCOL_TRC_UNSPECIFIED && avp->color_space == AVCOL_SPC_UNSPECIFIED);
    avcodec_parameters_free(&avp);

    // Streams without a colour of their own take the container's. (HEVC's VUI
    // defaults to the limited range, so FFmpeg's decoder never leaves it open.)
    c = hdr10("h264");
    AVFrame *f = decode(&c, h264_bare, sizeof(h264_bare));
    check_colour(f, AVCOL_RANGE_JPEG, AVCOL_PRI_BT2020, AVCOL_TRC_SMPTE2084, AVCOL_SPC_BT2020_NCL);
    assert(mastering(f) && near(mastering(f)->max_luminance, 1000) && light(f)->MaxCLL == 900);
    av_frame_free(&f);
    c = hdr10("hevc");
    f = decode(&c, hevc_bare, sizeof(hevc_bare));
    assert(mastering(f) && near(mastering(f)->max_luminance, 1000) && light(f)->MaxCLL == 900);
    av_frame_free(&f);

    // A stream's own signalling wins over a container that contradicts it.
    c = hdr10("h264");
    f = decode(&c, h264_bt709, sizeof(h264_bt709));
    check_colour(f, AVCOL_RANGE_MPEG, AVCOL_PRI_BT709, AVCOL_TRC_BT709, AVCOL_SPC_BT709);
    av_frame_free(&f);
    c = hdr10("hevc");
    f = decode(&c, hevc_hlg, sizeof(hevc_hlg));
    check_colour(f, AVCOL_RANGE_MPEG, AVCOL_PRI_BT2020, AVCOL_TRC_ARIB_STD_B67, AVCOL_SPC_BT2020_NCL);
    assert(near(mastering(f)->max_luminance, 4000));
    assert(light(f)->MaxCLL == 4000 && light(f)->MaxFALL == 400);
    av_frame_free(&f);

    puts("PASS: a decoder gets the container's colour and static HDR metadata, and the stream's own win");
    return 0;
}
