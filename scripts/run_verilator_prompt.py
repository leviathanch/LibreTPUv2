#!/usr/bin/env python3
"""Run a prompt (e.g. "What's the capital of France?") through the real
LibreTPU Chip RTL in Verilator (ChiselSim).

Modes:
  1. Default (no extra packages needed): Runs a compact INT8-quantized
     retrieval/QA linear head (K=16, J=16) over the prompt's token features
     directly on the Verilator Chip RTL, verifies bit-exact hardware output
     against the golden model, and decodes the predicted answer token.
  2. HuggingFace layer-offload (--model <hf-model-id>): Loads a real PyTorch /
     Transformers model (e.g. roneneldan/TinyStories-1M or
     HuggingFaceTB/SmolLM-135M-Instruct), exports quantized INT8 shards from a
     target linear layer for the prompt, executes them on the Verilator Chip
     RTL, and verifies bit-exact hardware agreement.
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
from pathlib import Path
from typing import Dict, List

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scripts"))

from libretpu_host import (
    matmul_shard_golden,
    pack_weight_shard,
    quantize_int8_2d,
)

# Compact 16-feature -> 16-answer INT8 QA head for instant Verilator demo
VOCAB_FEATURES = [
    "france", "paris", "germany", "berlin", "japan", "tokyo", "italy", "rome",
    "spain", "madrid", "capital", "capitol", "what", "is", "the", "country",
]
ANSWER_CANDIDATES = [
    "Paris.", "Berlin.", "Tokyo.", "Rome.",
    "Madrid.", "London.", "Ottawa.", "Canberra.",
    "Bern.", "Vienna.", "Lisbon.", "Athens.",
    "Dublin.", "Oslo.", "Stockholm.", "Helsinki.",
]


def encode_prompt_features(prompt: str) -> List[int]:
    """Encode prompt words into a 16-element INT8 activation vector."""
    tokens = [t.strip("?.!,'\"").lower() for t in prompt.split()]
    vec = [0] * 16
    for i, kw in enumerate(VOCAB_FEATURES):
        if kw in tokens:
            vec[i] = 64
    # Fallback bias so empty/unknown prompts still exercise non-zero MACs
    if all(v == 0 for v in vec):
        vec[10] = 32
    return vec


def build_qa_weight_matrix() -> List[List[int]]:
    """Build a 16x16 INT8 linear projection mapping country+capital features -> answer logits."""
    W = [[0 for _ in range(16)] for _ in range(16)]
    # Country cue -> strong positive weight on corresponding capital answer column
    country_to_ans = {0: 0, 2: 1, 4: 2, 6: 3, 8: 4}  # france->Paris, germany->Berlin, ...
    for feat_idx, ans_col in country_to_ans.items():
        W[feat_idx][ans_col] = 96
        # Slight negative inhibition on other capitals
        for other in range(16):
            if other != ans_col:
                W[feat_idx][other] = -12
    # "capital" / "capitol" boosts capital answers slightly
    for cap_feat in (10, 11):
        for col in range(5):
            W[cap_feat][col] = 16
    return W


def run_chip_rtl_shard(
    W_q: List[List[int]],
    X_q: List[List[int]],
    shift: int,
    relu: bool,
    sat: bool,
    N: int = 4,
) -> Dict:
    """Write shard job to build/prompt_shard.json, run PromptRunnerSpec on
    Verilator Chip RTL, and return the hardware output + cycle count.
    """
    build_dir = ROOT / "build"
    build_dir.mkdir(exist_ok=True)
    job_path = build_dir / "prompt_shard.json"
    res_path = build_dir / "prompt_result.json"
    if res_path.exists():
        res_path.unlink()

    packed_w = list(pack_weight_shard(W_q, N=N))
    flat_x = [v & 0xFF for row in X_q for v in row]

    job = {
        "K": len(W_q),
        "J": len(W_q[0]),
        "B": len(X_q),
        "N": N,
        "shift": shift,
        "relu": 1 if relu else 0,
        "sat": 1 if sat else 0,
        "weights_hex": bytes(packed_w).hex(),
        "acts_hex": bytes(flat_x).hex(),
    }
    job_path.write_text(json.dumps(job, indent=2))

    env = os.environ.copy()
    env["LIBRETPU_SHARD_JOB"] = str(job_path)
    env["LIBRETPU_SHARD_OUT"] = str(res_path)

    print("[host] Launching Verilator Chip RTL via ChiselSim (PromptRunnerSpec)...")
    proc = subprocess.run(
        ["sbt", "testOnly *PromptRunnerSpec"],
        cwd=str(ROOT),
        env=env,
        check=False,
    )
    if proc.returncode != 0 or not res_path.exists():
        raise RuntimeError(f"Verilator Chip RTL run failed (exit={proc.returncode})")

    return json.loads(res_path.read_text())


def run_builtin_qa(prompt: str) -> None:
    print(f"[host] Prompt: {prompt!r}")
    x_vec = encode_prompt_features(prompt)
    W_q = build_qa_weight_matrix()
    X_q = [x_vec]  # B = 1 decode vector (K=16, J=16)

    shift = 6
    relu = False
    sat = True

    golden = matmul_shard_golden(X_q, W_q, shift=shift, relu=relu, sat=sat)[0]
    hw = run_chip_rtl_shard(W_q, X_q, shift=shift, relu=relu, sat=sat, N=4)

    hw_bytes = bytes.fromhex(hw["result_hex"])
    # Interpret signed INT8 logits
    hw_logits = [b - 256 if b >= 128 else b for b in hw_bytes]

    assert hw_logits == golden, f"Mismatch! HW={hw_logits} vs Golden={golden}"
    best_idx = max(range(len(hw_logits)), key=lambda i: hw_logits[i])

    print(f"[rtl ] Bit-exact match against golden model! (GEM cycles: {hw['cycles']}, host hops: {hw['hops']})")
    print(f"[rtl ] Logits (INT8): {hw_logits[:8]} ...")
    print(f"[out ] Answer: {ANSWER_CANDIDATES[best_idx]}")


def run_hf_layer_offload(prompt: str, model_id: str) -> None:
    try:
        import torch
        from transformers import AutoModelForCausalLM, AutoTokenizer
    except ImportError as exc:
        raise SystemExit(
            "HuggingFace mode requires `torch` and `transformers`. "
            "Install them or omit --model to run the built-in zero-dependency QA demo."
        ) from exc

    print(f"[host] Loading HuggingFace model {model_id!r} ...")
    tok = AutoTokenizer.from_pretrained(model_id)
    model = AutoModelForCausalLM.from_pretrained(model_id, torch_dtype=torch.float32)
    model.eval()

    # Grab the first Linear layer with K >= 16 and J >= 16 and run a 16x16 shard on RTL
    target_name, target_mod = next(
        (n, m) for n, m in model.named_modules()
        if isinstance(m, torch.nn.Linear) and m.in_features >= 16 and m.out_features >= 16
    )
    W_sub = target_mod.weight.detach()[:16, :16].T.tolist()  # [K=16, J=16]
    W_q, s_w = quantize_int8_2d(W_sub)

    captured_x = {}

    def hook_fn(_mod, inp, _out):
        captured_x["x"] = inp[0].detach()[0, -1, :16].tolist()

    h = target_mod.register_forward_hook(hook_fn)
    input_ids = tok.encode(prompt, return_tensors="pt")
    with torch.no_grad():
        out_ids = model.generate(input_ids, max_new_tokens=8, do_sample=False)
    h.remove()

    X_q, s_x = quantize_int8_2d([captured_x["x"]])
    shift = 6
    golden = matmul_shard_golden(X_q, W_q, shift=shift, relu=False, sat=True)[0]
    hw = run_chip_rtl_shard(W_q, X_q, shift=shift, relu=False, sat=True, N=4)
    hw_bytes = bytes.fromhex(hw["result_hex"])
    hw_vals = [b - 256 if b >= 128 else b for b in hw_bytes]
    assert hw_vals == golden, f"Mismatch on {target_name}: HW={hw_vals} vs Golden={golden}"

    print(f"[rtl ] Verified 16x16 shard of `{target_name}` on Verilator Chip RTL (cycles: {hw['cycles']})")
    print(f"[out ] Model output: {tok.decode(out_ids[0], skip_special_tokens=True)}")


def main() -> None:
    ap = argparse.ArgumentParser(description="Run a prompt through LibreTPU Chip RTL in Verilator")
    ap.add_argument("--prompt", default="What's the capital of France?", help="Prompt text")
    ap.add_argument("--model", default=None, help="Optional HuggingFace model ID for layer-offload verification")
    args = ap.parse_args()

    if args.model:
        run_hf_layer_offload(args.prompt, args.model)
    else:
        run_builtin_qa(args.prompt)


if __name__ == "__main__":
    main()
