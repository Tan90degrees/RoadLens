"""Offline two-stage smoke test on the annotated TrafficRules sample. No accuracy metric."""
from pathlib import Path
import hashlib
import sys

import cv2
import numpy as np
from ai_edge_litert.interpreter import Interpreter
from check_lite import materialize, decode
from lite_models import TRAFFIC, ASSETS


def load(blob):
    rt = Interpreter(model_content=blob, num_threads=2)
    rt.allocate_tensors()
    return rt


def run(rt, src):
    entry = rt.get_input_details()[0]
    _, h, w, _ = entry['shape']
    scale = min(w / src.shape[1], h / src.shape[0])
    tx, ty = (w-scale*src.shape[1])/2, (h-scale*src.shape[0])/2
    mat = np.array([[scale, 0, tx], [0, scale, ty]])
    rgb = cv2.warpAffine(src, mat, (w,h), borderValue=(114,114,114))
    rt.set_tensor(entry['index'], rgb[None].astype('float32') / 255)
    rt.invoke()
    out = rt.get_tensor(rt.get_output_details()[0]['index'])
    assert np.isfinite(out).all()
    return out, scale, tx, ty


def verify(detection, sample):
    blob = Path(detection).read_bytes()
    assert hashlib.sha256(blob).hexdigest() == TRAFFIC
    assert hashlib.sha256(Path(sample).read_bytes()).hexdigest() == (
        "dbddb807bf42693b7d49eddeb9cc8779f961bdd79438ab54ea2da6285ddc1b51")
    image = cv2.cvtColor(cv2.imread(sample), cv2.COLOR_BGR2RGB)
    detector = load(materialize(blob))
    bulbs = load((ASSETS / 'lamp.tflite').read_bytes())
    count = hits = 0
    for row in range(2):
        for col in range(2):
            tile = image[40+row*520:520+row*520, 40+col*680:680+col*680]
            raw, scale, tx, ty = run(detector, tile[:350])
            y = decode(raw)[0].T
            boxes = y[:, :4].copy()
            boxes[:, :2] -= boxes[:, 2:] / 2
            scores = y[:, 4:].max(axis=1)
            for i in cv2.dnn.NMSBoxes(boxes.tolist(), scores.tolist(), .38, .45):
                x, v, w, h = (y[i, :4] - [tx,ty,0,0]) / scale
                if not (0 <= x < 640 and 0 <= v < 350):
                    continue
                r = 1.5*max(w,h)
                patch = tile[max(0,int(v-r)):int(v+r+1), max(0,int(x-r)):int(x+r+1)]
                out, _, _, _ = run(bulbs, patch)
                assert out.shape == (1,48,64,64)
                a = out.reshape(3,16,-1)
                peak = float((a[:,4,:] * a[:,8:14,:].max(axis=1)).max())
                hits += peak >= .42
                count += 1
    assert count > 0
    print(f"{count} original-image crops, {hits} above preliminary stage-two threshold")


if __name__ == "__main__":
    verify(*sys.argv[1:])
