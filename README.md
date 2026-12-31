# NDI-AIO

App Android que transforma o telemóvel numa câmara NDI® e também mostra as fontes NDI da rede.
Funciona em qualquer telemóvel com Android 8 ou superior.

**[Descarregar o APK](https://github.com/tiagoventura7/NDI-AIO/releases)**

| Câmara no ar | Fontes na rede | A ver uma fonte | Definições |
|---|---|---|---|
| ![Câmara](docs/prints/camara.png) | ![Fontes](docs/prints/fontes.png) | ![Visualizador](docs/prints/visor.png) | ![Definições](docs/prints/definicoes.png) |

![Ecrã inteiro](docs/prints/ecra-inteiro.png)

![Câmara na horizontal](docs/prints/horizontal.png)

## Câmara

- NDI HX em H.264 ou HEVC (codificação por hardware), ou NDI High Bandwidth
- 540p, 720p, 1080p, 1440p e 4K, a 24, 25, 30, 50 ou 60 fps (o que a câmara do telemóvel permitir)
- Vertical ou horizontal; pode rodar-se durante a emissão, ou fixar a orientação nas definições
- Zoom, foco automático, por toque ou manual, exposição, balanço de brancos, bloqueio AE/AF, luz, espelho e grelha
- Ecrã inteiro com os comandos por cima da imagem, ou modo reduzido
- Microfone interno, placas e microfones USB, ou Bluetooth, com escolha de canais, ganho e medidor
- Tally de Program e Preview em destaque (e no flash, se quiseres), número de recetores, fps e débito
- Emissão em segundo plano e modo de ecrã preto

## Ecrã

- Transmite o ecrã do telemóvel por NDI, também com outras apps abertas
- Som do telemóvel (Android 10 ou superior) ou do microfone
- Enviado em 16:9 horizontal fixo, ou com o formato do próprio ecrã

![Transmitir ecrã](docs/prints/ecra.png)

## Vídeos

- Reproduz vídeos do telemóvel e envia-os por NDI, com som sincronizado
- Lista com vários vídeos, repetição e barra de tempo; o som no telemóvel pode ser silenciado sem afetar o NDI
- Aceita vídeos partilhados de outras apps

![Vídeos](docs/prints/videos.png)

## Saída RTMP

- Em *Definições → Vídeo → Saída* escolhe-se NDI, RTMP ou os dois ao mesmo tempo; funciona com a câmara, o ecrã e os vídeos
- YouTube, Twitch, Facebook ou outro servidor RTMP/RTMPS, com botão para testar a ligação
- Resolução própria, débito de vídeo e de som, intervalo entre keyframes e débito adaptativo
- Vídeo H.264 e som AAC; volta a ligar sozinha se a rede falhar

![Saída RTMP](docs/prints/rtmp.png)

## Fontes

- Descoberta automática, por endereço IP ou por Discovery Server, com grupos
- Abre NDI High Bandwidth, HX2 e HX3 (H.264/HEVC, som AAC)
- Som com escolha de saída (incluindo USB), qualidade proxy, encher ecrã, tally e PTZ com Presets

## Formatos e licença do NDI HX

| Formato | Largura de banda em 1080p30 | Limite |
|---|---|---|
| HX · H.264 | cerca de 12 Mbps | 30 minutos por emissão sem Vendor ID |
| HX · HEVC | cerca de 8 Mbps | 30 minutos por emissão sem Vendor ID |
| NDI High Bandwidth | cerca de 100 Mbps ou mais | não usa o modo de teste do HX |

O NDI HX faz parte do NDI Advanced SDK. Sem Vendor ID, a biblioteca corre em modo de desenvolvimento, com limite de 30 minutos.
O Vendor ID pede-se à Vizrt NDI (licensing@ndi.video) e escreve-se em *Definições → Licença NDI HX*.
Ver HX de outras câmaras também depende deste modo.

## Se não aparecerem fontes

1. O telemóvel e o computador têm de estar na mesma rede (de preferência Wi-Fi de 5 ou 6 GHz).
2. Algumas redes isolam os clientes ou bloqueiam mDNS: toca em **+** e escreve o IP do computador.
3. No Windows, permite o NDI na firewall.

## Atualizações

Ao abrir, a app procura uma versão nova neste repositório e pergunta se queres atualizar.
Também podes procurar em *Definições → Acerca*. O ficheiro é verificado (SHA-256) e a instalação é sempre confirmada no Android.

## Compilar

`./gradlew assembleRelease` (JDK 17, Android SDK 36 e NDK). O GitHub Actions compila cada alteração, testa-a em emuladores
com Android 11 e 16 contra um NDI independente em Linux, e publica o APK em cada etiqueta `v*`.

A `libndi.so` oficial (NDI SDK para Android 5.6.1) vem do pacote [devolay](https://github.com/WalkerKnapp/devolay) no Maven Central.
Os cabeçalhos em `app/src/main/cpp/ndi` têm licença MIT da Vizrt NDI AB.

NDI® é uma marca registada da Vizrt NDI AB. [ndi.video](https://ndi.video/). Projeto independente, sem ligação à Vizrt.
