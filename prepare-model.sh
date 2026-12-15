#!/usr/bin/env bash
set -euo pipefail
dest=app/src/main/assets
mkdir -p "$dest"
tmp=$(mktemp)
trap 'rm -f "$tmp"' EXIT
curl -fLsS --retry 3 https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/float32/1/efficientdet_lite0.tflite -o "$tmp"
echo "40338edf5ec70d43e318b0a716a84d4564cd1802759a7a07170c7e43796dbf58  $tmp" | sha256sum -c -
cp "$tmp" "$dest/road.tflite"
curl -fLsS --retry 3 https://huggingface.co/AutowareFoundation/traffic_light_classifier/resolve/527c4905afd8f1bfcc03253529a105f7fa5a6d36/traffic_light_lamp_recognizer_comlops.onnx -o "$tmp"
echo "300af04a5893961195a9b7ffd9d80364280f328a6dc549f9b1e05d428d96d2e5  $tmp" | sha256sum -c -
cp "$tmp" "$dest/lamp.onnx"

# Only a weight-free reconstruction plan is retained. Android still downloads
# or imports the original weight file separately.
curl -fLsS --retry 3 https://github.com/LIU42/TrafficRules/releases/download/v2.0.0/detection-fp32.onnx -o "$tmp"
echo "a730d7ef1db25a32ca10841e5ef9cf748ba6d4559af8d58f016d1ef4988fd5a5  $tmp" | sha256sum -c -
python3 tools/lite_models.py "$tmp"
python3 tools/check_lite.py "$tmp"
