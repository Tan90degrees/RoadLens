#!/usr/bin/env bash
set -euo pipefail
dest=app/src/main/assets
mkdir -p "$dest"
tmp=$(mktemp)
trap 'rm -f "$tmp"' EXIT
curl -fLsS --retry 3 https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/1/efficientdet_lite0.tflite -o "$tmp"
echo "0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb  $tmp" | sha256sum -c -
cp "$tmp" "$dest/road.tflite"
