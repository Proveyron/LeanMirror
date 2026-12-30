# LeanMirror 3.3.2 — um APK universal para TV, PC e celular

**LeanMirror espelha a tela e o áudio de qualquer dispositivo Android para outro pela rede Wi-Fi local — 1080p60 de baixa latência, sem Miracast, sem dongle e sem precisar de internet para transmitir.** O mesmo APK roda em todos os aparelhos: cada um mantém um receptor sempre ligado em segundo plano, aparece na lista de dispositivos online e pode transmitir para qualquer outro (celular → TV, celular → celular, TV → celular, PC → TV etc.).

Tudo funciona com uma instalação normal: **sem ADB, sem root, sem opções de desenvolvedor, sem helper de shell ou concessões especiais.** O app usa apenas os prompts padrão do Android (consentimento de captura de tela, captura de microfone/áudio, notificações) e, opcionalmente, a chave normal de acessibilidade para controle remoto.

## Download e início rápido

**Requisitos:** Android 9 (API 28) ou mais recente em todos os dispositivos, conectados à mesma rede Wi-Fi/LAN. Testado em uma TV box H96 Max X3 (Android 9) e celulares Android (POCO/Galaxy S24 Ultra).

1. Baixe **`LeanMirror-3.3.2-universal.apk`** do [latest release](https://github.com/Proveyron/LeanMirror/releases/latest) ou do [Android Hub](https://proveyron.vercel.app/) (também em `dist\`). Para Windows, baixe **`LeanMirror-3.3.1-windows-x64.zip`** na release `v3.3.2` (pasta autocontida com `LeanMirror.exe`; requer FFmpeg no `PATH`).
2. Instale o **mesmo APK** em cada dispositivo que for participar (TV, celular, tablet ou PC Android) e abra o LeanMirror uma vez. O receptor fica ativo em segundo plano, inicia na inicialização do sistema e após atualizações — não é preciso deixar o app aberto para receber.
3. Na página principal de qualquer aparelho, **todos os dispositivos online aparecem como cartões** (inclusive este aparelho, marcado com um ponto verde no canto) com **ícone, nome, IP e modelo**. Toque em um deles para transmitir a tela deste dispositivo para ele. Ou **arraste um cartão sobre outro** para fazer o aparelho arrastado transmitir para o destino (ex.: arraste a TV box sobre o Windows e a TV transmite para o PC; arraste o Windows sobre o celular e o PC transmite para o celular) — tudo pela mesma interface, em qualquer instância.
4. Aceite o pedido de captura de tela + áudio do Android. O dispositivo que recebe abre a transmissão em tela cheia automaticamente.
5. Para parar, toque em **Parar** no cartão de status (ou use **Parar espelhamento** na notificação / bloco Configurações rápidas). Para encerrar quem está recebendo, saia do app (Home/Voltar).

Não há diferença de papel entre TV, celular ou PC: todos usam a mesma página e podem enviar ou receber. Se um dispositivo não aparecer na rede, abra a **engrenagem** no canto superior direito → **Conexão manual** e digite o IP dele.

### Engrenagem (todas as configurações)

O ícone de engrenagem fica fixo no canto superior direito da página principal e abre todas as opções:

- **Este dispositivo:** nome exibido para os outros aparelhos, IP e modelo.
- **Conexão manual:** IP + **Transmitir para este IP**.
- **Qualidade:** **Modo jogo** (24 Mbps, piso 18 Mbps) ou **Filme** (padrão, 30 Mbps, piso 24 Mbps). O áudio é sempre **Opus 192 kbps estéreo (48 kHz)**, decodificado para PCM 16-bit, enviado por **UDP com FEC 3+2** (fallback automático para TCP) e tocado com buffer adaptativo + resgate por fade (o AudioTrack não fica sem dados). **Filme = estabilidade + sincronia A/V 1:1:** buffer de áudio de 200 ms com prefill de 150 ms antes do `play()`, jitter buffer de 110 ms e vídeo agendado pelo relógio de áudio com 16 ms de antecedência. **Jogo = latência mínima:** buffer de áudio de 100 ms com prefill de 85 ms, jitter buffer de 45 ms e vídeo renderizado imediatamente ao decodificar, sem esperar o relógio de áudio (pequeno desvio de sincronia A/V é aceitável em troca da menor latência). Um resampler de compensação de relógio mantém o buffer do AudioTrack estável mesmo quando o relógio de captura do celular difere do relógio da TV.
- **Transmissão:** transmitir a tela inteira ou apenas um app.
- **Escala da tela:** Preencher / Ajustar / Esticar. A mudança vale na hora, inclusive durante uma transmissão: o celular envia `GET http://<destino>:8080/scale?m=N` e o dispositivo que recebe também pode alternar com a tecla **MENU** do controle remoto.
- **Controle remoto (opcional):** abre as Configurações de Acessibilidade do Android.
- **Atualizações:** procura e instala novas versões pelo próprio app (OTA).

### Opcional: controle remoto / mouse aéreo / teclado

O controle remoto usa o serviço de acessibilidade padrão do Android. **No dispositivo que será controlado (quem transmite):**

1. Abra o LeanMirror → **engrenagem** → **Controle remoto (opcional)** → **Abrir Acessibilidade**.
2. Ative **LeanMirror** em Configurações do Android → Acessibilidade.

Isso é tudo — sem ADB. O espelhamento e o áudio funcionam sem isso; apenas o controle remoto precisa da acessibilidade. Durante a transmissão, quem recebe envia os comandos: D-pad ou ponteiro move o cursor, OK/clique esquerdo toca ou confirma, segurar OK/clique esquerdo e mover arrasta, Voltar/Home/volume/mídia funcionam e teclas imprimíveis digitam no campo em foco.

### Áudio (celular silencioso, TV no volume normal)

O áudio é capturado com o `MediaProjection` + **AudioPlaybackCapture** padrão do Android (o sistema pede captura de tela + áudio; sem daemon auxiliar), codificado em tempo real para **Opus 192 kbps estéreo (48 kHz, quadros de 20 ms)** pelo `MediaCodec` e transmitido por **UDP na porta 47813** com um código de apagamento **FEC 3+2** (3 pacotes de dados + 2 de paridade por bloco; quaisquer 2 pacotes perdidos no bloco são reconstruídos). Se o receptor não confirmar o UDP em 700 ms, os mesmos pacotes Opus passam automaticamente para o soquete TCP de áudio (47812) com enquadramento por comprimento. O receptor decodifica Opus para PCM 16-bit e alimenta o `AudioTrack` com jitter buffer, ocultação de perdas por fade e compensação de relógio por resample. O celular continua silenciado por `ADJUST_MUTE` durante a transmissão, sem alterar os passos de volume; o estado mudo original é restaurado ao parar.

## O que há no app

- **Página única e responsiva** em todos os dispositivos — sem abas e sem diferença de layout entre TV, celular, tablet ou PC Android. Cabeçalho fixo com o nome do dispositivo/IP local e a engrenagem no canto superior direito.
- **Dispositivos online:** grade de cartões com ícone (TV, celular, tablet ou desktop), nome, IP e modelo; atualização automática a cada poucos segundos e botão **Atualizar**. O próprio aparelho sempre aparece na grade, com um **ponto verde** no canto do cartão. Toque em um cartão para transmitir para ele ou **arraste um cartão sobre outro** para fazer o aparelho arrastado transmitir ao destino (no controle remoto: segure OK para marcar a origem, mova até o destino e pressione OK). Além dos cartões, cada instância expõe `GET http://<ip>:8080/cast?host=<destino>` na porta 8080 para receber pedidos de transmissão remotos; em celulares/tablets Android 10+ o pedido abre uma notificação para confirmar a captura de tela.
- **Receptor sempre ligado:** `ReceiverService` roda em primeiro plano em **todos** os dispositivos (iniciado ao abrir o app, na inicialização do Android e após atualizações), então qualquer aparelho pode receber mesmo com o app fechado.
- **Recepção em tela cheia:** quando alguém transmite para este dispositivo, o LeanMirror abre a tela do receptor automaticamente e mostra o vídeo decodificado por GLES (GPU) com áudio **Opus 192 kbps decodificado para PCM estéreo 16-bit de 48 kHz**. Ao sair do app, a sessão é encerrada e o serviço continua escutando.
- **Descoberta LAN:** resposta UDP inclui nome, modelo e tipo de aparelho; cada instância mostra todos os aparelhos online, incluindo ela mesma, e mantém a lista atualizada.
- Baixa latência **1080p60** com H.264 por Wi-Fi, taxa de bits VBR de 8–50 Mbps.
- **Modo Filme** (padrão, sincroniza A/V com relógio de áudio) e **Modo jogo** (menor latência de vidro a vidro).
- **Rotação:** corte fixo do VirtualDisplay evita falhas de redimensionamento; retrato aparece inteiro, paisagem usa Preencher 16:9 / Ajustar / Esticar.
- **Bloco Configurações rápidas** (Quick Settings) para iniciar/parar a transmissão sem abrir o app.
- **Atualizações OTA no app** e interface em inglês e português (Brasil), sem anúncios, sem telemetria.
- **Diálogos de atualização no visual do app:** os avisos de nova versão, download com progresso, permissão de instalação e erro são modais próprios dentro da tela (scrim escuro, card e botões do tema, D-pad/OK no controle remoto), sem `AlertDialog` nativo.
- **Cabeçalho "Dispositivos online":** botão de atualizar somente com ícone (`ic_refresh`) e contador em badge quadrado de 38 dp, ambos com a mesma altura; o badge fica oculto quando não há dispositivos.
- **Cantos arredondados globais:** raio único de 9 dp em cards, botões, campos, chips, status, toast, badge e modais (metade do raio anterior de 18 dp); pontos de status e glifos de dispositivo continuam circulares.

## Atualizações no app (OTA)

LeanMirror verifica o repositório público `Proveyron/universal-eq-releases` apenas nas releases marcadas com `leanmirror-v<versionCode>` — o mesmo contrato usado pelos outros apps do hub. As mesmas versões também são publicadas em `Proveyron/LeanMirror` (tag `v<versionName>`).

- Verificação silenciosa na abertura (ignorada durante a transmissão), além do botão **Procurar atualizações** em **engrenagem → Atualizações**.
- Cada versão publica `LeanMirror-<versionName>-universal.apk` e `update.json` (`package`, `versionCode`, `versionName`, `apk`, `sha256`, `notes`).
- O download é anônimo (nenhum token no app); o app confere SHA-256, nome do pacote, `versionCode` e certificado de assinatura antes de abrir a confirmação do PackageInstaller.
- **Agora não** guarda a versão rejeitada; uma versão mais nova pergunta de novo. Na primeira vez é preciso permitir "instalar apps desconhecidos" para o LeanMirror, e o app orienta.
- O OTA só funciona quando o APK instalado e o APK novo são assinados pela mesma chave.

## Notas técnicas

### Captura e escala

- Captura em paisagem: **2344x1080**; Preencher 16:9 mostra 1920x1080 nativo no centro 1:1; Ajustar mostra tudo; Esticar preenche a tela.
- Captura em retrato: **880x1920**; sempre exibida inteira.
- Escala ao vivo via HTTP na porta 8080 (`/scale?m=0|1|2`), orquestração remota em `/cast?host=<ip>` e tecla **MENU** no controle de quem recebe.

### Rotação e qualidade

- VirtualDisplay fixo (API 32+): criado uma vez em 2352x1920 e nunca redimensionado; na rotação o codificador recorta a área ativa (retrato 1268x2756 → 883x1920; paisagem 2756x1268 → 2352x1082) e reconecta o marcapasso GL persistente à nova superfície. API < 32 mantém o caminho de redimensionamento.
- Modo Filme: 30 Mbps padrão (piso 24 Mbps), VBR com pico de até 1,75x a média, GOP de 2 s, fila de envio assíncrona de 1 MB, buffer TCP de 512 KB, agendador de vídeo sincronizado ao relógio de áudio (lead de 16 ms) com espera pelo âncora de áudio no início.
- Modo Jogo: 24 Mbps padrão (piso 18 Mbps), pull imediato do marcapasso + `eglSwapInterval(0)`, GOP de 1 s, fila de 512 KB, buffer TCP de 256 KB, folga de inicialização de 36 quadros, coalescência de quadros GL e Wi-Fi locks de alto desempenho nas duas pontas. No receptor, o vídeo do modo Jogo é renderizado imediatamente ao decodificar, sem aguardar o relógio/âncora de áudio.
- Áudio: captura 48 kHz estéreo PCM 16-bit bruto no aparelho, **Opus 192 kbps** (quadros de 20 ms, `MediaCodec` `audio/opus`), pacotes por UDP com **FEC 3+2** (`AudioFec`: até 2 pacotes perdidos por bloco de 3 dados + 2 paridades são reconstruídos sem retransmissão) e fallback automático para TCP 47812. O receptor usa `OMX.google.opus.decoder`/equivalente para decodificar para PCM 16-bit e alimenta o `AudioTrack` (mínimo do HAL ~42,75 ms; `PERFORMANCE_MODE_LOW_LATENCY`):
  - **Filme:** buffer do AudioTrack de 200 ms, prefill de 150 ms, alvo de jitter de 110 ms, espera de recuperação de 60 ms; sincronia A/V 1:1 pelo relógio de áudio.
  - **Jogo:** buffer de 100 ms, prefill de 85 ms, alvo de jitter de 45 ms, espera de recuperação de 35 ms; cadência de liberação acelera/desacelera até ±1,5% conforme o jitter buffer e um resampler linear (±2%) mantém o preenchimento do AudioTrack estável (compensação de relógio celular↔TV). Pacotes atrasados/perdidos viram fade do último quadro decodificado em vez de underrun do AudioTrack.

### Orquestração entre aparelhos e correções 3.3.2

- **Arrastar e soltar:** todos os cartões da grade são arrastáveis (toque/segurar e arrastar, ou segurar OK no controle remoto). Soltar o cartão de um aparelho sobre outro envia `GET /cast?host=<ip-destino>` à instância de origem; se a origem for o próprio aparelho, a transmissão começa localmente. No Android, o pedido remoto abre a tela de consentimento de captura (e uma notificação como alternativa quando o sistema bloqueia início de atividade em segundo plano).
- **TV box / Android 9 (transmissão):** o VirtualDisplay agora desenha direto na superfície de entrada do encoder (sem a etapa GL intermediária) e aparelhos de TV capturam em **720p** (1280x720), o que mais que dobra a taxa de quadros prática nesses boxes (o espelhamento 1080p do SurfaceFlinger deles fica em ~8–10 fps). O áudio local do aparelho que transmite é **silenciado durante toda a transmissão** (inclusive só vídeo), sem alterar os passos de volume, e o estado mudo original é restaurado ao parar.
- **Botão de engrenagem:** mesmo tamanho de caixa (38 dp) e de ícone do botão Atualizar, em todas as versões.
- **Windows 3.3.1:** ícones vetoriais nos cartões e botões, contraste maior, ponto verde no cartão do próprio PC, seção **Áudio** na engrenagem para escolher o dispositivo de saída (recepção) e o dispositivo de captura do sistema (WASAPI loopback, transmissão), além de servidor HTTP `/cast` na porta 8080 e correção do ACK UDP de áudio (antes o receptor Windows não confirmava o UDP e o áudio caía sempre para TCP).

### Receptor sempre ligado e protocolo

- `ReceiverService` é um serviço de primeiro plano com o servidor de descoberta (UDP 47810), aceitadores TCP de vídeo (47811) e áudio (handshake/fallback em 47812), receptor de áudio UDP (47813), renderizador GL, player de áudio, servidor HTTP de APK/escala (8080) e canal de controle remoto.
- Áudio v2 (`LMA2`): handshake TCP de 24 bytes em 47812 (`LMA2`, versão 2, flags, taxa 48000, canais 2, bits 16, bitrate 192000, sessionId); o receptor responde `K` depois de abrir o UDP 47813. Cada pacote UDP tem cabeçalho de 20 bytes (`sessionId`, `seq`, `ptsUs`, `frameSamples`, `flags`) + payload Opus; os pacotes de paridade FEC levam 3 comprimentos + 3 PTS (30 bytes) + paridade. O fallback TCP usa o mesmo cabeçalho/payload prefixado por 2 bytes de comprimento. O receptor confirma o UDP com `LMU2` + `sessionId`; sem confirmação em 700 ms o transmissor passa para TCP.
- O handshake de vídeo e a resposta de descoberta são compatíveis com o formato `LEANMIRROR/1`; a resposta agora acrescenta modelo e tipo do aparelho após o nome.
- Controle remoto (quem recebe → quem transmite): `1` mover, `2` tocar(u,v), `3` voltar, `4` home, `5` recentes, `6` tecla de mídia, `7` volume, `8` texto, `9` ponteiro(dx,dy), `10` arrastar início, `11` arrastar movimento, `12` arrastar fim, `13` confirmar(u,v). Arrastos usam `dispatchGesture` encadeados.

## Mapa de origem

| Arquivo | Papel |
| --- | --- |
| `MainActivity.java` | Página única universal: grade de dispositivos online, engrenagem com todas as configurações, cartão de status/parar, superfície de recepção em tela cheia, encaminhamento de controle remoto (TV), escala ao vivo, descoberta e projeção |
| `DeviceGlyphView.java` | Ícone circular dos cartões de dispositivo (glifo por tipo: TV, celular, tablet, desktop ou genérico) |
| `ReceiverService.java` + `BootReceiver.java` | Receptor sempre ligado em todos os dispositivos (serviço de primeiro plano, notificação, Wi-Fi lock, limpeza de mudo obsoleto) e inicializador de boot/atualização |
| `MirrorService.java` | FGS de transmissão: MediaProjection, sockets de vídeo/áudio, loop de controle, wake locks |
| `VideoEncoder.java` + `GlPacer.java` | Codificador H.264, marcapasso persistente de 60 fps, fila assíncrona, recorte/reconexão do VirtualDisplay fixo |
| `AudioCapture.java` | MediaProjection AudioPlaybackCapture, protetor de mudo do aparelho (sem helper/ADB), encoder Opus 192 kbps e envio UDP/FEC com fallback TCP |
| `AudioFec.java` | Código de apagamento sistemático 3 dados + 2 paridades sobre GF(256) para os pacotes Opus (corrige até 2 perdas por bloco) |
| `MirrorProto.java` | Constantes do protocolo: descoberta, vídeo `LMV1`, áudio `LMA2`, portas, cabeçalhos, FEC e parser de duração Opus |
| `ControlAccessibilityService.java` | Controle remoto opcional via acessibilidade → injeção de toque, ações globais e texto |
| `OtaUpdater.java` + `UpdateInstallReceiver.java` | OTA via GitHub Releases: tags `leanmirror-v<versionCode>`, manifesto `update.json`, verificação SHA-256/pacote/versão/assinatura e PackageInstaller |
| `CastTileService.java` + `QuickCastActivity.java` | Bloco Configurações rápidas para iniciar/parar a transmissão sem abrir o app |
| `tv/MirrorGlRenderer.java` | Renderizador EGL/GLES com corte/ajuste/alongamento na GPU |
| `tv/MirrorVideoRenderer.java` | Decodificador, agendador de relógio de áudio, filas de alta/baixa latência e ressincronização por keyframe |
| `tv/MirrorAudioPlayer.java` | Receptor UDP/TCP Opus, FEC, jitter buffer, ocultação por fade, AudioTrack PCM com compensação de relógio por resample e relógio de áudio para sincronia A/V |
| `tv/MirrorServer.java` | Descoberta (nome/modelo/tipo), aceitação TCP, canal de controle assíncrono, fim de sessão |
| `tv/SenderHttpServer.java` | Serve o APK instalado em `/LeanMirror.apk`, a escala ao vivo em `/scale?m=N` e pedidos remotos de transmissão em `/cast?host=<ip>` na porta 8080 |
| `res/drawable/ic_settings.xml`, `ic_close.xml` | Ícones vetoriais da engrenagem e do fechar |
| `res/values*/strings.xml` | Textos em inglês + pt-BR |
| `windows/` | Build Windows do LeanMirror (PySide6 + FFmpeg + PyAV + Opus/UDP/FEC): mesma página única, descoberta LAN, transmissão de tela+áudio do PC e recepção de TV/celular; ver `windows/README.md` |

## Construir

```bat
gradlew.bat assembleRelease
```

O APK fica em `app\build\outputs\apk\release\app-release.apk`; copie para `dist\LeanMirror-3.3.2-universal.apk`. Nenhum daemon externo, configuração de keystore ou concessões especiais são necessários.

## Notas

- Nenhuma opção ADB/root/desenvolvedor, sobreposição de tela ou app especial é necessária.
- Apps protegidos por DRM ainda bloqueiam a captura do MediaProjection.
