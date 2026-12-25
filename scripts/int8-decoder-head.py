#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.10,<3.14"
# dependencies = ["onnxruntime==1.23.2", "onnx==1.19.1"]
# ///
"""Make a streaming decoder compute its output logits in int8.

Usage: int8-decoder-head.py <decoder_kv.ort in> <decoder_kv.ort out>

Moonshine's published decoder stores its output projection as uint8, but the
graph expands it to float32 (64 MB for the small model) for every single token
before multiplying: DequantizeLinear -> MatMul. This fuses the pair into one
DynamicQuantizeMatMul, the op the rest of the decoder already uses, with the
same weights. It cuts small-streaming-en's decoder time per token from ~14 ms
to ~8 ms on a Pixel 6a.
"""
import sys
import tempfile
from pathlib import Path

import onnx
import onnxruntime as ort


def convert(src: Path, src_format: str, dst: Path, dst_format: str) -> None:
    """Re-serialize a model as ONNX or ORT without optimizing it any further."""
    options = ort.SessionOptions()
    options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
    options.optimized_model_filepath = str(dst)
    options.add_session_config_entry("session.load_model_format", src_format)
    options.add_session_config_entry("session.save_model_format", dst_format)
    ort.InferenceSession(str(src), options, providers=["CPUExecutionProvider"])


src, dst = Path(sys.argv[1]), Path(sys.argv[2])
with tempfile.TemporaryDirectory(dir=dst.parent) as tmp:
    editable = Path(tmp) / "decoder.onnx"
    convert(src, "ORT", editable, "ONNX")
    model = onnx.load(editable)
    graph = model.graph

    weights = {tensor.name for tensor in graph.initializer}
    dequantized = {
        node.output[0]: node
        for node in graph.node
        if node.op_type == "DequantizeLinear" and node.input[0] in weights
    }
    heads = [n for n in graph.node if n.op_type == "MatMul" and n.input[1] in dequantized]
    if len(heads) != 1:
        sys.exit(f"{src}: expected one dequantized output projection, found {len(heads)}")
    matmul = heads[0]
    dequantize = dequantized[matmul.input[1]]
    if sum(dequantize.output[0] in node.input for node in graph.node) != 1:
        sys.exit(f"{src}: the dequantized output projection has other consumers")

    fused = onnx.helper.make_node(
        "DynamicQuantizeMatMul",
        [matmul.input[0], *dequantize.input],  # A, B, B_scale, B_zero_point
        list(matmul.output),
        name=f"{matmul.name}_int8",
        domain="com.microsoft",
    )
    graph.node.insert(list(graph.node).index(matmul), fused)
    graph.node.remove(matmul)
    graph.node.remove(dequantize)

    onnx.save(model, editable)
    convert(editable, "ONNX", dst, "ORT")
