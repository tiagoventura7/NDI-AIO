// Ferramenta de teste: emissor ou recetor NDI num PC Linux, para validar a app no emulador.
//   ndi_host send <nome>                    barras com som
//   ndi_host recv <ip:porta> <s> <ficheiro> [comprimido]
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <map>
#include <string>
#include <thread>
#include <vector>
#include "../app/src/main/cpp/ndi/Processing.NDI.Lib.h"

int main(int argc, char** argv) {
    setvbuf(stdout, nullptr, _IOLBF, 0);
    if (!NDIlib_initialize()) return 1;
    printf("%s\n", NDIlib_version());
    std::string mode = argv[1];
    if (mode == "send") {
        NDIlib_send_create_t c(argv[2], nullptr, true, false);
        auto s = NDIlib_send_create(&c);
        const int W = 1280, H = 720;
        std::vector<uint8_t> f(W * H * 2);
        const uint8_t bars[8][3] = {{235,128,128},{219,16,138},{188,154,16},{173,42,26},{78,214,230},{63,102,240},{32,240,118},{16,128,128}};
        std::vector<float> a(1600 * 2);
        for (long n = 0;; n++) {
            for (int y = 0; y < H; y++) for (int x = 0; x < W; x += 2) {
                auto* b = bars[x * 8 / W]; auto* p = &f[(y * W + x) * 2];
                bool ball = y < 80 && std::abs(x - int(n * 8 % W)) < 40; // quadrado em movimento, no topo
                p[0] = ball ? 128 : b[1]; p[1] = p[3] = ball ? 235 : b[0]; p[2] = ball ? 128 : b[2];
            }
            NDIlib_video_frame_v2_t v(W, H, NDIlib_FourCC_video_type_UYVY, 30000, 1000);
            v.p_data = f.data(); v.line_stride_in_bytes = W * 2;
            for (int i = 0; i < 1600; i++) a[i] = a[1600 + i] = 0.2f * std::sin((n * 1600 + i) * 2 * M_PI * 440 / 48000);
            NDIlib_audio_frame_v3_t au; au.sample_rate = 48000; au.no_channels = 2; au.no_samples = 1600;
            au.p_data = reinterpret_cast<uint8_t*>(a.data()); au.channel_stride_in_bytes = 1600 * 4;
            NDIlib_send_send_audio_v3(s, &au);
            NDIlib_send_send_video_v2(s, &v);
            if (n % 60 == 0) printf("recetores=%d\n", NDIlib_send_get_no_connections(s, 0));
        }
    }
    bool comp = argc > 5;
    NDIlib_recv_create_v3_t c;
    c.source_to_connect_to.p_url_address = argv[2];
    c.color_format = comp ? static_cast<NDIlib_recv_color_format_e>(302) : NDIlib_recv_color_format_UYVY_BGRA;
    auto r = NDIlib_recv_create_v3(&c);
    NDIlib_tally_t t; t.on_program = true; t.on_preview = false;
    NDIlib_recv_set_tally(r, &t);
    auto end = std::chrono::steady_clock::now() + std::chrono::seconds(atoi(argv[3]));
    std::map<std::string, int> seen; int audio = 0, meta = 0; long bytes = 0; float peak = 0; bool saved = false;
    FILE* raw = comp ? fopen(argv[4], "wb") : nullptr;
    while (std::chrono::steady_clock::now() < end) {
        NDIlib_video_frame_v2_t v; NDIlib_audio_frame_v3_t a; NDIlib_metadata_frame_t m;
        switch (NDIlib_recv_capture_v3(r, &v, &a, &m, 200)) {
            case NDIlib_frame_type_video: {
                char k[64]; snprintf(k, sizeof k, "%.4s %dx%d @%d/%d", reinterpret_cast<char*>(&v.FourCC), v.xres, v.yres, v.frame_rate_N, v.frame_rate_D);
                int n = ++seen[k];
                if (comp && (k[0] | 32) != 's') { // só H.264/HEVC: cabeçalho de 44 bytes + dados
                    uint32_t sz; memcpy(&sz, v.p_data + 36, 4); bytes += sz; if (raw) fwrite(v.p_data + 44, 1, sz, raw);
                } else if (!comp && n == 60 && !saved) {
                    saved = true; FILE* f = fopen(argv[4], "wb");
                    for (int y = 0; y < v.yres; y++) fwrite(v.p_data + y * v.line_stride_in_bytes, 1, v.xres * 2, f);
                    fclose(f); printf("guardado %d %d\n", v.xres, v.yres);
                }
                NDIlib_recv_free_video_v2(r, &v); break;
            }
            case NDIlib_frame_type_audio:
                audio++; for (int i = 0; i < a.no_samples; i++) peak = std::fmax(peak, std::fabs(reinterpret_cast<float*>(a.p_data)[i]));
                NDIlib_recv_free_audio_v3(r, &a); break;
            case NDIlib_frame_type_metadata: meta++; NDIlib_recv_free_metadata(r, &m); break;
            default: break;
        }
    }
    for (auto& k : seen) printf("video %s : %d\n", k.first.c_str(), k.second);
    printf("audio=%d pico=%.3f meta=%d bytes=%ld ligacoes=%d\n", audio, peak, meta, bytes, NDIlib_recv_get_no_connections(r));
    if (raw) fclose(raw);
    NDIlib_recv_destroy(r);
}
