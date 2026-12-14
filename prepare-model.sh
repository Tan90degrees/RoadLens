#!/usr/bin/env bash
set -euo pipefail
dest=app/src/main/assets
mkdir -p "$dest"
tmp=$(mktemp)
trap 'rm -f "$tmp"' EXIT
curl -fLsS --retry 3 https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/1/efficientdet_lite0.tflite -o "$tmp"
echo "0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb  $tmp" | sha256sum -c -
cp "$tmp" "$dest/road.tflite"
curl -fLsS --retry 3 https://huggingface.co/AutowareFoundation/traffic_light_classifier/resolve/527c4905afd8f1bfcc03253529a105f7fa5a6d36/traffic_light_lamp_recognizer_comlops.onnx -o "$tmp"
echo "300af04a5893961195a9b7ffd9d80364280f328a6dc549f9b1e05d428d96d2e5  $tmp" | sha256sum -c -
cp "$tmp" "$dest/lamp.onnx"
