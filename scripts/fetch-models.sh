#!/usr/bin/env bash
# Downloads the quantized Moonshine model into app assets so the APK ships
# self-contained. Run once before building. Without this, the app falls back
# to downloading the same files from the Moonshine CDN on first launch.
#
# Usage: scripts/fetch-models.sh [model-name]
#   model-name defaults to small-streaming-en. If you change it, also change
#   Models.DEFAULT in ModelStore.kt (name, arch constant, and file list —
#   non-streaming models use encoder_model.ort/decoder_model_merged.ort
#   instead of the streaming file set).
#
# Streaming decoders are also rewritten to run faster (see int8-decoder-head.py),
# which requires uv. The CDN fallback uses the slower original decoder.
set -euo pipefail

MODEL="${1:-small-streaming-en}"
BASE_URL="https://download.moonshine.ai/model/${MODEL}/quantized"
case "$MODEL" in
  *-streaming-*)
    FILES=(adapter.ort cross_kv.ort decoder_kv.ort encoder.ort frontend.ort streaming_config.json tokenizer.bin)
    ;;
  *)
    # Non-streaming model URLs repeat the model name once more (e.g. .../quantized/tiny-en).
    BASE_URL="${BASE_URL}/${MODEL}"
    FILES=(encoder_model.ort decoder_model_merged.ort tokenizer.bin)
    ;;
esac

DEST="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/assets/models/${MODEL}"
mkdir -p "$DEST"

for f in "${FILES[@]}"; do
  if [[ -s "$DEST/$f" ]]; then
    echo "have    $f"
    continue
  fi
  echo "fetch   $f"
  curl -fL --retry 3 -o "$DEST/$f.tmp" "$BASE_URL/$f"
  if [[ "$f" == decoder_kv.ort ]]; then
    echo "convert $f"
    uv run --script "$(dirname "$0")/int8-decoder-head.py" "$DEST/$f.tmp" "$DEST/$f.int8.tmp"
    mv "$DEST/$f.int8.tmp" "$DEST/$f.tmp"
  fi
  mv "$DEST/$f.tmp" "$DEST/$f"
done

echo "Model '$MODEL' ready in $DEST"
du -sh "$DEST"
