#!/bin/sh
# Downloads the speech models the gateway needs (Parakeet speech-to-text and Kokoro text-to-speech, as sherpa-onnx packages).
# Usage: scripts/fetch-models.sh [target-dir]   (default ./models)
set -eu
DEST="${1:-models}"
BASE="https://github.com/k2-fsa/sherpa-onnx/releases/download"
STT="sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8"
TTS="kokoro-multi-lang-v1_0"
mkdir -p "$DEST"
if [ ! -d "$DEST/parakeet" ]; then
  curl -fsSL "$BASE/asr-models/$STT.tar.bz2" | tar -xj -C "$DEST" && mv "$DEST/$STT" "$DEST/parakeet"
fi
if [ ! -d "$DEST/kokoro" ]; then
  curl -fsSL "$BASE/tts-models/$TTS.tar.bz2" | tar -xj -C "$DEST" && mv "$DEST/$TTS" "$DEST/kokoro"
fi
echo "models in $DEST (stt.model_dir = $DEST/parakeet, tts.model_dir = $DEST/kokoro)"
