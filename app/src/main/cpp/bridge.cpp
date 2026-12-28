// Ponte JNI entre a app e a libndi.so (carregada em runtime).
#include <jni.h>
#include <GLES3/gl3.h>
#include <android/log.h>
#include <dlfcn.h>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>
#include "ndi/Processing.NDI.Lib.h"

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "NDI-AIO", __VA_ARGS__)
#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_tiagoventura_ndiaio_Native_##name

// --- Vídeo comprimido (NDI HX) -------------------------------------------------
#pragma pack(push, 1)
struct Packet {               // NDIlib_compressed_packet_t
    uint32_t version;         // 44 = tamanho do cabeçalho
    uint32_t fourcc;
    int64_t pts, dts;         // unidades de 100 ns
    uint64_t reserved;
    uint32_t flags;           // 1 = keyframe
    uint32_t data_size, extra_size;
};
#pragma pack(pop)
static_assert(sizeof(Packet) == 44, "packet");
constexpr uint32_t cc(char a, char b, char c, char d) {
    return uint32_t(uint8_t(a)) | uint32_t(uint8_t(b)) << 8 | uint32_t(uint8_t(c)) << 16 | uint32_t(uint8_t(d)) << 24;
}
constexpr uint32_t H264 = cc('H', '2', '6', '4'), H264L = cc('h', '2', '6', '4');
constexpr uint32_t HEVC = cc('H', 'E', 'V', 'C'), HEVCL = cc('h', 'e', 'v', 'c');
constexpr uint32_t AAC = 0xff;
constexpr int COMPRESSED_V3_AUDIO = 304;

// --- Símbolos ------------------------------------------------------------------
#define FUNCS(X) \
    X(initialize) X(destroy) X(version) X(find_create_v2) X(find_destroy) X(find_get_current_sources) \
    X(send_create) X(send_destroy) X(send_send_video_v2) X(send_send_audio_v3) X(send_get_tally) \
    X(send_get_no_connections) X(send_get_source_name) X(recv_create_v3) X(recv_destroy) X(recv_capture_v3) \
    X(recv_free_video_v2) X(recv_free_audio_v3) X(recv_set_tally) X(recv_get_no_connections) \
    X(recv_get_performance) X(recv_ptz_is_supported) X(recv_ptz_zoom_speed) X(recv_ptz_pan_tilt_speed) \
    X(recv_ptz_store_preset) X(recv_ptz_recall_preset) X(recv_ptz_auto_focus)
#define DECL(n) static decltype(&NDIlib_##n) n##_ = nullptr;
FUNCS(DECL)
static bool (*keyframe_required_)(NDIlib_send_instance_t) = nullptr;
static bool (*request_keyframe_)(NDIlib_recv_instance_t) = nullptr;
static bool loaded = false;

struct Str {
    JNIEnv* e; jstring s; const char* p;
    Str(JNIEnv* e, jstring s) : e(e), s(s), p(s ? e->GetStringUTFChars(s, nullptr) : nullptr) {}
    ~Str() { if (p) e->ReleaseStringUTFChars(s, p); }
    const char* orNull() const { return p && *p ? p : nullptr; }
};
// NewStringUTF aborta com UTF-8 inválido ou de 4 bytes, por isso passa por bytes.
static jbyteArray bytes(JNIEnv* e, const std::string& s) {
    jbyteArray a = e->NewByteArray(jsize(s.size()));
    e->SetByteArrayRegion(a, 0, jsize(s.size()), reinterpret_cast<const jbyte*>(s.data()));
    return a;
}

