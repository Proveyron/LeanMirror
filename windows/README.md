# LeanMirror para Windows

Build Windows (x64) do LeanMirror: o mesmo app universal do Android, agora para PC — descobre e
transmite para qualquer dispositivo LeanMirror (TV, celular, tablet ou outro PC) e também recebe
transmissões de qualquer um deles, usando o mesmo protocolo v2.

## O que faz

- **Página única**: cabeçalho com nome do PC + IP, engrenagem com todas as configurações, cartão de
  status e grade de "Dispositivos online" (ícone, nome, IP e modelo).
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
  pelo dispositivo de saída padrão do Windows (com FEC 3+2, jitter buffer 45/110 ms e ocultação de
  perdas por fade).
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
