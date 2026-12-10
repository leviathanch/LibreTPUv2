# Simulation & Verification Guide (Verilator / ChiselSim)

This document explains how to simulate LibreTPU in **ChiselSim (Verilator)**—from individual arithmetic units up to a full **two-node chain** running matrix-multiply shards against a behavioral decaying eDRAM model—and how to run the synthesis/lint gates.

> **When to use simulation vs. FPGA:** Verilator runs RTL at ~1–50 kHz effective clock, which is ideal for cycle-accurate verification, shard correctness, eDRAM retention/refresh tests, and multi-node protocol debugging. For full tiny-LLM inference (e.g., TinyLlama, SmolLM-135M, or Gemma-3-270M), use the multi-FPGA emulation flow in [FPGA.md](FPGA.md).

---

## 1. Prerequisites

- **JDK 21**, **sbt 1.10.6** (Chisel 7.17.0 / Scala 2.13.18, pinned in `build.sbt`)
- **Verilator** (5.x, used by ChiselSim and `--lint-only`)
- **Yosys** (for the synthesizable-subset probe)

---

## 2. Running the Full Test Suite

Run all 27 tests across all 10 ChiselSim suites (covering Profiles **R1** and **F1**):

```bash
sbt test
```

### Targeted Suites by Architecture Layer

| Layer | Command | What it verifies |
|---|---|---|
| Formats & Arithmetic (Ch. 3) | `sbt "testOnly *FormatsSpec"` | Signed `INT8`/`INT32` saturating add (`R-3.2`) and VPU `shift -> ReLU -> sat` (`R-3.3`) against `FormatsRef` |
| Processing Element (§4.2) | `sbt "testOnly *PeSpec"` | Signed `INT8 x INT8 -> INT32` MAC, positive/negative saturation, and `ovf` flag (`R-3.1`, `R-3.2`, `R-4.1`) |
| Register Map (Ch. 8) | `sbt "testOnly *RegMapSpec"` | Node & Tile reset values, `REF_NOW` W1P pulse, unlisted zero reads, and `MEM_PAGE` on F1 (`R-8.1`) |
| Systolic Array, Loader & VPU (Ch. 4) | `sbt "testOnly *SystolicArraySpec *VpuSpec"` | Multi-block matrix multiply & row-major `BlockLoader` (with injected refresh stalls) at **both `N=4` (R1) and `N=8` (F1)** |
| Refresh-Managed eDRAM (Ch. 5) | `sbt "testOnly *EdramControllerSpec"` | Decaying `SimEdramMacro` survival past $1.5\times T_{\mathrm{ret}}$ with 0 idle stalls, decay when `REF_EN=0`, dual-bank ping-pong, and `REFRESH_STAT` stall counting |
| Wormhole Router & Links (Ch. 6) | `sbt "testOnly *RouterSpec *LinkPortSpec"` | Dimension-order routing, distance decrementing, contested output arbitration, invalid-packet drop, and flit-level `stop` on **8-bit (R1)** and **4-bit (F1)** links |
| Full Tile Worked Example (§7.5) | `sbt "testOnly *TileSpec"` | End-to-end $K=16, J=16, B=4$ shard (`8x WWR`, `2x GIN`, `GEM`, `2x RD`) bit-for-bit against the golden software model + invalid-shard rejection |
| Two-Node Chain Bring-Up (§9.4) | `sbt "testOnly *ChipSpec"` | Live `Host <-> Node 0 <-> Node 1` chain testing enumeration (`REGR CHIP_ID`), `REGW`/`REGR`, `TST`, `WWR`/`RD` across hop `0 -> 1 -> 0`, and `LOOPBACK` on **R1** and **F1** |

---

## 3. Running Prompt-Driven Inference in Verilator (`"What's the capital of France?"`)

### Choosing a Model Size for Verilator

In ChiselSim/Verilator, a single `Chip` node simulates at roughly **50,000–150,000 RTL cycles/sec** (after the one-time C++ compile):

