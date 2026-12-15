"""Run both downloaded ONNX models on the upstream illustrative montage, not a benchmark."""
import hashlib
import pathlib
import sys
import cv2
import numpy as np
import onnxruntime as ort

ort.disable_telemetry_events()
ort.set_default_logger_severity(3)
options = ort.SessionOptions()
options.intra_op_num_threads = 2

def checked(name, sha):
    p = pathlib.Path(name)
    if hashlib.sha256(p.read_bytes()).hexdigest() != sha:
        raise ValueError(f"Unexpected checksum: {name}")
    return str(p)

def run(model, image, size, expected):
    x = cv2.dnn.blobFromImage(image, 1 / 255, size, swapRB=True)
    out, = model.run(None, {model.get_inputs()[0].name: x})
    assert out.shape == expected and np.isfinite(out).all()
    return out[0]

detector = ort.InferenceSession(checked(sys.argv[1],
    "a730d7ef1db25a32ca10841e5ef9cf748ba6d4559af8d58f016d1ef4988fd5a5"), options)
bulbs = ort.InferenceSession(checked("app/src/main/assets/lamp.onnx",
    "300af04a5893961195a9b7ffd9d80364280f328a6dc549f9b1e05d428d96d2e5"), options)
image = cv2.imread(checked(sys.argv[2],
    "dbddb807bf42693b7d49eddeb9cc8779f961bdd79438ab54ea2da6285ddc1b51"))
count = 0
for row in range(2):
    for col in range(2):
        tile = image[40+row*520:520+row*520, 40+col*680:680+col*680]
        y = run(detector, tile, (640, 480), (1, 12, 6300)).T
        xywh = y[:, :4].copy()
        xywh[:, :2] -= xywh[:, 2:] / 2
        scores = y[:, 4:].max(axis=1)
        for i in cv2.dnn.NMSBoxes(xywh.tolist(), scores.tolist(), .38, .45):
            x, v, w, h = y[i, :4]
            r = 1.5*max(w,h)
            patch = tile[max(0,int(v-r)):int(v+r+1), max(0,int(x-r)):int(x+r+1)]
            raw = run(bulbs, patch, (256, 256), (1, 48, 64, 64))
            peak = raw.reshape(3, 16, -1)[:, 4, :].max()
            print(row, col, "class", y[i, 4:].argmax(), "score", round(float(scores[i]), 3),
                  "crop objectness", round(float(peak), 3))
            count += 1
assert count > 0
print("ONNX smoke passed,", count, "candidate patches")
