# LeanMirror para Windows

Build Windows (x64) do LeanMirror: o mesmo app universal do Android, agora para PC — descobre e
transmite para qualquer dispositivo LeanMirror (TV, celular, tablet ou outro PC) e também recebe
transmissões de qualquer um deles, usando o mesmo protocolo v2.

## O que faz

- **Página única**: cabeçalho com nome do PC + IP, engrenagem com todas as configurações (mesmo
  tamanho de caixa/ícone do botão Atualizar), cartão de status e grade de "Dispositivos online"
  (ícones vetoriais por tipo, nome, IP e modelo; contraste alto).
- **Todos os aparelhos, sempre**: o próprio PC aparece na grade, com um **ponto verde** no canto do
  cartão, junto com todos os dispositivos online da rede.
- **Arrastar e soltar (orquestração)**: arraste o cartão de um aparelho sobre outro para fazer o
  aparelho arrastado transmitir ao destino — por exemplo, arraste a TV box sobre o cartão do PC e a
  TV transmite para o Windows; arraste o cartão do PC (ou de outro aparelho) sobre a TV/celular e a
  origem escolhida recebe `GET http://<ip-origem>:8080/cast?host=<destino>`. O app também expõe o
  mesmo endpoint `/cast?host=<ip>` na porta 8080 para ser controlado por outra instância. Clicar em
  um cartão continua transmitindo deste PC para ele.
- **Descoberta LAN (UDP 47810)**: responde a `LEANMIRROR/1 DISCOVER` (aparece na lista dos aparelhos
  Android) e busca os dispositivos da rede a cada 2 s. Também aceita IP manual na engrenagem.
- **Transmitir (PC → TV/celular)**: captura a tela do Windows via FFmpeg — primeiro tenta Desktop
  Duplication (`ddagrab`) + Intel Quick Sync (`h264_qsv`), depois `ddagrab` + `libx264` e por fim
  `gdigrab` + `libx264` — em H.264 1080p60, perfil baseline; o áudio do sistema é capturado via
  WASAPI loopback (`pyaudiowpatch`), codificado em **Opus 192 kbps estéreo 48 kHz** (20 ms) e
  enviado por **UDP 47813 com FEC 3+2** (fallback automático para TCP 47812 se o receptor não
  confirmar em 700 ms). O cursor é desenhado pelo Desktop Duplication; se o cursor piscar no vídeo
  (limitação comum de captura no Windows), é só estético.
  - **Modo filme (padrão)**: 30 Mbps (piso 24 Mbps).
  - **Modo jogo**: 24 Mbps (piso 18 Mbps).
- **Receber (TV/celular → PC)**: aceita TCP 47811 (vídeo `LMV1`), handshake TCP 47812 (`LMA2`) e
  áudio UDP 47813; decodifica H.264 com PyAV e exibe em tela cheia na janela; decodifica Opus e toca
  pelo dispositivo de saída escolhido (com FEC 3+2, jitter buffer 45/110 ms e ocultação de perdas
  por fade). O receiver confirma o UDP (`LMU2`), então o áudio usa o caminho UDP+FEC de verdade; quando
  o aparelho que transmite para (fecha os sockets) ou o usuário clica em Parar, o áudio para na hora.
- **Seção Áudio (engrenagem)**: escolha o **dispositivo de saída** para a recepção (padrão do
  sistema ou qualquer saída WASAPI) e o **dispositivo de captura do sistema** (WASAPI loopback) para
  a transmissão. As listas são recarregadas ao abrir a engrenagem e a escolha vale para a próxima
  transmissão/recepção.
- Configurações salvas em `%USERPROFILE%\.leanmirror-windows.json`.

## Requisitos

- Windows 10/11 x64 com áudio padrão (WASAPI).
- **FFmpeg no `PATH`** (build completa com `gdigrab` e `libx264`) para transmitir a tela.
- Python 3.11+ para rodar a partir do código (`pip install -r requirements.txt`).
- Na primeira vez que receber conexões, o Windows Firewall pode pedir permissão para o app nas
  portas TCP 47811/47812 e UDP 47810/47813 — aceite para permitir receber/descoberta.

## Rodar a partir do código

```powershell
pip install -r requirements.txt
python app.py
```

## Gerar o executável

```powershell
powershell -ExecutionPolicy Bypass -File build.ps1
```

O PyInstaller gera `dist\LeanMirror\LeanMirror.exe` (pasta `dist\LeanMirror` autocontida; não
precisa de Python instalado, mas continua usando o `ffmpeg.exe` do `PATH` para capturar a tela).

## Arquivos

| Arquivo | Papel |
| --- | --- |
| `app.py` | Interface PySide6 de página única, descoberta LAN e orquestração de transmissão/recepção |
| `engine.py` | Emissores e receptores de vídeo/áudio (FFmpeg, WASAPI loopback, Opus, UDP/FEC, TCP fallback) |
| `protocol.py` | Protocolo `LMV1`/`LMA2`, FEC 3+2 sobre GF(256), Opus via PyAV, parser Annex-B |
| `build.ps1` | Empacotamento com PyInstaller |
| `requirements.txt` | Dependências Python |
