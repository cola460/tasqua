#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
URL="https://huggingface.co/rhasspy/vosk-models/resolve/main/ru/vosk-model-small-ru-0.22.zip"
TMP="$(mktemp -d)"
curl -L --fail --retry 3 -o "$TMP/model.zip" "$URL"
rm -rf app/src/main/assets/model-ru
mkdir -p app/src/main/assets/model-ru
unzip -q "$TMP/model.zip" -d "$TMP/extract"
cp -r "$TMP"/extract/vosk-model-small-ru-0.22/. app/src/main/assets/model-ru/
printf 'limpaq-vosk-ru-0.22\n' > app/src/main/assets/model-ru/uuid
rm -rf "$TMP"
echo "Vosk model ready: app/src/main/assets/model-ru"
