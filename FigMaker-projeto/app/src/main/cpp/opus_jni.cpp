// PCM 16 bits mono 48 kHz -> Opus em contêiner Ogg (.opus), sem buracos nos granule positions.
#include <opus.h>
#include <cstdint>
#include <cstddef>
#include <vector>

namespace {
typedef std::vector<uint8_t> Bytes;

uint32_t oggCrc(const Bytes& d) {
    uint32_t crc = 0;
    for (uint8_t b : d) {
        crc ^= (uint32_t)b << 24;
        for (int i = 0; i < 8; i++) crc = (crc & 0x80000000u) ? (crc << 1) ^ 0x04c11db7u : crc << 1;
    }
    return crc;
}

void le(Bytes& o, uint64_t v, int n) { for (int i = 0; i < n; i++) o.push_back((uint8_t)(v >> (8 * i))); }
void str(Bytes& o, const char* s) { while (*s) o.push_back((uint8_t)*s++); }

// flags: 2 = primeira página, 4 = última
void writePage(Bytes& out, const std::vector<Bytes>& packets, uint8_t flags, uint64_t granule, uint32_t seq) {
    Bytes lacing, body;
    for (const Bytes& p : packets) {
        size_t n = p.size();
        while (n >= 255) { lacing.push_back(255); n -= 255; }
        lacing.push_back((uint8_t)n);
        body.insert(body.end(), p.begin(), p.end());
    }
    Bytes page;
    str(page, "OggS"); page.push_back(0); page.push_back(flags);
    le(page, granule, 8); le(page, 0x46694d6bu, 4); le(page, seq, 4); le(page, 0, 4);
    page.push_back((uint8_t)lacing.size());
    page.insert(page.end(), lacing.begin(), lacing.end());
    page.insert(page.end(), body.begin(), body.end());
    uint32_t crc = oggCrc(page);
    for (int i = 0; i < 4; i++) page[22 + i] = (uint8_t)(crc >> (8 * i));
    out.insert(out.end(), page.begin(), page.end());
}
}

// Devolve vetor vazio em caso de erro.
std::vector<uint8_t> encodeOggOpus(const int16_t* pcm, size_t samples, int bitrate) {
    const int FRAME = 960; // 20 ms
    int err = 0;
    OpusEncoder* enc = opus_encoder_create(48000, 1, OPUS_APPLICATION_AUDIO, &err);
    if (!enc || err != OPUS_OK) return Bytes();
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(bitrate));
    opus_int32 preSkip = 0;
    opus_encoder_ctl(enc, OPUS_GET_LOOKAHEAD(&preSkip));

    Bytes out, head, tags;
    str(head, "OpusHead"); head.push_back(1); head.push_back(1);
    le(head, preSkip, 2); le(head, 48000, 4); le(head, 0, 2); head.push_back(0);
    str(tags, "OpusTags"); le(tags, 8, 4); str(tags, "FigMaker"); le(tags, 0, 4);
    uint32_t seq = 0;
    writePage(out, {head}, 2, 0, seq++);
    writePage(out, {tags}, 0, 0, seq++);

    const size_t total = samples + preSkip;
    std::vector<Bytes> packets;
    int16_t frame[FRAME];
    uint8_t buf[1500];
    for (size_t pos = 0; pos < total; pos += FRAME) {
        for (int i = 0; i < FRAME; i++) frame[i] = pos + i < samples ? pcm[pos + i] : 0;
        int n = opus_encode(enc, frame, FRAME, buf, sizeof(buf));
        if (n < 0) { opus_encoder_destroy(enc); return Bytes(); }
        packets.emplace_back(buf, buf + n);
        bool last = pos + FRAME >= total;
        if (last || packets.size() == 50) {
            // na última página o granule corta o preenchimento que sobrou no fim
            writePage(out, packets, last ? 4 : 0, last ? total : pos + FRAME, seq++);
            packets.clear();
        }
    }
    opus_encoder_destroy(enc);
    return out;
}

#ifdef __ANDROID__
#include <jni.h>

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_figmaker_app_OpusOggEncoder_encode(JNIEnv* env, jobject, jshortArray pcm, jint bitrate) {
    jsize n = env->GetArrayLength(pcm);
    std::vector<int16_t> in(n);
    env->GetShortArrayRegion(pcm, 0, n, reinterpret_cast<jshort*>(in.data()));
    std::vector<uint8_t> out = encodeOggOpus(in.data(), in.size(), bitrate);
    if (out.empty()) return nullptr;
    jbyteArray res = env->NewByteArray((jsize)out.size());
    if (res) env->SetByteArrayRegion(res, 0, (jsize)out.size(), reinterpret_cast<const jbyte*>(out.data()));
    return res;
}
#endif
