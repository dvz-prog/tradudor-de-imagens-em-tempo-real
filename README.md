# Legenda PT-BR

App Android que gera legendas em português para vídeos falados em inglês,
**100% no dispositivo** (sem servidor, sem internet depois da primeira
instalação):

1. Você escolhe um vídeo da galeria.
2. O app extrai o áudio e transcreve a fala em inglês usando o
   [whisper.cpp](https://github.com/ggerganov/whisper.cpp) (modelo `tiny.en`,
   rodando via JNI/C++ local).
3. Cada trecho transcrito é traduzido para português com o
   [ML Kit Translate](https://developers.google.com/ml-kit/language/translation)
   (modelo on-device, baixado uma única vez pelo Google Play Services).
4. O vídeo toca com a legenda sincronizada por cima, e dá pra exportar tudo
   como um arquivo `.srt`.

O processamento roda em um **serviço em segundo plano**: dá pra sair do app
ou até fechá-lo que ele continua trabalhando, com uma notificação de
progresso (e um botão de cancelar). Quando termina, uma notificação avisa
que o vídeo está pronto. Todo vídeo processado fica salvo no **histórico**
(tela acessível pelo botão "Histórico"), de onde dá para reabrir, apagar ou
baixar o vídeo original para a galeria do aparelho.

## Baixar o APK já pronto

A cada push na branch `main`, o GitHub Actions compila o app automaticamente
e publica o APK na aba **Releases** deste repositório, na release chamada
"latest". É só baixar e instalar (pode ser necessário permitir instalação de
APKs de fontes desconhecidas nas configurações do Android).

## Compilar você mesmo

Requisitos: Android Studio recente (com NDK 26.1.10909125 e CMake 3.22.1) ou
apenas o Gradle + Android SDK via linha de comando.

```
./gradlew assembleDebug
```

O APK sai em `app/build/outputs/apk/debug/`.

## Estrutura

- `app/` — o app em si (UI, extração de áudio, tradução, exportação de legenda)
- `whispercpp/` — cópia vendorizada do núcleo do whisper.cpp (licença MIT) +
  o binding JNI oficial para Android, usados como módulo de biblioteca
  (`whispercpplib`)

## Limitações conhecidas

- O modelo `tiny.en` é o mais leve/rápido do Whisper. A transcrição funciona
  bem para fala clara em inglês, mas pode errar em áudio ruim, sotaques
  fortes ou múltiplas pessoas falando ao mesmo tempo.
- Vídeos longos podem demorar para processar, pois tudo roda no próprio
  celular (sem nuvem). O áudio é processado em blocos de ~30s (progresso
  real a cada bloco) e há um limite de tempo total de segurança: se travar
  de verdade por algum motivo, o app desiste com uma mensagem de erro em
  vez de ficar parado indefinidamente.
- Em aparelhos com otimização de bateria agressiva (ex: Xiaomi/MIUI,
  alguns Samsung/Huawei), o sistema pode encerrar o app em segundo plano
  mesmo com a notificação de progresso visível. Se isso acontecer, libere o
  app da otimização de bateria / ative "início automático" nas
  configurações do aparelho.
- É necessário conexão com a internet apenas na primeira vez que o app
  traduzir algo, para o Google Play Services baixar o modelo de tradução
  inglês→português (depois disso funciona offline).
