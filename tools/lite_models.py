"""Build fixed-shape LiteRT graphs for the exact model revisions used by RoadLens.

TrafficRules is packaged as an empty graph with a copy plan. Android reconstructs
the weights from the verified, separately downloaded ONNX file. No learned
TrafficRules tensors are shipped in the APK.
"""
from pathlib import Path
import gzip
import hashlib
import struct
import sys

import flatbuffers
import numpy as np
import onnx
from ai_edge_litert import schema_py_generated as s

ASSETS = Path("app/src/main/assets")
TRAFFIC = "a730d7ef1db25a32ca10841e5ef9cf748ba6d4559af8d58f016d1ef4988fd5a5"


def pack(model):
    builder = flatbuffers.Builder(1024)
    builder.Finish(model.Pack(builder), b"TFL3")
    return bytearray(builder.Output())


def obj(cls, **kwargs):
    o = cls()
    for key, value in kwargs.items():
        assert hasattr(o, key), key
        setattr(o, key, value)
    return o


def export(file, traffic):
    source = Path(file).read_bytes()
    if traffic:
        assert hashlib.sha256(source).hexdigest() == TRAFFIC
    graph = onnx.shape_inference.infer_shapes(onnx.load_from_string(source)).graph
    init = {a.name: onnx.numpy_helper.to_array(a) for a in graph.initializer}
    dims = {a.name: [d.dim_value for d in a.type.tensor_type.shape.dim]
            for a in graph.value_info}
    sub = obj(s.SubGraphT, name=b"main", tensors=[], operators=[], inputs=[0])
    model = obj(s.ModelT, version=3, subgraphs=[sub], buffers=[s.BufferT()], operatorCodes=[])
    recipe = []
    codes = {}

    def tensor(shape, data=None, name=None):
        index = len(sub.tensors)
        tt = s.TensorType.FLOAT32
        buf = 0
        if data is not None:
            data = np.asarray(data)
            if data.dtype.kind in "iu":
                tt = s.TensorType.INT32
                data = data.astype("<i4")
            else:
                data = data.astype("<f4")
            buf = len(model.buffers)
            model.buffers.append(obj(s.BufferT, data=np.frombuffer(data.tobytes(), dtype=np.uint8)))
        sub.tensors.append(obj(s.TensorT, name=(name or "v%d" % index).encode(),
                               shape=shape, type=tt, buffer=buf, hasRank=True))
        return index

    def const(array):
        return tensor(list(np.shape(array)), array)

    def op(code, ins, shape, opt=None, **kwargs):
        if code not in codes:
            codes[code] = len(model.operatorCodes)
            value = getattr(s.BuiltinOperator, code)
            model.operatorCodes.append(obj(s.OperatorCodeT, builtinCode=value,
                                           deprecatedBuiltinCode=min(127, value)))
        outs = [tensor(sh) for sh in (shape if code == "SPLIT_V" else [shape])]
        node = obj(s.OperatorT, opcodeIndex=codes[code], inputs=ins, outputs=outs)
        if opt:
            node.builtinOptionsType = getattr(s.BuiltinOptions, opt+"Options")
            node.builtinOptions = obj(getattr(s, opt+"OptionsT"), **kwargs)
        sub.operators.append(node)
        return outs if code == "SPLIT_V" else outs[0]

    def shape(x):
        return list(sub.tensors[x].shape)

    def permute(x, order):
        return op("TRANSPOSE", [x, const(order)], [shape(x)[k] for k in order], "Transpose")

    def reshape(x, dest):
        return op("RESHAPE", [x, const(dest)], dest, "Reshape", newShape=dest)

    def weight(key, array, layout):
        idx = const(array)
        if traffic:
            raw = init[key].tobytes()
            offset = source.find(raw)
            assert offset >= 0 and len(raw) == array.nbytes
            # For conv weights, [O,I,H,W] becomes [O,H,W,I].
            recipe.append((sub.tensors[idx].buffer, offset, *layout))
        return idx

    ids = {graph.input[0].name: tensor([1,480,640,3] if traffic else [1,256,256,3], name="rgb")}
    heads = []
    for i, node in enumerate(graph.node):
        kind = node.op_type
        attr = {a.name: onnx.helper.get_attribute_value(a) for a in node.attribute}
        x = ids[node.input[0]]
        sh = shape(x)
        if traffic and i == 302:
            # Leave distribution focal loss, anchor decode and NMS to the host.
            result = op("CONCATENATION", heads, [1,6300,72], "Concatenation", axis=1)
            break
        if kind == "Conv":
            kernel = init[node.input[1]]
            out, channels, kh, kw = kernel.shape
            stride = attr["strides"][0]
            assert kh == kw and attr["strides"][1] == stride
            bias = init[node.input[2]] if len(node.input)>2 else np.zeros(out,np.float32)
            if not traffic and graph.node[i+1].op_type == "BatchNormalization":
                bn = graph.node[i+1]
                gamma, beta, mean, var = [init[n] for n in bn.input[1:]]
                factor = gamma / np.sqrt(var+1e-5)
                kernel = kernel * factor[:,None,None,None]
                bias = (bias-mean)*factor+beta
            depth = attr.get("group",1)>1
            assert not depth or (channels==1 and out==sh[-1])
            w = weight(node.input[1], kernel.transpose((1,2,3,0) if depth else (0,2,3,1)),
                       (1,out,kh*kw) if depth else (out,channels,kh*kw))
            b = weight(node.input[2] if traffic else "",bias,(1,1,out))
            dest = [1,sh[1]//stride,sh[2]//stride,out]
            pad = s.Padding.SAME
            if stride>1:
                # PyTorch symmetric padding / Darknet SAME_LOWER put the extra pixel first.
                pads = [[0,0],[kh//2,kh//2],[kw//2,kw//2],[0,0]]
                x = op("PAD", [x,const(pads)], [1,sh[1]+kh-1,sh[2]+kw-1,sh[3]], "Pad")
                pad = s.Padding.VALID
            args = dict(strideH=stride,strideW=stride,padding=pad)
            if depth:
                y = op("DEPTHWISE_CONV_2D",[x,w,b],dest,"DepthwiseConv2D",depthMultiplier=1,**args)
            else:
                y = op("CONV_2D",[x,w,b],dest,"Conv2D",**args)
        elif kind == "BatchNormalization":
            y = x  # folded into preceding convolution
        elif kind in ("Relu","Tanh","Sigmoid"):
            y = op({"Relu":"RELU","Tanh":"TANH","Sigmoid":"LOGISTIC"}[kind],[x],sh)
        elif kind in ("Mul","Add"):
            other = node.input[1]
            z = ids[other] if other in ids else const(init[other])
            y = op(kind.upper(),[x,z],sh,kind)
        elif kind == "Concat":
            parts = [ids[k] for k in node.input]
            y = op("CONCATENATION",parts,sh[:3]+[sum(shape(k)[3] for k in parts)],"Concatenation",axis=3)
        elif kind == "Split":
            axis = 2 if i == 125 else 3
            widths = init[node.input[1]].tolist()
            shapes = [sh[:axis]+[k]+sh[axis+1:] for k in widths]
            parts = op("SPLIT_V",[x,const(widths),const(axis)],shapes,"SplitV",numSplits=len(widths))
            ids.update(zip(node.output,parts))
            continue
        elif kind == "MaxPool":
            y = op("MAX_POOL_2D",[x],sh,"Pool2D",padding=s.Padding.SAME,strideH=1,strideW=1,
                   filterHeight=5,filterWidth=5)
        elif kind == "Resize":
            size = [sh[1]*2, sh[2]*2]
            y = op("RESIZE_NEAREST_NEIGHBOR",[x,const(size)],[1,*size,sh[3]],"ResizeNearestNeighbor")
        elif kind == "Reshape":
            if i == 124:
                y = reshape(permute(x,[0,3,1,2]),[1,2,128,300])
            elif i in (127,134):
                y = permute(reshape(x,[1,128,15,20]),[0,2,3,1])
            else:
                assert i in (217,261,301) and sh[3]==72
                y = reshape(x,[1,sh[1]*sh[2],72])
                heads.append(y)
        elif kind == "Transpose":
            y = permute(x,attr["perm"])
        elif kind == "MatMul":
            y = op("BATCH_MATMUL",[x,ids[node.input[1]]],dims[node.output[0]],"BatchMatMul")
        elif kind == "Softmax":
            y = op("SOFTMAX",[x],sh,"Softmax",beta=1.0)
        else:
            raise ValueError(kind)
        ids[node.output[0]] = y
    else:
        result = permute(y,[0,3,1,2])
    sub.outputs = [result]
    blob = pack(model)
    if not traffic:
        (ASSETS/"lamp.tflite").write_bytes(blob)
        return
    expected = hashlib.sha256(blob).digest()
    table = s.Model.GetRootAsModel(blob,0)
    steps = []
    for buf,src,outer,channels,area in recipe:
        arr = table.Buffers(buf).DataAsNumpy()
        dest = arr.ctypes.data - np.frombuffer(blob,dtype=np.uint8).ctypes.data
        assert dest > 0 and arr.size == outer*channels*area*4
        steps.append(struct.pack(">5I", src,dest,outer,channels,area))
        arr.fill(0)
    with gzip.open(ASSETS/"traffic.plan.gz","wb") as f:
        f.write(struct.pack(">II",len(blob),len(steps))+expected+b"".join(steps)+blob)


if __name__ == "__main__":
    export(ASSETS/"lamp.onnx",False)
    export(sys.argv[1],True)