JNI(jstring, load)(JNIEnv* e, jobject) {
    if (loaded) return nullptr;
    void* h = dlopen("libndi.so", RTLD_NOW);
    if (!h) return e->NewStringUTF(dlerror());
#define GET(n) n##_ = reinterpret_cast<decltype(n##_)>(dlsym(h, "NDIlib_" #n)); \
    if (!n##_) return e->NewStringUTF("NDIlib_" #n);
    FUNCS(GET)
    keyframe_required_ = reinterpret_cast<decltype(keyframe_required_)>(dlsym(h, "NDIlib_send_is_keyframe_required"));
    request_keyframe_ = reinterpret_cast<decltype(request_keyframe_)>(dlsym(h, "NDIlib_recv_request_keyframe"));
    loaded = true;
    return nullptr;
}
JNI(jboolean, init)(JNIEnv* e, jobject, jstring dir) {
    Str d(e, dir);
    setenv("NDI_CONFIG_DIR", d.p, 1);
    bool ok = initialize_();
    LOG("init %d %s", ok, version_());
    return ok;
}
JNI(void, shutdown)(JNIEnv*, jobject) { destroy_(); }
JNI(jstring, version)(JNIEnv* e, jobject) { return e->NewStringUTF(version_()); }

// --- Descoberta ----------------------------------------------------------------
JNI(jlong, findCreate)(JNIEnv* e, jobject, jstring groups, jstring ips) {
    Str g(e, groups), i(e, ips);
    NDIlib_find_create_t c(true, g.orNull(), i.orNull());
    return reinterpret_cast<jlong>(find_create_v2_(&c));
}
JNI(jbyteArray, findList)(JNIEnv* e, jobject, jlong h) {
    uint32_t n = 0;
    auto* s = find_get_current_sources_(reinterpret_cast<NDIlib_find_instance_t>(h), &n);
    std::string out;
    for (uint32_t i = 0; i < n; i++) {
        out += s[i].p_ndi_name ? s[i].p_ndi_name : "";
        out += '\t';
        out += s[i].p_url_address ? s[i].p_url_address : "";
        out += '\n';
    }
    return bytes(e, out);
}
JNI(void, findDestroy)(JNIEnv*, jobject, jlong h) { find_destroy_(reinterpret_cast<NDIlib_find_instance_t>(h)); }

// --- Envio ---------------------------------------------------------------------
struct Sender {
    NDIlib_send_instance_t ndi;
    std::mutex m;
    std::vector<uint8_t> packet;
    std::vector<float> planar;
};
#define SND(h) reinterpret_cast<Sender*>(h)

JNI(jlong, sendCreate)(JNIEnv* e, jobject, jstring name, jstring groups) {
    Str n(e, name), g(e, groups);
    NDIlib_send_create_t c(n.p, g.orNull(), false, false);
    auto i = send_create_(&c);
    if (!i) return 0;
    auto* s = new Sender();
    s->ndi = i;
    return reinterpret_cast<jlong>(s);
}
JNI(void, sendDestroy)(JNIEnv*, jobject, jlong h) {
    auto* s = SND(h);
    { std::lock_guard<std::mutex> l(s->m); send_destroy_(s->ndi); }
    delete s;
}
JNI(jbyteArray, sendName)(JNIEnv* e, jobject, jlong h) {
    auto* n = send_get_source_name_(SND(h)->ndi);
    std::string o = n && n->p_ndi_name ? n->p_ndi_name : "";
    o += '\t';
    if (n && n->p_url_address) o += n->p_url_address;
    return bytes(e, o);
}
// bits 0..15 = recetores, 16 = program, 17 = preview
JNI(jint, sendStatus)(JNIEnv*, jobject, jlong h) {
    NDIlib_tally_t t;
    t.on_program = t.on_preview = false;
    send_get_tally_(SND(h)->ndi, &t, 0);
    int n = send_get_no_connections_(SND(h)->ndi, 0);
    return (n & 0xffff) | (t.on_program ? 1 << 16 : 0) | (t.on_preview ? 1 << 17 : 0);
}
JNI(jboolean, sendNeedsKeyframe)(JNIEnv*, jobject, jlong h) {
    return keyframe_required_ && keyframe_required_(SND(h)->ndi);
}
static void frame(NDIlib_video_frame_v2_t& f, int w, int h, uint32_t fourcc, int fpsN, int fpsD) {
    f.xres = w; f.yres = h;
    f.FourCC = static_cast<NDIlib_FourCC_video_type_e>(fourcc);
    f.frame_rate_N = fpsN; f.frame_rate_D = fpsD;
    f.picture_aspect_ratio = float(w) / float(h);
    f.frame_format_type = NDIlib_frame_format_type_progressive;
    f.timecode = NDIlib_send_timecode_synthesize;
    f.p_metadata = nullptr;
}
JNI(void, sendUyvy)(JNIEnv* e, jobject, jlong h, jobject buf, jint w, jint hh, jint stride, jint fpsN, jint fpsD) {
    NDIlib_video_frame_v2_t f;
    frame(f, w, hh, NDIlib_FourCC_video_type_UYVY, fpsN, fpsD);
    f.p_data = static_cast<uint8_t*>(e->GetDirectBufferAddress(buf));
    f.line_stride_in_bytes = stride;
    if (f.p_data) send_send_video_v2_(SND(h)->ndi, &f);
}
// Annex B. Os SPS/PPS vão dentro do I-frame e repetidos no "extra data", como o NDI exige.
// Devolve false se o endereço do buffer não for acessível (acontece em Android mais antigos).
JNI(jboolean, sendCompressed)(JNIEnv* e, jobject, jlong h, jobject buf, jint off, jint size, jbyteArray extra,
                          jboolean hevc, jboolean low, jboolean key, jlong ptsUs, jint w, jint hh, jint fpsN, jint fpsD) {
    auto* s = SND(h);
    auto* src = static_cast<uint8_t*>(e->GetDirectBufferAddress(buf));
    if (!src) return false;
    src += off;
    std::vector<uint8_t> x;
    if (key && extra) {
        x.resize(size_t(e->GetArrayLength(extra)));
        e->GetByteArrayRegion(extra, 0, jsize(x.size()), reinterpret_cast<jbyte*>(x.data()));
    }
    bool inlined = !x.empty() && size_t(size) >= x.size() && !memcmp(src, x.data(), x.size());
    size_t pre = inlined ? 0 : x.size(), data = pre + size_t(size);
    std::lock_guard<std::mutex> l(s->m);
    s->packet.resize(sizeof(Packet) + data + x.size());
    auto* p = s->packet.data();
    Packet hd{44, hevc ? HEVC : H264, ptsUs * 10, ptsUs * 10, 0, key ? 1u : 0u, uint32_t(data), uint32_t(x.size())};
    memcpy(p, &hd, sizeof hd); p += sizeof hd;
    if (pre) { memcpy(p, x.data(), pre); p += pre; }
    memcpy(p, src, size_t(size)); p += size;
    if (!x.empty()) memcpy(p, x.data(), x.size());
    NDIlib_video_frame_v2_t f;
    frame(f, w, hh, hevc ? (low ? HEVCL : HEVC) : (low ? H264L : H264), fpsN, fpsD);
    f.p_data = s->packet.data();
    f.data_size_in_bytes = int(s->packet.size());
    send_send_video_v2_(s->ndi, &f);
    return true;
}
JNI(void, sendAudio)(JNIEnv* e, jobject, jlong h, jfloatArray in, jint n, jint ch, jint rate) {
    auto* s = SND(h);
    s->planar.resize(size_t(n) * ch);
    auto* d = static_cast<float*>(e->GetPrimitiveArrayCritical(in, nullptr));
    if (!d) return;
    for (int c = 0; c < ch; c++) for (int i = 0; i < n; i++) s->planar[size_t(c) * n + i] = d[i * ch + c];
    e->ReleasePrimitiveArrayCritical(in, d, JNI_ABORT);
    NDIlib_audio_frame_v3_t a;
    a.sample_rate = rate; a.no_channels = ch; a.no_samples = n;
    a.timecode = NDIlib_send_timecode_synthesize;
    a.FourCC = NDIlib_FourCC_audio_type_FLTP;
    a.p_data = reinterpret_cast<uint8_t*>(s->planar.data());
    a.channel_stride_in_bytes = int(n * sizeof(float));
    a.p_metadata = nullptr;
    send_send_audio_v3_(s->ndi, &a);
}

// --- Receção -------------------------------------------------------------------
#define RCV(h) reinterpret_cast<NDIlib_recv_instance_t>(h)

JNI(jlong, recvCreate)(JNIEnv* e, jobject, jbyteArray name, jstring url, jboolean compressed, jboolean low) {
    std::string n(size_t(e->GetArrayLength(name)), 0);
    e->GetByteArrayRegion(name, 0, jsize(n.size()), reinterpret_cast<jbyte*>(&n[0]));
    Str u(e, url);
    NDIlib_recv_create_v3_t c;
    c.source_to_connect_to.p_ndi_name = n.empty() ? nullptr : n.c_str();
    c.source_to_connect_to.p_url_address = u.orNull();
    c.color_format = compressed ? static_cast<NDIlib_recv_color_format_e>(COMPRESSED_V3_AUDIO)
                                : NDIlib_recv_color_format_UYVY_RGBA;
    c.bandwidth = low ? NDIlib_recv_bandwidth_lowest : NDIlib_recv_bandwidth_highest;
    c.allow_video_fields = false;
    c.p_ndi_recv_name = "NDI-AIO";
    return reinterpret_cast<jlong>(recv_create_v3_(&c));
}
JNI(void, recvDestroy)(JNIEnv*, jobject, jlong h) { recv_destroy_(RCV(h)); }

static int unpack(JNIEnv* e, const uint8_t* p, int total, jobject buf, jint* v, int at) {
    Packet hd;
    if (total < int(sizeof hd)) return 0;
    memcpy(&hd, p, sizeof hd);
    size_t head = hd.version >= sizeof hd ? hd.version : sizeof hd;
    size_t n = size_t(hd.data_size) + hd.extra_size;
    if (head + n > size_t(total) || jlong(n) > e->GetDirectBufferCapacity(buf)) return 0;
    memcpy(e->GetDirectBufferAddress(buf), p + head, n);
    v[at] = jint(hd.flags & 1); v[at + 1] = jint(hd.data_size); v[at + 2] = jint(hd.extra_size);
    return 1;
}
// 0 = nada, 1 = UYVY na textura, 2 = RGBA na textura, 3 = H.264, 4 = HEVC, 5 = SpeedHQ comprimido
// info: w, h, fpsN, fpsD, texW, texH, key, dataSize, extraSize
JNI(jint, recvVideo)(JNIEnv* e, jobject, jlong h, jint tex, jobject buf, jintArray info, jint timeout) {
    NDIlib_video_frame_v2_t f;
    if (recv_capture_v3_(RCV(h), &f, nullptr, nullptr, uint32_t(timeout)) != NDIlib_frame_type_video) return 0;
    jint v[9] = {f.xres, f.yres, f.frame_rate_N, f.frame_rate_D, 0, 0, 0, 0, 0};
    auto fc = uint32_t(f.FourCC);
    int r = 0;
    if (fc == H264 || fc == H264L || fc == HEVC || fc == HEVCL) {
        if (unpack(e, f.p_data, f.data_size_in_bytes, buf, v, 6)) r = (fc == H264 || fc == H264L) ? 3 : 4;
    } else if (((fc >> 8) & 0xff) == 'H' || ((fc >> 8) & 0xff) == 'h') {
        r = 5;
    } else if (f.p_data) {
        bool uyvy = fc == uint32_t(NDIlib_FourCC_video_type_UYVY) || fc == uint32_t(NDIlib_FourCC_video_type_UYVA);
        int tw = uyvy ? (f.xres + 1) / 2 : f.xres;
        v[4] = tw; v[5] = f.yres;
        glBindTexture(GL_TEXTURE_2D, GLuint(tex));
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        glPixelStorei(GL_UNPACK_ROW_LENGTH, f.line_stride_in_bytes / 4);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, tw, f.yres, 0, GL_RGBA, GL_UNSIGNED_BYTE, f.p_data);
        glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
        r = uyvy ? 1 : 2;
    }
    recv_free_video_v2_(RCV(h), &f);
    e->SetIntArrayRegion(info, 0, 9, v);
    return r;
}
// >0 = nº de amostras (PCM estéreo intercalado em out), -1 = AAC em buf, 0 = nada
// info: rate, channels, key, dataSize, extraSize
JNI(jint, recvAudio)(JNIEnv* e, jobject, jlong h, jfloatArray out, jobject buf, jintArray info, jint timeout) {
    NDIlib_audio_frame_v3_t a;
    if (recv_capture_v3_(RCV(h), nullptr, &a, nullptr, uint32_t(timeout)) != NDIlib_frame_type_audio) return 0;
    jint v[5] = {a.sample_rate, a.no_channels, 0, 0, 0};
    int r = 0;
    if (uint32_t(a.FourCC) == uint32_t(NDIlib_FourCC_audio_type_FLTP)) {
        int n = std::min<int>(a.no_samples, e->GetArrayLength(out) / 2);
        if (auto* d = static_cast<float*>(e->GetPrimitiveArrayCritical(out, nullptr))) {
            auto* L = reinterpret_cast<float*>(a.p_data);
            auto* R = a.no_channels > 1 ? reinterpret_cast<float*>(a.p_data + a.channel_stride_in_bytes) : L;
            for (int i = 0; i < n; i++) { d[2 * i] = L[i]; d[2 * i + 1] = R[i]; }
            e->ReleasePrimitiveArrayCritical(out, d, 0);
            r = n;
        }
    } else if (uint32_t(a.FourCC) == AAC) {
        if (unpack(e, a.p_data, a.data_size_in_bytes, buf, v, 2)) r = -1;
    }
    recv_free_audio_v3_(RCV(h), &a);
    e->SetIntArrayRegion(info, 0, 5, v);
    return r;
}
JNI(void, recvTally)(JNIEnv*, jobject, jlong h, jboolean pgm, jboolean pvw) {
    NDIlib_tally_t t;
    t.on_program = pgm; t.on_preview = pvw;
    recv_set_tally_(RCV(h), &t);
}
JNI(void, recvRequestKeyframe)(JNIEnv*, jobject, jlong h) { if (request_keyframe_) request_keyframe_(RCV(h)); }
JNI(jint, recvConnections)(JNIEnv*, jobject, jlong h) { return recv_get_no_connections_(RCV(h)); }
JNI(jlong, recvDropped)(JNIEnv*, jobject, jlong h) {
    NDIlib_recv_performance_t t, d;
    memset(&t, 0, sizeof t); memset(&d, 0, sizeof d);
    recv_get_performance_(RCV(h), &t, &d);
    return jlong(d.video_frames);
}
JNI(jboolean, ptzSupported)(JNIEnv*, jobject, jlong h) { return recv_ptz_is_supported_(RCV(h)); }
JNI(void, ptzMove)(JNIEnv*, jobject, jlong h, jfloat pan, jfloat tilt) { recv_ptz_pan_tilt_speed_(RCV(h), pan, tilt); }
JNI(void, ptzZoom)(JNIEnv*, jobject, jlong h, jfloat z) { recv_ptz_zoom_speed_(RCV(h), z); }
JNI(void, ptzPreset)(JNIEnv*, jobject, jlong h, jint n, jboolean store) {
    if (store) recv_ptz_store_preset_(RCV(h), n); else recv_ptz_recall_preset_(RCV(h), n, 1.0f);
}
JNI(void, ptzAutoFocus)(JNIEnv*, jobject, jlong h) { recv_ptz_auto_focus_(RCV(h)); }
