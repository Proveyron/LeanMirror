# LeanMirror 3.2.2 — um APK universal para TV, PC e celular

**LeanMirror espelha a tela e o áudio de qualquer dispositivo Android para outro pela rede Wi-Fi local — 1080p60 de baixa latência, sem Miracast, sem dongle e sem precisar de internet para transmitir.** O mesmo APK roda em todos os aparelhos: cada um mantém um receptor sempre ligado em segundo plano, aparece na lista de dispositivos online e pode transmitir para qualquer outro (celular → TV, celular → celular, TV → celular, PC → TV etc.).

Tudo funciona com uma instalação normal: **sem ADB, sem root, sem opções de desenvolvedor, sem helper de shell ou concessões especiais.** O app usa apenas os prompts padrão do Android (consentimento de captura de tela, captura de microfone/áudio, notificações) e, opcionalmente, a chave normal de acessibilidade para controle remoto.

## Download e início rápido

**Requisitos:** Android 9 (API 28) ou mais recente em todos os dispositivos, conectados à mesma rede Wi-Fi/LAN. Testado em uma TV box H96 Max X3 (Android 9) e celulares Android (POCO/Galaxy S24 Ultra).

1. Baixe **`LeanMirror-3.2.2-universal.apk`** do [latest release](https://github.com/Proveyron/LeanMirror/releases/latest) ou do [Android Hub](https://proveyron.vercel.app/) (também em `dist\`).
2. Instale o **mesmo APK** em cada dispositivo que for participar (TV, celular, tablet ou PC Android) e abra o LeanMirror uma vez. O receptor fica ativo em segundo plano, inicia na inicialização do sistema e após atualizações — não é preciso deixar o app aberto para receber.
3. Na página principal de qualquer aparelho, os dispositivos online aparecem como cartões com **ícone, nome, IP e modelo**. Toque em um deles para transmitir a tela deste dispositivo para ele.
4. Aceite o pedido de captura de tela + áudio do Android. O dispositivo que recebe abre a transmissão em tela cheia automaticamente.
5. Para parar, toque em **Parar** no cartão de status (ou use **Parar espelhamento** na notificação / bloco Configurações rápidas). Para encerrar quem está recebendo, saia do app (Home/Voltar).

Não há diferença de papel entre TV, celular ou PC: todos usam a mesma página e podem enviar ou receber. Se um dispositivo não aparecer na rede, abra a **engrenagem** no canto superior direito → **Conexão manual** e digite o IP dele.

### Engrenagem (todas as configurações)

O ícone de engrenagem fica fixo no canto superior direito da página principal e abre todas as opções:

- **Este dispositivo:** nome exibido para os outros aparelhos, IP e modelo.
- **Conexão manual:** IP + **Transmitir para este IP**.
- **Qualidade:** **Modo jogo** (24 Mbps, piso 18 Mbps) ou **Filme** (padrão, 30 Mbps, piso 24 Mbps). **Filme = estabilidade + sincronia A/V 1:1:** buffer de áudio de 200 ms com prefill de 150 ms antes do `play()`, vídeo agendado pelo relógio de áudio com 16 ms de antecedência (sem underruns; latência de até ~500 ms é aceitável). **Jogo = latência mínima:** buffer de áudio de 100 ms com prefill de 60 ms e vídeo renderizado imediatamente ao decodificar, sem esperar o relógio de áudio nem o âncora de áudio (pequeno desvio de sincronia A/V é aceitável em troca da menor latência).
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

O áudio é capturado com o `MediaProjection` + **AudioPlaybackCapture** padrão do Android (o sistema pede captura de tela + áudio; sem daemon auxiliar). Durante a transmissão, o app silencia o fluxo de mídia do dispositivo que envia com `ADJUST_MUTE` — apenas o sinalizador de mudo, nunca altera os passos de volume do aparelho. Os passos de volume ficam exatamente onde o usuário os deixou, os dois caminhos de captura são pré-volume para que o volume de quem recebe permaneça no nível normal, e um ouvinte de mudança de volume reaplica o mudo se o som for ativado no meio da transmissão. Ao parar/desconectar, o estado mudo original é restaurado; mudos obsoletos de sessões encerradas são limpos na próxima abertura do app, início do serviço, inicialização ou atualização.

## O que há no app

- **Página única e responsiva** em todos os dispositivos — sem abas e sem diferença de layout entre TV, celular, tablet ou PC Android. Cabeçalho fixo com o nome do dispositivo/IP local e a engrenagem no canto superior direito.
- **Dispositivos online:** grade de cartões com ícone (TV, celular, tablet ou desktop), nome, IP e modelo; atualização automática a cada poucos segundos e botão **Atualizar**. Toque em um cartão para transmitir para ele.
- **Receptor sempre ligado:** `ReceiverService` roda em primeiro plano em **todos** os dispositivos (iniciado ao abrir o app, na inicialização do Android e após atualizações), então qualquer aparelho pode receber mesmo com o app fechado.
- **Recepção em tela cheia:** quando alguém transmite para este dispositivo, o LeanMirror abre a tela do receptor automaticamente e mostra o vídeo decodificado por GLES (GPU) com áudio PCM estéreo de 48 kHz. Ao sair do app, a sessão é encerrada e o serviço continua escutando.
- **Descoberta LAN:** resposta UDP inclui nome, modelo e tipo de aparelho; o LeanMirror ignora o próprio IP e mantém a lista atualizada.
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
- Escala ao vivo via HTTP na porta 8080 (`/scale?m=0|1|2`) e tecla **MENU** no controle de quem recebe.

### Rotação e qualidade

- VirtualDisplay fixo (API 32+): criado uma vez em 2352x1920 e nunca redimensionado; na rotação o codificador recorta a área ativa (retrato 1268x2756 → 883x1920; paisagem 2756x1268 → 2352x1082) e reconecta o marcapasso GL persistente à nova superfície. API < 32 mantém o caminho de redimensionamento.
- Modo Filme: 30 Mbps padrão (piso 24 Mbps), VBR com pico de até 1,75x a média, GOP de 2 s, fila de envio assíncrona de 1 MB, buffer TCP de 512 KB, agendador de vídeo sincronizado ao relógio de áudio (lead de 16 ms) com espera pelo âncora de áudio no início.
- Modo Jogo: 24 Mbps padrão (piso 18 Mbps), pull imediato do marcapasso + `eglSwapInterval(0)`, GOP de 1 s, fila de 512 KB, buffer TCP de 256 KB, folga de inicialização de 36 quadros, coalescência de quadros GL e Wi-Fi locks de alto desempenho nas duas pontas; fila de áudio limitada a 80 ms. No receptor, o vídeo do modo Jogo é renderizado imediatamente ao decodificar, sem aguardar o relógio/âncora de áudio.
- Áudio: PCM estéreo 48 kHz, AudioTrack em modo de baixo consumo/baixa latência (mínimo do HAL ~42,75 ms), prefill antes do `play()`: **Filme** com buffer de 200 ms e prefill de 150 ms (estabilidade e sincronia 1:1, sem underruns); **Jogo** com buffer de 100 ms e prefill de 60 ms (latência mínima, sem underruns). Inclui corte de pré-buffer, detecção de silêncio e ajuste proporcional de relógio.

### Receptor sempre ligado e protocolo

- `ReceiverService` é um serviço de primeiro plano com o servidor de descoberta (UDP 47810), aceitadores TCP de vídeo (47811) e áudio (47812), renderizador GL, player de áudio, servidor HTTP de APK/escala (8080) e canal de controle remoto.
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
| `AudioCapture.java` | MediaProjection AudioPlaybackCapture + protetor de mudo do dispositivo que envia (sem helper/ADB) |
| `ControlAccessibilityService.java` | Controle remoto opcional via acessibilidade → injeção de toque, ações globais e texto |
| `OtaUpdater.java` + `UpdateInstallReceiver.java` | OTA via GitHub Releases: tags `leanmirror-v<versionCode>`, manifesto `update.json`, verificação SHA-256/pacote/versão/assinatura e PackageInstaller |
| `CastTileService.java` + `QuickCastActivity.java` | Bloco Configurações rápidas para iniciar/parar a transmissão sem abrir o app |
| `tv/MirrorGlRenderer.java` | Renderizador EGL/GLES com corte/ajuste/alongamento na GPU |
| `tv/MirrorVideoRenderer.java` | Decodificador, agendador de relógio de áudio, filas de alta/baixa latência e ressincronização por keyframe |
| `tv/MirrorAudioPlayer.java` | Player AudioTrack PCM com relógio de áudio |
| `tv/MirrorServer.java` | Descoberta (nome/modelo/tipo), aceitação TCP, canal de controle assíncrono, fim de sessão |
| `tv/SenderHttpServer.java` | Serve o APK instalado em `/LeanMirror.apk` e a escala ao vivo em `/scale?m=N` na porta 8080 |
| `tv/MirrorOverlayView.java`, `tv/Gfx.java`, `tv/CastGlyphs.java` | Tela de espera antiga (não usada pela página única atual) |
| `res/drawable/ic_settings.xml`, `ic_close.xml` | Ícones vetoriais da engrenagem e do fechar |
| `res/values*/strings.xml` | Textos em inglês + pt-BR |

## Construir

```bat
gradlew.bat assembleRelease
```

O APK fica em `app\build\outputs\apk\release\app-release.apk`; copie para `dist\LeanMirror-3.2.2-universal.apk`. Nenhum daemon externo, configuração de keystore ou concessões especiais são necessários.

## Notas

- Nenhuma opção ADB/root/desenvolvedor, sobreposição de tela ou app especial é necessária.
- Apps protegidos por DRM ainda bloqueiam a captura do MediaProjection.
