"""CPU equivalence of the two generated graphs against original ONNX inference."""
from pathlib import Path
import gzip
import hashlib
import struct
import sys
import numpy as np
from ai_edge_litert.interpreter import Interpreter
from lite_models import ASSETS

def materialize(data):
    with gzip.open(ASSETS/"traffic.rlp") as f:
        size, count = struct.unpack(">II",f.read(8))
        expected = f.read(32)
        steps = [struct.unpack(">5I",f.read(20)) for _ in range(count)]
        graph = bytearray(f.read(size))
        for src, dst, outer, channels, area in steps:
            block = np.frombuffer(data, dtype="<f4", count=outer*channels*area, offset=src)
            graph[dst:dst+block.nbytes] = block.reshape(outer,channels,area).transpose(0,2,1).tobytes()
        assert hashlib.sha256(graph).digest() == expected
        return bytes(graph)

def decode(raw):
    d = raw[0,:,:64].reshape(-1,4,16)
    p = np.exp(d - d.max(2,keepdims=True))
    l,t,r,b = (p @ np.arange(16)/p.sum(2)).T
    centers = []
    for stride in (8,16,32):
        y,x = np.mgrid[:480//stride,:640//stride]
        centers.append(np.stack([x.ravel()+.5,y.ravel()+.5,np.full(x.size,stride)]))
    x,y,s = np.concatenate(centers,axis=1)
    boxes = np.stack([(x+(r-l)/2)*s,(y+(b-t)/2)*s,(r+l)*s,(t+b)*s])
    return np.concatenate([boxes,1/(1+np.exp(-raw[0,:,64:].T))])[None]

if __name__=="__main__":
    import onnxruntime as ort
    ort.disable_telemetry_events()
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 2
    opts.log_severity_level = 3
    for traffic in (False,True):
        model = Path(sys.argv[1]) if traffic else ASSETS/"lamp.onnx"
        content = materialize(model.read_bytes()) if traffic else (ASSETS/"lamp.tflite").read_bytes()
        runtime = Interpreter(model_content=content,num_threads=2)
        runtime.allocate_tensors()
        inp = runtime.get_input_details()[0]
        original = ort.InferenceSession(str(model),opts)
        for seed in (17,83):
            image = np.random.default_rng(seed).random(inp['shape'],dtype=np.float32)
            reference = original.run(None, {original.get_inputs()[0].name:image.transpose(0,3,1,2)})[0]
            runtime.set_tensor(inp['index'],image)
            runtime.invoke()
            output = runtime.get_tensor(runtime.get_output_details()[0]['index'])
            predicted = decode(output) if traffic else output
            err = np.abs(reference-predicted)
            print(model.name,seed,"max absolute error",err.max(),"class channels",err[:,4:].max())
            assert err.max() < (.1 if traffic else .001)
            assert err[:,4:].max() < .001
