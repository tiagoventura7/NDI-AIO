"""Percorre a app no emulador e valida-a contra um NDI independente no PC (Linux)."""
import shutil, os, re, subprocess as sp, sys, time, threading
PKG = "com.tiagoventura.ndiaio"; os.makedirs("shots", exist_ok=True); bad = []

def sh(*a, t=60):
    try: return sp.run(a, capture_output=True, text=True, timeout=t, errors="replace").stdout
    except sp.TimeoutExpired as e: return (e.stdout or b"").decode(errors="replace") if isinstance(e.stdout, bytes) else (e.stdout or "")
def adb(*a, **k): return sh("adb", *a, **k)
def shot(n):
    with open(f"shots/{n}.png", "wb") as f: sp.run(["adb", "exec-out", "screencap", "-p"], stdout=f, timeout=40)
def ui():
    adb("shell", "uiautomator dump /sdcard/u.xml"); return adb("shell", "cat /sdcard/u.xml")
def tap(name, tries=6, must=True, exact=False):
    for _ in range(tries):
        for m in re.finditer(r'<node [^>]*>', ui()):
            n = m.group(0)
            if re.search(r'(text|content-desc)="%s"' % (re.escape(name) if exact else '[^"]*' + re.escape(name) + '[^"]*'), n):
                x = list(map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', n).groups()))
                adb("shell", f"input tap {(x[0]+x[2])//2} {(x[1]+x[3])//2}"); time.sleep(1.5); return True
        time.sleep(1.5)
    if must: check(f"botão '{name}'", False)
    return False
def log(): return adb("logcat", "-d", "-s", "NDI-AIO:*", "AndroidRuntime:E", "ndi:*")
def check(n, ok, extra=""):
    print(("OK    " if ok else "FALHA ") + n, extra, flush=True)
    if not ok: bad.append(n)
def last(pat):
    m = re.findall(pat, log()); return m[-1] if m else None
def prefs(**k):
    adb("shell", f"am force-stop {PKG}")
    x = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>"
    for a, v in k.items():
        x += f'<int name="{a}" value="{v}"/>' if type(v) is int else f'<boolean name="{a}" value="{str(v).lower()}"/>' if type(v) is bool else f'<string name="{a}">{v}</string>'
    open("/tmp/s.xml", "w").write(x + "</map>")
    d = f"/data/data/{PKG}/shared_prefs"
    adb("push", "/tmp/s.xml", "/data/local/tmp/s.xml")
    adb("shell", f"mkdir -p {d}; cp /data/local/tmp/s.xml {d}/settings.xml; chown -R $(stat -c %u:%g /data/data/{PKG}) {d}; restorecon -R {d}")
def launch():
    adb("logcat", "-c"); adb("shell", f"am start -W -n {PKG}/.MainActivity"); time.sleep(6)

adb("root"); time.sleep(4); adb("wait-for-device")
sdk = adb("shell", "getprop ro.build.version.sdk").strip(); print("API", sdk)
if int(sdk) < 33: # sem idioma por app: muda o do sistema
    adb("shell", "setprop persist.sys.locale pt-PT; setprop sys.boot_completed 0; stop; start"); time.sleep(20)
    for _ in range(60):
        if adb("shell", "getprop sys.boot_completed").strip() == "1": break
        time.sleep(2)
    time.sleep(15); adb("shell", "input keyevent 82")
print(adb("install", "-r", "-g", sys.argv[1], t=200))
adb("shell", f"cmd locale set-app-locales {PKG} --user 0 --locales pt-PT")
adb("shell", "settings put system accelerometer_rotation 0; settings put system user_rotation 0")

# Só TCP: a rede do emulador (NAT) não deixa passar o UDP do NDI
os.makedirs("cfg", exist_ok=True); open("cfg/ndi-config.v1.json", "w").write('{"ndi":{"rudp":{"send":{"enable":false},"recv":{"enable":false}},"unicast":{"send":{"enable":false},"recv":{"enable":false}}}}')
os.environ["NDI_CONFIG_DIR"] = os.path.abspath("cfg")
adb("shell", "settings put secure immersive_mode_confirmations confirmed; wm size 1080x2340; wm density 450"); time.sleep(3) # como o S25 Ultra
send = sp.Popen(["./ndi_host", "send", "Barras Teste"], stdout=open("send.log", "w"))
def host_recv(tag, port=5961):
    adb("forward", f"tcp:{port+1000}", f"tcp:{port}")
    threading.Timer(6, lambda: shot(f"{tag}-3recetor")).start()
    a = sh("./ndi_host", "recv", f"127.0.0.1:{port+1000}", "12", f"shots/{tag}.uyvy", t=40); print(a)
    b = sh("./ndi_host", "recv", f"127.0.0.1:{port+1000}", "8", f"shots/{tag}.bin", "comp", t=40); print(b)
    return a, b

def stream(tag, **p):
    print(f"\n===== {tag} {p}", flush=True)
    prefs(source="Camara", machine="S25-TESTE", ips="10.0.2.2", height=720, fps=30, **p)
    launch(); shot(f"{tag}-1camara"); tap("Iniciar emissão"); time.sleep(14); shot(f"{tag}-2noar")
    f = last(r"envio fps=([\d.,]+) mbps=([\d.,]+)")
    check(f"{tag}: envia", bool(f) and float(f[0].replace(",", ".")) > 1, str(f))
    print(adb("shell", "cat /proc/net/tcp /proc/net/tcp6 | grep ' 0A '")[:900])
    print("\n".join(x[33:400] for x in log().splitlines() if "pacote" in x or "encoder" in x or "proxy:" in x))
    a, b = host_recv(tag)
    check(f"{tag}: PC recebe vídeo", "video " in a or "video " in b)
    tap("Fontes"); time.sleep(6); shot(f"{tag}-4fontes")
    x = ui(); check(f"{tag}: descobre a própria fonte", "Camara" in x); check(f"{tag}: descobre fonte do PC", "Barras Teste" in x)
    if tap("Camara", must=False):
        time.sleep(9); shot(f"{tag}-5visor"); r = last(r"receção View\((.*)\)"); print(r)
        check(f"{tag}: mostra a própria fonte", bool(r) and "playing=true" in r)
        adb("shell", "input keyevent BACK"); time.sleep(2)
    tap("Câmara"); tap("Parar emissão"); time.sleep(2); shot(f"{tag}-7parado")
    check(f"{tag}: sem falhas", "FATAL" not in log())

# ---- RTMP: o PC faz de servidor (ffmpeg) e guarda o que recebe
def serve(name, port=1935):
    return sp.Popen(["ffmpeg", "-v", "error", "-y", "-listen", "1", "-i", f"rtmp://0.0.0.0:{port}/live/chave", "-c", "copy", f"/tmp/{name}.flv"], stdin=sp.DEVNULL, stdout=sp.DEVNULL, stderr=sp.DEVNULL)
def got(name):
    o = sh("ffprobe", "-v", "error", "-count_frames", "-show_entries", "stream=codec_name,width,height,nb_read_frames,sample_rate,channels", "-of", "compact=p=0", f"/tmp/{name}.flv"); print(name, o)
    sp.run(["ffmpeg", "-v", "error", "-y", "-i", f"/tmp/{name}.flv", "-vf", "select=gte(n\\,20)", "-frames:v", "1", f"shots/{name}.png"])
    err = sp.run(["ffmpeg", "-v", "error", "-i", f"/tmp/{name}.flv", "-f", "null", "-"], capture_output=True, text=True).stderr; print("   erros ao descodificar:", err[:300] or "nenhum")
    v = re.search(r"codec_name=h264.*?width=(\d+).*?height=(\d+).*?nb_read_frames=(\d+)", o); a = re.search(r"codec_name=aac.*?nb_read_frames=(\d+)", o)
    return (int(v[1]), int(v[2]), int(v[3])) if v else None, int(a[1]) if a else 0
def rprefs(**k):
    x = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>" + "".join(f'<int name="{a}" value="{v}"/>' if type(v) is int else f'<string name="{a}">{v}</string>' for a, v in k.items()) + "</map>"
    open("/tmp/r.xml", "w").write(x); d = f"/data/data/{PKG}/shared_prefs"; adb("push", "/tmp/r.xml", "/data/local/tmp/r.xml")
    adb("shell", f"mkdir -p {d}; cp /data/local/tmp/r.xml {d}/rtmp.xml; chown -R $(stat -c %u:%g /data/data/{PKG}) {d}; restorecon -R {d}")
def rtmp_tests():
    print("\n===== rtmp", flush=True); base = dict(source="Camara", machine="S25-TESTE", height=720, fps=30, format="H264")
    launch(); tap("Definições", exact=True); time.sleep(1); shot("t0-ndi"); tap("NDI + RTMP", exact=True); time.sleep(1); shot("t1-saida")
    adb("shell", "input swipe 500 1900 500 900 400"); time.sleep(1); shot("t2-opcoes"); adb("shell", "input swipe 500 1900 500 700 400"); time.sleep(1); shot("t3-opcoes")
    # Só RTMP
    prefs(ndi=False, rtmpOn=True, **base); rprefs(service="CUSTOM", url="rtmp://10.0.2.2/live", key="chave"); s = serve("rt1"); time.sleep(1)
    launch(); tap("Iniciar emissão"); time.sleep(14); shot("t4-so-rtmp"); print(last(r"(NO AR .*)"), last(r"(rtmp .*)")); check("rtmp: ligado", "rtmp ligado" in log())
    # Rodar a meio: o tamanho não muda
    adb("emu", "rotate"); time.sleep(5); shot("t5-rodado")
    for _ in range(3): adb("emu", "rotate"); time.sleep(2)
    # Queda do servidor: volta a ligar sozinha
    s.kill(); s.wait(); time.sleep(4); shot("t6-queda"); check("rtmp: avisa da queda", "a tentar de novo" in ui())
    s = serve("rt2"); time.sleep(22); shot("t7-voltou"); tap("Parar emissão"); time.sleep(3); s.kill()
    v, a = got("rt1"); check("rtmp: imagem no servidor", bool(v) and v[:2] == (720, 1280) and v[2] > 20, str(v)); check("rtmp: som no servidor", a > 200, str(a))
    v, a = got("rt2"); check("rtmp: volta a ligar sozinha", bool(v) and v[2] > 10 and a > 50, f"{v} {a}")
    # NDI e RTMP ao mesmo tempo, com um vídeo com som
    prefs(ndi=True, rtmpOn=True, **base); rprefs(service="CUSTOM", url="rtmp://10.0.2.2/live/chave", key="", height=540); s = serve("rt3"); time.sleep(1)
    launch(); tap("Iniciar emissão"); time.sleep(8); a_, b_ = host_recv("t8"); tap("Parar emissão"); time.sleep(3); s.kill()
    v, a = got("rt3"); check("NDI + RTMP: NDI chega", "video " in b_); check("NDI + RTMP: RTMP chega a 540p", bool(v) and v[:2] == (540, 960) and v[2] > 20, str(v))
    # Sem chave e com servidor desligado
    rprefs(service="YOUTUBE", key=""); prefs(ndi=False, rtmpOn=True, **base); launch(); tap("Iniciar emissão"); time.sleep(2); shot("t9-sem-chave"); check("rtmp: avisa que falta a chave", "Falta o servidor" in ui())
    rprefs(service="YOUTUBE", key="chave-invalida-de-teste"); prefs(ndi=False, rtmpOn=True, **base); launch(); tap("Definições", exact=True); adb("shell", "input swipe 500 1900 500 700 400"); time.sleep(1); adb("shell", "input swipe 500 1500 500 1000 400"); time.sleep(1)
    if tap("Testar ligação", must=False): time.sleep(12); shot("t10-teste"); print("YouTube:", re.findall(r'text="([^"]*(?:servidor|segura|Endere)[^"]*)"', ui()))
    adb("shell", f"rm -f /data/data/{PKG}/shared_prefs/rtmp.xml"); check("rtmp: sem falhas", "FATAL" not in log())
rtmp_tests()

def antes():
    # ---- Atualização: uma versão antiga encontra a do GitHub, transfere-a e instala-a
    def ver(): m = re.search(r"versionName=(\S+)", adb("shell", f"dumpsys package {PKG}")); return m and m.group(1)
    print("\n===== atualização", flush=True)
    adb("uninstall", PKG); adb("install", "-g", "old.apk", t=200); adb("shell", f"cmd locale set-app-locales {PKG} --user 0 --locales pt-PT"); adb("shell", f"appops set {PKG} REQUEST_INSTALL_PACKAGES allow")
    print("antes:", ver()); launch(); time.sleep(4); shot("u1-pergunta"); a = last(r"(atualização: .*)"); print(a)
    if a and "HTTP 403" in a: print("GitHub limitou os pedidos deste servidor: teste saltado")
    else:
        check("atualização: pergunta ao abrir", "Queres atualizar" in ui())
        adb("shell", "svc wifi enable"); tap("Atualizar"); time.sleep(12); shot("u2-instalar"); print(last(r"(instalador: .*)"))
        check("atualização: transfere e chama o instalador", "instalador: -1" in log())
        tap("Instalar", tries=1, must=False) or tap("Update", tries=2, must=False) or tap("Install", tries=2, must=False) or tap("Instalar", tries=2, must=False); time.sleep(12); check("atualização: instala", ver() not in (None, "0.0.9")); print("depois:", ver(), last(r"(instalador: .*)")); shot("u3-depois")
    adb("uninstall", PKG); print(adb("install", "-g", sys.argv[1], t=200)); adb("shell", f"cmd locale set-app-locales {PKG} --user 0 --locales pt-PT")

    # ---- Rodar durante a emissão, com a rotação automática do Android desligada
    print("\n===== rodar no ar", flush=True)
    prefs(source="Camara", machine="S25-TESTE", height=720, fps=30, format="H264"); launch(); shot("r1-vertical"); tap("Iniciar emissão"); time.sleep(6)
    for k in range(4):
        adb("emu", "rotate"); time.sleep(6); shot(f"r{k+2}-rodado"); print(k, last(r"(formato \d.*)"), adb("shell", "dumpsys window displays | grep -m1 -oE 'mCurrentRotation=\\S+|mRotation=\\S+'").strip())
    check("rodar no ar muda o formato", "formato 720x1280 -> 1280x720" in log() and "formato 1280x720 -> 720x1280" in log())
    adb("emu", "rotate"); time.sleep(5); a, b = host_recv("r9"); check("depois de rodar o PC recebe", "video " in a or "video " in b); print(b)
    for _ in range(3): adb("emu", "rotate"); time.sleep(3)
    tap("Parar emissão"); check("rodar: sem falhas", "FATAL" not in log())

    # ---- Transmitir o ecrã
    print("\n===== ecrã", flush=True)
    adb("shell", f"appops set {PKG} PROJECT_MEDIA allow")
    def screen(tag, **p):
        prefs(source="Camara", machine="S25-TESTE", height=720, fps=30, **p); launch(); tap("Ecrã", exact=True); time.sleep(1); shot(f"{tag}-1"); tap("Transmitir ecrã por"); time.sleep(3)
        for n in ("Entire screen", "Start now", "Start", "Share screen", "Começar agora", "Iniciar agora"): tap(n, tries=1, must=False) if last(r"NO AR (.*)") is None else None
        time.sleep(6); shot(f"{tag}-2noar"); print(last(r"(NO AR .*)"), last(r"(ecrã \d.*)"), last(r"(som: .*)"))
        adb("shell", "am start -a android.settings.SETTINGS"); time.sleep(4); print(host_recv(tag)[1])
        check(f"{tag}: envia o ecrã", (last(r"envio fps=([\d.,]+)") or "0").replace(",", ".") > "1", str(last(r"envio (.*)")))
    screen("e1", format="H264"); check("ecrã: som do telemóvel", "som: Som do telemóvel" in log() and "ok=true" in log())
    adb("shell", "settings put system accelerometer_rotation 1; am start -a android.settings.SETTINGS"); adb("emu", "rotate"); time.sleep(7); print(last(r"(ecrã \d+x.*)")); print(host_recv("e1r")[1]); 
    for _ in range(3): adb("emu", "rotate"); time.sleep(2)
    adb("shell", "settings put system accelerometer_rotation 0; settings put system user_rotation 0"); launch(); shot("e1-3"); tap("Câmara", exact=True); time.sleep(2); shot("e1-4camara")
    screen("e2", format="FULL", follow=True); check("ecrã: sem falhas", "FATAL" not in log())

if "[rtmp]" not in os.environ.get("MSG", ""): antes()

# ---- Vídeos
print("\n===== vídeos", flush=True)
for n in ("barras.mp4", "vertical.mp4"):
    adb("push", f"tools/{n}", f"/sdcard/Movies/{n}"); adb("shell", f"am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Movies/{n}"); adb("shell", f"content call --method scan_file --uri content://media --arg /sdcard/Movies/{n}")
print(adb("shell", "content call --uri content://media/ --method scan_volume --arg external_primary")); time.sleep(20); q = adb("shell", "content query --uri content://media/external/video/media --projection _id:_display_name"); print(q)
ids = re.findall(r"_id=(\d+), _display_name=(\S+)", q)
prefs(source="Camara", machine="S25-TESTE", height=720, fps=30, format="H264", rtmpOn=True); rprefs(service="CUSTOM", url="rtmp://10.0.2.2/live", key="chave"); adb("logcat", "-c")
launch(); tap("Vídeos", exact=True); shot("v0-vazio")
for n in ("barras.mp4", "vertical.mp4"):
    tap("Ficheiros", exact=True); time.sleep(3); shot("v0-" + n[:4]); tap(n, exact=True); time.sleep(4)
    m = re.search(r'text="%s"[^>]*bounds="\[(\d+),(\d+)\]' % re.escape(n), ui()) if "Emitir" not in ui() else None
    if m: adb("shell", f"input tap {int(m[1]) + 60} {int(m[2]) - 250}"); time.sleep(4) # Android 11: só a miniatura reage
print("\n".join(l[33:300] for l in log().splitlines() if "vídeo:" in l))
x = ui(); check("vídeos: na lista", "barras.mp4" in x and "vertical.mp4" in x); tap("Reproduzir", exact=True, tries=2, must=False); shot("v1-lista"); x = ui(); check("vídeos: a tocar", "Pausa" in x)
srv = serve("rt4"); time.sleep(1); tap("Emitir vídeo por NDI"); time.sleep(6); a, b = host_recv("v2"); print(last(r"(NO AR .*)")); check("vídeos: PC recebe imagem", "video " in b)
m = re.search(r"pico=([\d.]+)", a + b); check("vídeos: PC recebe som", bool(m) and max(map(float, re.findall(r"pico=([\d.]+)", a + b))) > 0.02, a[-160:])
adb("emu", "rotate"); time.sleep(5); shot("v3-horizontal")
for _ in range(3): adb("emu", "rotate"); time.sleep(2)
tap("Parar emissão"); time.sleep(3); srv.kill(); print("rtmp:", got("rt4"))
def times(kind):
    f = ["-vf", "crop=iw/4:ih/2:iw/8:ih/4,blackdetect=d=0.2:pix_th=0.5", "-an"] if kind == "v" else ["-af", "silencedetect=n=-30dB:d=0.3", "-vn"]
    e = sp.run(["ffmpeg", "-hide_banner", "-i", "/tmp/rt4.flv", *f, "-f", "null", "-"], capture_output=True, text=True).stderr
    return [float(t) for t in re.findall(r"black_end:([\d.]+)" if kind == "v" else r"silence_end: ([\d.]+)", e)]
if shutil.which("ffmpeg") and os.path.exists("/tmp/rt4.flv"):
    f, s_ = times("v"), times("a"); d = sorted(min((y - z for z in f), key=abs) for y in s_) if f and s_ else []
    print("clarões", f, "\napitos ", s_, "\ndiferença som-imagem (s):", [round(q, 3) for q in d])
    if d: check("RTMP: som certo com a imagem", abs(d[len(d) // 2]) < 0.2, f"mediana {d[len(d)//2]:.3f} s")
check("vídeos: sem falhas", "FATAL" not in log())

def resto():
    stream("hx", format="H264")
    stream("full", format="FULL")
    # Receção de uma fonte do PC sem passar pelo NAT do emulador (adb reverse)
    print("\n===== PC -> app", flush=True)
    prefs(source="Camara", machine="S25-TESTE", ips="127.0.0.1", height=720, fps=30, format="H264")
    for q in (5960, 5961): adb("reverse", f"tcp:{q}", f"tcp:{q}")
    launch(); tap("Fontes"); time.sleep(6); shot("pc-1fontes")
    if tap("Barras Teste"):
        time.sleep(10); shot("pc-2barras"); r = last(r"receção View\((.*)\)"); print(r)
        check("PC->app: mostra a fonte", bool(r) and "playing=true" in r and "w=1280" in r); check("PC->app: som", bool(r) and "48 kHz" in r)
        tap("Tally"); time.sleep(3); shot("pc-3tally"); tap("Proxy"); time.sleep(8); shot("pc-4proxy"); print(last(r"receção View\((.*)\)"))
        print(open("send.log").read()[-120:])
    adb("reverse", "--remove-all")
    # Ecrã inteiro, tally e som
    print("\n===== ecrã inteiro", flush=True)
    adb("shell", "settings put system accelerometer_rotation 1")
    prefs(source="Camara", machine="S25-TESTE", height=720, fps=30, format="H264")
    launch(); print("\n".join(l[33:300] for l in log().splitlines() if "som:" in l or "entradas" in l)); shot("n1-reduzido"); check("som ativo antes de emitir", "ok=true" in log())
    tap("Áudio"); time.sleep(1); shot("n2-audio"); tap("Ecrã inteiro"); time.sleep(3); tap("Got it", tries=1, must=False); shot("n3-inteiro")
    tap("Áudio"); time.sleep(1); shot("n4-inteiro-audio"); tap("Só canal 1"); tap("Áudio"); check("troca de canais", "canais=1" in log())
    tap("Iniciar emissão"); time.sleep(8); host_recv("n5"); shutil.copy("shots/n5-3recetor.png", "shots/n5-tally.png")
    tap("Encher ecrã"); time.sleep(2); shot("n6-encher"); tap("Encher ecrã"); tap("Esconder comandos"); time.sleep(1); shot("n7-limpo"); adb("shell", "input tap 500 1100"); time.sleep(1)
    check("os comandos voltam", tap("Parar emissão", must=False)); adb("emu", "rotate"); time.sleep(5); shot("n8-horizontal"); tap("Zoom"); time.sleep(1); shot("n9-horizontal-zoom")
    tap("Iniciar emissão"); time.sleep(6); host_recv("n10"); tap("Definições"); time.sleep(1); shot("n11-definicoes"); tap("Câmara"); time.sleep(3); tap("Reduzido"); time.sleep(3); shot("n12-reduzido"); tap("Parar emissão")
    for _ in range(3): adb("emu", "rotate"); time.sleep(2)
    check("ecrã inteiro: sem falhas", "FATAL" not in log())
    # Rotação física: o telemóvel virtual roda mesmo, com o acelerómetro
    for k in range(1, 4):
        adb("emu", "rotate"); time.sleep(3)
        prefs(source="Camara", machine="S25-TESTE", height=720, fps=30, format="FULL"); launch(); time.sleep(4); shot(f"rot{k}")
        print(f"rotação {k}:", last(r"(câmara: .*)"))
        if k == 1:
            tap("Iniciar emissão"); time.sleep(4); print(host_recv("rot")[0]); tap("Fontes"); time.sleep(4); shot("rot-fontes"); tap("Câmara"); tap("Trocar de câmara"); shot("rot-cams"); tap("Frontal"); time.sleep(8); shot("rot-frontal"); f = last(r"envio fps=([\d.,]+)"); check("troca de câmara no ar", bool(f) and float(f.replace(",", ".")) > 1, str(f))
    adb("emu", "rotate"); time.sleep(3)
    check("rotação: sem falhas", "FATAL" not in log())
    prefs(source="Camara", machine="S25-TESTE"); launch(); tap("Definições"); shot("def-1"); adb("shell", "input swipe 500 1800 500 400 300"); time.sleep(1); shot("def-2")
    for i in range(2): adb("shell", "input swipe 500 1800 500 300 200")
    time.sleep(1); shot("def-3")
if not re.search(r"\[(videos|rtmp)\]", os.environ.get("MSG", "")): resto()
send.kill(); print(open("send.log").read()[-300:])
open("shots/log.txt", "w").write(log()[-400000:])
import shutil
for f in os.listdir("shots") if shutil.which("ffmpeg") else []:
    if f.endswith(".uyvy"):
        for w, h in ((1280, 720), (720, 1280)):
            if os.path.getsize(f"shots/{f}") == w * h * 2: sp.run(["ffmpeg", "-v", "error", "-y", "-f", "rawvideo", "-pix_fmt", "uyvy422", "-s", f"{w}x{h}", "-i", f"shots/{f}", "-frames:v", "1", f"shots/pc-{f[:-5]}-{w}.png"])
        os.remove(f"shots/{f}")
    if f.endswith(".bin"):
        print(f, sh("ffprobe", "-v", "error", "-count_frames", "-show_entries", "stream=codec_name,profile,width,height,nb_read_frames", "-of", "csv", f"shots/{f}"))
        sp.run(["ffmpeg", "-v", "error", "-y", "-i", f"shots/{f}", "-vf", "select=gte(n\\,8)", "-frames:v", "1", f"shots/pcc-{f[:-4]}.png"]); os.remove(f"shots/{f}")
print("\nFALHAS:", bad); sys.exit(1 if bad else 0)
