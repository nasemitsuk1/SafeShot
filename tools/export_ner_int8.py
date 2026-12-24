#!/usr/bin/env python3
"""
One-time PC export & INT8 quantization script for SafeShot Layer 4b offline Chinese NER.

Dependencies:
    pip install torch transformers onnx onnxruntime

Outputs (in ./android_ner_assets/):
    - vocab.txt              -> copy into app/src/main/assets/vocab.txt
    - labels.json            -> copy into app/src/main/assets/labels.json
    - ner_cluener_int8.onnx  -> push to device external files dir via adb push:
        adb push ./android_ner_assets/ner_cluener_int8.onnx /sdcard/Android/data/com.safeshot.app/files/
"""

import inspect
import json
from pathlib import Path

import numpy as np
import onnxruntime as ort
import torch
from onnxruntime.quantization import QuantType, quantize_dynamic
from transformers import AutoModelForTokenClassification, AutoTokenizer

MODEL_ID = "uer/roberta-base-finetuned-cluener2020-chinese"
OUTPUT_DIR = Path("./android_ner_assets")
FP32_FILENAME = "ner_cluener_fp32.onnx"
INT8_FILENAME = "ner_cluener_int8.onnx"
LABELS_FILENAME = "labels.json"
DUMMY_SEQ_LEN = 32


class LogitsWrapper(torch.nn.Module):
    """Wraps a token-classification model so ONNX exports a single logits tensor."""

    def __init__(self, model: torch.nn.Module) -> None:
        super().__init__()
        self.model = model

    def forward(
        self,
        input_ids: torch.Tensor,
        attention_mask: torch.Tensor,
        token_type_ids: torch.Tensor,
    ) -> torch.Tensor:
        return self.model(
            input_ids=input_ids,
            attention_mask=attention_mask,
            token_type_ids=token_type_ids,
            return_dict=False,
        )[0]


def format_size(path: Path) -> str:
    size_bytes = path.stat().st_size
    if size_bytes >= 1024 * 1024:
        return f"{size_bytes / (1024 * 1024):.2f} MB ({size_bytes:,} bytes)"
    if size_bytes >= 1024:
        return f"{size_bytes / 1024:.2f} KB ({size_bytes:,} bytes)"
    return f"{size_bytes:,} bytes"


def main() -> None:
    OUTPUT_DIR.mkdir(parents=True, exist_ok=True)
    fp32_path = OUTPUT_DIR / FP32_FILENAME
    int8_path = OUTPUT_DIR / INT8_FILENAME
    labels_path = OUTPUT_DIR / LABELS_FILENAME

    print(f"Loading tokenizer and model: {MODEL_ID}")
    tokenizer = AutoTokenizer.from_pretrained(MODEL_ID)
    model = AutoModelForTokenClassification.from_pretrained(MODEL_ID)
    model.eval()

    saved_vocab_files = tokenizer.save_vocabulary(str(OUTPUT_DIR))
    vocab_path = Path(saved_vocab_files[0]) if saved_vocab_files else OUTPUT_DIR / "vocab.txt"
    print(f"Saved vocabulary: {vocab_path}")

    id2label = {
        str(int(k)): str(v)
        for k, v in sorted(model.config.id2label.items(), key=lambda item: int(item[0]))
    }
    labels_path.write_text(
        json.dumps(id2label, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print(f"Saved labels ({len(id2label)} classes): {labels_path}")

    wrapped = LogitsWrapper(model)
    wrapped.eval()

    dummy_input_ids = torch.ones((1, DUMMY_SEQ_LEN), dtype=torch.long)
    dummy_attention_mask = torch.ones((1, DUMMY_SEQ_LEN), dtype=torch.long)
    dummy_token_type_ids = torch.zeros((1, DUMMY_SEQ_LEN), dtype=torch.long)

    export_kwargs = {
        "input_names": ["input_ids", "attention_mask", "token_type_ids"],
        "output_names": ["logits"],
        "dynamic_axes": {
            "input_ids": {0: "batch_size", 1: "seq_len"},
            "attention_mask": {0: "batch_size", 1: "seq_len"},
            "token_type_ids": {0: "batch_size", 1: "seq_len"},
            "logits": {0: "batch_size", 1: "seq_len"},
        },
        "opset_version": 14,
        "do_constant_folding": True,
    }
    if "dynamo" in inspect.signature(torch.onnx.export).parameters:
        export_kwargs["dynamo"] = False

    print(f"Exporting FP32 ONNX model to: {fp32_path}")
    with torch.no_grad():
        torch.onnx.export(
            wrapped,
            (dummy_input_ids, dummy_attention_mask, dummy_token_type_ids),
            str(fp32_path),
            **export_kwargs,
        )

    print(f"Quantizing MatMul weights to INT8: {int8_path}")
    quantize_dynamic(
        model_input=str(fp32_path),
        model_output=str(int8_path),
        weight_type=QuantType.QInt8,
        op_types_to_quantize=["MatMul"],
    )

    print("Running ONNX Runtime sanity check on INT8 model...")
    session = ort.InferenceSession(str(int8_path), providers=["CPUExecutionProvider"])
    outputs = session.run(
        ["logits"],
        {
            "input_ids": dummy_input_ids.numpy().astype(np.int64),
            "attention_mask": dummy_attention_mask.numpy().astype(np.int64),
            "token_type_ids": dummy_token_type_ids.numpy().astype(np.int64),
        },
    )
    logits_shape = outputs[0].shape
    expected_shape = (1, DUMMY_SEQ_LEN, len(id2label))
    if logits_shape != expected_shape:
        raise RuntimeError(f"Unexpected logits shape: {logits_shape} (expected {expected_shape})")
    print(f"Sanity check passed. Output logits shape: {logits_shape}")

    fp32_path.unlink(missing_ok=True)
    print(f"Removed temporary FP32 file: {fp32_path}")

    print("\nFinal exported assets:")
    for asset in (vocab_path, labels_path, int8_path):
        print(f"  - {asset}: {format_size(asset)}")

    print("\nNext steps:")
    print("  1. Copy vocab.txt and labels.json into app/src/main/assets/")
    print("  2. Push the quantized model to your device:")
    print("     adb push ./android_ner_assets/ner_cluener_int8.onnx /sdcard/Android/data/com.safeshot.app/files/")


if __name__ == "__main__":
    main()
