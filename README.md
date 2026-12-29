# LeanMirror 3.0.5 — um APK universal para TV e celular

**LeanMirror espelha a tela e o áudio do seu celular Android para uma TV box Android através de seu Wi-Fi local - 1080p60 de baixa latência, sem Miracast, sem dongle e sem necessidade de conexão com a Internet para streaming.** Um APK é executado em ambas as extremidades: na TV box ele mantém um receptor sempre ligado em segundo plano, e no celular ele captura a tela e o áudio e permite que o controle remoto da TV, o mouse aéreo ou o teclado controlem o celular.

Tudo funciona com uma instalação normal: **sem ADB, sem root, sem opções de desenvolvedor, sem helper de shell ou concessões especiais.** O app usa apenas prompts de runtime padrão do Android (consentimento de captura de tela, captura de microfone/áudio, notificações) e, opcionalmente, a alternância normal de acessibilidade para controle remoto.

## Download e início rápido

**Requisitos:** Android 9 (API 28) ou mais recente na TV box e no celular, ambos no mesmo Wi-Fi/LAN. Testado em uma TV box H96 Max X3 (Android 9) e celulares Android (POCO/Galaxy S24 Ultra).

1. Baixe **`LeanMirror-3.0.5-universal.apk`** do
[latest release](https://github.com/Proveyron/LeanMirror/releases/latest) ou [Android Hub](https://proveyron.vercel.app/) (também em `dist\`).
2. Instale o **mesmo APK na TV box** (permita "instalar apps desconhecidos" para o seu gerenciador de arquivos ou
navegador, se solicitado) e abra o LeanMirror uma vez. O serviço receptor permanece em execução em segundo plano e também inicia na inicialização e após as atualizações.
3. Instale o APK no **celular** e conecte os dois dispositivos ao mesmo Wi-Fi.
4. Abra **LeanMirror ** no celular → guia**Transmitir **→ escolha a TV (ou digite seu IP) → toque** Iniciar espelhamento** e aceitar captura de tela + prompt de áudio do Android.
5. A TV abre a tela do **Receber** automaticamente. Gire o celular livremente: o retrato está sempre
mostrado inteiro, a paisagem preenche a TV (preenchimento 16:9) ou se ajusta às barras.

### Opcional: controle remoto de TV / mouse aéreo / controle de teclado

O controle remoto usa o serviço de acessibilidade padrão do Android. Ao celular:

1. Abra o LeanMirror → **Transmitir **→** Controle pela TV (opcional)**→** Abrir Acessibilidade**.
2. Ative **LeanMirror** em Configurações do Android → Acessibilidade.

Isso é tudo – sem ADB. O espelhamento e o áudio funcionam mesmo se você pular isso; apenas o controle remoto precisa disso. Durante a transmissão: D-pad ou ponteiro move o cursor, OK/clique esquerdo toca ou confirma, segure OK/clique esquerdo enquanto move e arrasta, as teclas Voltar/Home/volume/mídia funcionam e as teclas imprimíveis digitam no campo em foco.

**Escala ao vivo durante a transmissão:** tocar em **Preencher / Ajustar / Esticar** na aba **Transmitir** do celular atualiza a TV na hora (via GET http://<tv>:8080/scale?m=N), sem desconectar. Na TV, aperte **MENU** no controle remoto durante a transmissão para alternar Preencher 16:9 → Ajustar → Esticar ao vivo; a escolha fica salva para a próxima sessão.

### Áudio na TV (celular silencioso)

O áudio é capturado com o padrão `MediaProjection `**AudioPlaybackCapture** do Android (o sistema solicita captura de tela + áudio; sem daemon auxiliar). Durante a transmissão, o app silencia o fluxo de mídia do celular com ` ADJUST_MUTE` – apenas o sinalizador de mudo, nunca uma gravação de volume. As etapas de volume do celular permanecem exatamente onde o usuário as deixou, ambos os caminhos de captura são pré-volume para que o volume da TV permaneça total e um ouvinte de mudança de volume silencia novamente se o celular estiver com o som ativado no meio da transmissão. Ao parar/desconectar, o estado mudo original é restaurado; mudos obsoletos de sessões encerradas são eliminados na próxima abertura do app, início do serviço, inicialização ou atualização.

## O que há no app

- **Aba Receptor/Receber** (TV): mostra o stream espelhado, decodificado através do GLES (GPU
cortar/ajustar/alongar porque o plano de vídeo Amlogic ignora o corte SurfaceView) com áudio PCM estéreo de 48 kHz. Enquanto ocioso, é uma tela de espera mínima.
- **Guia Transmitir / Transmitir**: todas as opções estão aqui. No celular: banner de status, seletor de TV +
atualização + IP manual, placa de acessibilidade com controle remoto, modo de transmissão (celular inteiro ou um app), controle deslizante de taxa de bits (8/12/16/20/24/30/40/50 Mbps), chave de modo de jogo (OFF = modo Filme, o padrão), dimensionamento de tela (Preencher / Ajustar / Esticar), botão Iniciar e Verificar atualizações. Na TV: seletor de escala de tela do receptor, verifique se há atualizações e como funciona a recepção.

O mecanismo do receptor de TV funciona permanentemente em um serviço em primeiro plano (`ReceiverService`, iniciado na inicialização, após atualizações do app e sempre que o app é aberto), portanto o app de TV não precisa estar aberto. Quando um celular se conecta, o serviço começa a receber sem cabeça e traz a atividade do espelho para a frente automaticamente. Na TV, as guias são chips flutuantes na parte superior central (UP foca-as, LEFT/RIGHT seleciona, OK abre, DOWN/BACK retorna); eles se escondem durante o lançamento.

- Baixa latência **1080p60** Espelhamento H.264 por Wi-Fi, taxa de bits VBR de 8–50 Mbps.
- **Modo de filme **(padrão, sincronização A/V com relógio de áudio) e** Modo de jogo** (menor latência de vidro a vidro).
- **Rotação**: corte fixo do VirtualDisplay evita falhas de redimensionamento; o retrato é mostrado inteiro.
- **Controle remoto** via acessibilidade padrão (opcional, habilitado pelo usuário em Configurações).
- **Receptor de TV sempre ligado **,** bloco Configurações rápidas** no celular para iniciar a transmissão sem abrir
o app e **atualizações OTA no app**.
- UI em inglês e português (Brasil), sem anúncios, sem telemetria/registro.

## Atualizações no app (OTA)

LeanMirror verifica o repositório público somente de lançamentos `Proveyron/universal-eq-releases ` para lançamentos marcados com ` leanmirror-v<versionCode>` — o mesmo contrato usado por outros apps no hub.

- Verificação silenciosa na inicialização (ignorada durante a transmissão), além de **Verificar atualizações ** no celular e na TV**Transmitir** abas.
- Cada versão carrega `LeanMirror-<versionName>-universal.apk ` e ` update.json `(` package `,` versionCode `,` versionName `,` apk `,` sha256 `,` notes`).
- Faz download anonimamente (sem token compilado), verifica SHA-256, nome do pacote, `versionCode` e
certificado de assinatura e abre a confirmação do PackageInstaller do Android.
- **Agora não** lembra da versão rejeitada; uma versão mais recente solicita novamente. Usuários normais também
precisa permitir "instalar apps desconhecidos" para LeanMirror uma vez, para o qual o app orienta.
- OTA só funciona quando o APK instalado e o APK de atualização são assinados pela mesma chave.

## Notas técnicas

### Tamanhos e dimensionamento de captura

- Captura de paisagem: **2344x1080**; TV Fill 16:9 mostra nativo 1920x1080 centro 1:1. Ajustar mostra o
inteiro 2344x1080; Stretch preenche 1920x1080.
- Captura de retrato: **880x1920**; sempre mostrado inteiro (ajuste ~495x1080 centralizado).
- Saída de TV: 1920x1080 @60 Hz.

### Manipulação de rotação

- VirtualDisplay corrigido (API 32+): criado uma vez em 2352x1920 e nunca redimensionado/re-apareceu. Sobre
rotação, o codificador calcula o recorte de corte ativo dentro do buffer fixo (retrato 1268x2756 → 883x1920; paisagem 2756x1268 → 2352x1082) e religa o marcapasso GL persistente à nova superfície do codificador. API legada <32 mantém o caminho de redimensionamento.

### Qualidade/latência

- Modo filme: VBR com pico de até 1,75x em média, 2 s GOP, fila de gravação assíncrona de 1 MB, TCP de 512 KB
buffer de envio, agendador de vídeo sincronizado com relógio de áudio, alimentação antecipada para quadros-chave grandes.
- Modo de jogo: sorteios imediatos do marcapasso + `eglSwapInterval(0)`, 1 s GOP, fila de gravação de 512 KB, 256 KB
buffer de envio, liberação direta do retorno de chamada do decodificador, folga de inicialização de 36 quadros, coalescência de quadros GL e bloqueios Wi-Fi de alto desempenho em ambas as extremidades; A fila de áudio da TV limitou-se a cerca de 60 ms.
- Áudio: PCM estéreo de 48 kHz, buffer AudioTrack de baixa latência de 45 ms, corte de pré-buffer, reconhecimento de silêncio
eliminação de filas, deslizamento proporcional do relógio em vez de saltos.

### Receptor de TV sempre ligado

- `ReceiverService` (somente TV; sem operação em celulares) é um serviço de primeiro plano que possui a descoberta
ouvinte, aceitadores TCP, decodificadores/reprodutores de áudio, renderizador GL, servidor HTTP (download de APK + escala) e canal de controle remoto.
- A renderização fica sem interface até que a atividade anexe um SurfaceView; quando o aperto de mão do celular
completa abre a aba Receber automaticamente. Sair da tela do receptor encerra a sessão e o serviço continua escutando.

### Protocolo de controle remoto

1 movimento, 2 tap(u,v), 3 voltar, 4 home, 5 recentes, 6 tecla de mídia, 7 volume, 8 texto, 9 ponteiro(dx,dy), 10 arrastar início(u,v), 11 arrastar movimento(u,v), 12 arrastar fim(u,v), 13 confirmar(u,v). Arrastar usa traços contínuos `dispatchGesture` encadeados; os toques aguardam a conclusão de um arrasto ativo.

## Mapa de origem

| Arquivo | Papel |
| --- | --- |
| `MainActivity.java` | Atividade universal: guias Receber/Transmitir, host de visualização de TV + UI remota/air-mouse/tecla/escala, UI de transmissão por celular (seletor de TV, taxa de bits, modo de jogo, dimensionamento, cartão de acessibilidade, descoberta, projeção) |
| `ReceiverService.java `+` BootReceiver.java` | Mecanismo de receptor de TV sempre ligado (serviço em primeiro plano: servidor + GL + escalonamento + limpeza OTA obsoleto-mudo) e inicializador de inicialização/atualização |
| `MirrorService.java` | Celular FGS: MediaProjection, soquetes, loop de controle, wake lock, wake lock na tela |
| `VideoEncoder.java `+` GlPacer.java` | Codificador H.264, marcapasso persistente de 60 fps, fila de gravação assíncrona, corte/religação de VD fixo |
| `AudioCapture.java` | MediaProjection AudioPlaybackCapture + protetor de mudo de mídia do celular (sem ajudante/ADB) |
| `ControlAccessibilityService.java` | Controle remoto de TV opcional -> injeção de toque do celular, ações globais, texto |
| `OtaUpdater.java `+` UpdateInstallReceiver.java` | OTA de lançamento do GitHub: pesquisa de tags, análise de manifesto, verificações SHA-256/pacote/versão/assinatura, sessão PackageInstaller |
| `CastTileService.java `+` QuickCastActivity.java` | Bloco de configurações rápidas para iniciar/parar a transmissão sem abrir o app |
| `tv/MirrorGlRenderer.java` | Renderizador OES externo EGL/GLES (entrada SurfaceTexture, corte/ajuste/alongamento de GPU) |
| `tv/MirrorVideoRenderer.java` | Decodificador, agendador de relógio de áudio, enfileiramento de alta/baixa latência, ressincronização de quadro-chave |
| `tv/MirrorAudioPlayer.java` | Leitor AudioTrack PCM, relógio de áudio HAL |
| `tv/MirrorServer.java` | Descoberta, aceitação de TCP, canal de controle assíncrono, fim de sessão |
| `tv/SenderHttpServer.java `| Serve este APK instalado em`/LeanMirror.apk ` e mudanças de escala ao vivo em `/scale?m=N` na porta 8080 |
| `tv/MirrorOverlayView.java `,` tv/Gfx.java `,` tv/CastGlyphs.java` | UI de tela de espera mínima |
| `res/values*/strings.xml` | Inglês + pt-BR |

## Construir

```bat
gradlew.bat assembleRelease:: -> app\build\outputs\apk\release\app-release.apk
```Copie-o para ` dist\LeanMirror-3.0.5-universal.apk`. Nenhum daemon externo, configuração de keystore ou concessões de celular são necessários.

## Notas

- Nenhuma opção ADB/root/desenvolvedor, janela de sobreposição ou apps especiais são necessários no celular.
- Apps protegidos por DRM ainda bloqueiam a captura do MediaProjection.