| Model class | Approx. params | MACs / token | Est. Verilator time / token | Recommended flow |
|---|---:|---:|---:|---|
| Micro-QA Transformer (`d=64`, 2 layers) | ~100K | ~100K | **~1–3 s** | Full end-to-end inference in Verilator |
| `roneneldan/TinyStories-1M` (`d=64`, 8 layers) | ~1M | ~1M | **~15–40 s** | Full inference or single-layer offload |
| `SmolLM-135M` / `Gemma-3-270M` / `TinyLlama-1.1B` | 135M–1.1B | 135M–1.1B | 15 min – 2 hr | **Layer-offload** in Verilator, or full model on [FPGA](FPGA.md) |

Because LibreTPU's host controller handles **tokenization, embeddings, RMSNorm/LayerNorm, attention softmax, and `K`-dimension reduction**, while the LibreTPU `Chip` executes the **quantized `INT8` linear projections (`Q/K/V/O`, MLP, `lm_head`)**, you have two practical ways to run `"What's the capital of France?"`:

- **Mode A (Full end-to-end in ~5–15 seconds):** Export a small `d_model = 64` 2-layer transformer (or `TinyStories-1M`) and run every linear layer through the Verilator `Chip`.
- **Mode B (Real pretrained LLM in seconds via layer offload):** Load `SmolLM-135M`, `Gemma-3-270M`, or `TinyLlama-1.1B` in PyTorch and hook one or more `nn.Linear` projections to run on the Verilator `Chip` while PyTorch executes the remaining layers.

---

### Step 1 — Quantize & Export Weights to LibreTPU `INT8` Shards

Every linear layer $Y = X W$ (`X`: `[B, K]`, `W`: `[K, J]`) is symmetrically quantized to `INT8` (`[-128, 127]`) and split into shards obeying Specification §4.7 ($K_{\mathrm{shard}} \le 128$ multiple of 8, $J_{\mathrm{shard}} \le 64$ multiple of $N$, $K_{\mathrm{shard}}\cdot J_{\mathrm{shard}} \le 256$):

```python
import math
import numpy as np

def quantize_int8(tensor: np.ndarray):
    """Symmetric per-tensor INT8 quantization."""
    max_abs = float(np.max(np.abs(tensor)))
    scale = max(max_abs / 127.0, 1e-8)
    q = np.clip(np.round(tensor / scale), -128, 127).astype(np.int8)
    return q, scale

def pack_weight_shard(W_shard: np.ndarray, N: int = 4) -> bytes:
    """Pack a (K, J) INT8 weight shard in LibreTPU §5.2.1 block order:
    output blocks left-to-right (jb), contraction blocks first-to-last (kb),
    row-major N x N inside each block.
    """
    K, J = W_shard.shape
    assert K % 8 == 0 and K <= 128 and J % N == 0 and J <= 64 and K * J <= 256
    out = bytearray()
    for jb in range(J // N):
        for kb in range(K // N):
            blk = W_shard[kb * N : (kb + 1) * N, jb * N : (jb + 1) * N]
            out.extend(blk.astype(np.int8).tobytes())
    return bytes(out)

def choose_shift(s_x: float, s_w: float, s_y: float) -> int:
    """Choose VPU right-shift (0..15) so (acc >> shift) matches target output scale."""
    ratio = (s_x * s_w) / max(s_y, 1e-8)
    shift = int(round(-math.log2(max(ratio, 1e-6))))
    return max(0, min(15, shift))
```

For a HuggingFace / PyTorch model (for example, `roneneldan/TinyStories-1M` or `HuggingFaceTB/SmolLM-135M-Instruct`), export each `nn.Linear` weight matrix `W = layer.weight.detach().T.numpy()` (transposed to `[K, J]`) with `quantize_int8(W)`:

```python
import torch
from transformers import AutoModelForCausalLM, AutoTokenizer

model_id = "HuggingFaceTB/SmolLM-135M-Instruct"  # or "roneneldan/TinyStories-1M"
tok = AutoTokenizer.from_pretrained(model_id)
model = AutoModelForCausalLM.from_pretrained(model_id, torch_dtype=torch.float32)

# Quantize one projection (or loop over all nn.Linear layers)
W_fp = model.model.layers[0].mlp.down_proj.weight.detach().T.numpy()  # [K, J]
W_q, s_w = quantize_int8(W_fp)
np.savez("layer0_down_proj_int8.npz", W_q=W_q, scale=s_w)
```

---

### Step 2 — Run a Linear Layer on the Verilator `Chip` (Packet Protocol)

For each `(K_s, J_s)` shard of a linear layer (with `K_s = 16, J_s = 16` on Profile R1, or `K_s = 16, J_s = 16` / `32x8` on Profile F1), the host sends the exact packet sequence verified in `TileSpec` and `ChipSpec`:

1. **`WWR` (opcode 0)**: write packed shard rows into bank 0 (`0x000`–`0x0FF`, up to 7 rows = 56 bytes per packet).
2. **`GIN` (opcode 1)**: write `B` quantized activation vectors (`X_q`, `B * K_s <= 128` bytes) to `0x100`.
3. **`GEM` (opcode 2)**:
   - If the layer is **not split along $K$**: set `sat = 1`, `shift = chosen_shift`, `relu = 1` (for ReLU MLPs) or `0`, and read back `INT8` results directly.
   - If the layer **is split along $K$** ($K > K_{\mathrm{shard}}$): set `sat = 0, relu = 0, shift = 0` so the tile writes exact **`INT32` partial sums** (4 bytes/element, up to 16 outputs per shard), then sum the partial sums across all $K$-shards on the host and apply the layer's requantization shift.
4. **`RD` (opcode 3)**: read the result bytes from `0x180`–`0x1BF` (up to 62 bytes per packet).

---

### Step 3 — Prompt Loop (`"What's the capital of France?"`)

In the autoregressive decode loop on the host:

```python
prompt = "What's the capital of France?"
input_ids = tok.encode(prompt, return_tensors="pt")

# Decode 8 tokens using the LibreTPU-backed linear layers
for _ in range(8):
    with torch.no_grad():
        # Each hooked nn.Linear runs its shards through the Verilator Chip
        # (via WWR -> GIN -> GEM -> RD) and returns the dequantized tensor:
        #   Y_fp = (Y_int32_reduced * s_x * s_w)
        logits = model(input_ids).logits[:, -1, :]
    next_tok = torch.argmax(logits, dim=-1, keepdim=True)
    input_ids = torch.cat([input_ids, next_tok], dim=-1)

print(tok.decode(input_ids[0]))
# -> "What's the capital of France? Paris."
```

**Tip for fast iteration in Verilator:**
- Start by running `sbt "testOnly *TileSpec"` to confirm a $16\times 16$ shard (`256` weights, `B=4`) matches `FormatsRef` bit-for-bit in `< 1 s` of simulation time.
- When verifying a real pretrained model (`SmolLM-135M` / `TinyLlama`), hook **one layer** (e.g., `layers[0].mlp.down_proj`) to Verilator first—this runs the full prompt in seconds while proving the real model's quantized weights and activations match the RTL bit-for-bit.
- Once verified, swap the host transport from Verilator to the **Tang Nano 20K FPGA chain** ([FPGA.md](FPGA.md)) to run all layers at 50–80 MHz in real time.

---

## 4. Behavioral Decaying eDRAM Model

`SimEdramMacro` (`src/test/scala/libretpu/mem/EdramControllerSpec.scala`) implements the normative Table 5.1 `MemoryMacroIO` interface and tracks per-row age in cycles:

- Every write or refresh (`ref_req`) resets the addressed row's age to `0`.
- Any row whose age exceeds `retentionCycles` decays to `0`.
- This lets you verify both **zero-stall background refresh** during compute drain windows and **retention-time failure** when `REFRESH_CTRL.REF_EN` is cleared (§5.5).

---

## 5. SystemVerilog Emission, Lint, and Synthesis Gates

Every change must pass Verilator lint and the Yosys synthesizable-subset probe before entering the ASIC (GNU Highway) or FPGA flow:

```bash
# Emit Profile R1 SystemVerilog into generated/
sbt "runMain libretpu.EmitVerilog"

# Verilator lint on the full Chip hierarchy
verilator --lint-only -Wall -Wno-PINCONNECTEMPTY -Wno-UNUSEDSIGNAL \
  --top-module Chip generated/*.sv

# Yosys synthesizable-subset probe
yosys -p "read_verilog -sv generated/*.sv; hierarchy -top Chip; proc; flatten; opt -full; stat"
```
