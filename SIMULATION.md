# Simulation & Verification Guide (Verilator / ChiselSim)

This document explains how to run the LibreTPU verification suite and execute prompt-driven `INT8` inference tests directly on the **Verilator `Chip` RTL**.

> **When to use simulation vs. FPGA:** Verilator runs RTL at ~50,000–150,000 cycles/sec, which is ideal for cycle-accurate verification, shard correctness, eDRAM retention/refresh tests, and micro-model / layer-offload prompt tests. For full multi-layer tiny-LLM inference (SmolLM-135M, Gemma-3-270M, TinyLlama-1.1B), use the Tang Nano 20K FPGA chain in [FPGA.md](FPGA.md).

---

## 1. Quick Start — Run All Verification Gates

Run all ChiselSim specs (Profiles **R1** and **F1**), SystemVerilog emission, Verilator lint, and the Yosys synthesizable-subset probe with one command:

```bash
./scripts/run_tests.sh
```

### Targeted Suites

| Layer | Command | What it verifies |
|---|---|---|
| Formats & Arithmetic (Ch. 3) | `sbt "testOnly *FormatsSpec"` | Signed `INT8`/`INT32` saturating add (`R-3.2`) and VPU `shift -> ReLU -> sat` (`R-3.3`) |
| Processing Element (§4.2) | `sbt "testOnly *PeSpec"` | Signed `INT8 x INT8 -> INT32` MAC, saturation, and `ovf` flag (`R-3.1`, `R-3.2`, `R-4.1`) |
| Register Map (Ch. 8) | `sbt "testOnly *RegMapSpec"` | Node & Tile reset values, `REF_NOW` W1P pulse, unlisted zero reads, `MEM_PAGE` on F1 (`R-8.1`) |
| Systolic Array, Loader & VPU (Ch. 4) | `sbt "testOnly *SystolicArraySpec *VpuSpec"` | Multi-block matrix multiply & row-major `BlockLoader` (with refresh stalls) at **`N=4` (R1) and `N=8` (F1)** |
| Refresh-Managed eDRAM (Ch. 5) | `sbt "testOnly *EdramControllerSpec"` | Decaying `SimEdramMacro` survival past $1.5\times T_{\mathrm{ret}}$, decay with `REF_EN=0`, ping-pong, stall counting |
| Wormhole Router & Links (Ch. 6) | `sbt "testOnly *RouterSpec *LinkPortSpec"` | Dimension-order routing, arbitration, invalid-packet drop, flit-level `stop` on **8-bit (R1)** and **4-bit (F1)** links |
| Full Tile Worked Example (§7.5) | `sbt "testOnly *TileSpec"` | End-to-end $K=16, J=16, B=4$ shard (`WWR`, `GIN`, `GEM`, `RD`) bit-for-bit against golden model |
| Two-Node Chain Bring-Up (§9.4) | `sbt "testOnly *ChipSpec"` | Live `Host <-> Node 0 <-> Node 1` chain (`REGR`, `REGW`, `TST`, `WWR`/`RD`, `LOOPBACK`) on **R1** and **F1** |

---

## 2. Running a Prompt Through the Verilator `Chip` RTL

Use [`scripts/run_verilator_prompt.py`](scripts/run_verilator_prompt.py) to run a prompt through the **live two-node `Chip` RTL chain** (`Host -> Node 0 -> Node 1 -> Node 0 -> Host`) via `WWR`, `GIN`, `GEM`, and `RD` packets and verify bit-exact agreement with the golden reference in [`scripts/libretpu_host.py`](scripts/libretpu_host.py).

### Built-In Zero-Dependency QA Demo (Runs in Seconds)

```bash
python3 scripts/run_verilator_prompt.py --prompt "What's the capital of France?"
```

Try other prompts as well:

```bash
python3 scripts/run_verilator_prompt.py --prompt "What's the capital of Japan?"
python3 scripts/run_verilator_prompt.py --prompt "What's the capital of Germany?"
```

### Real HuggingFace Model Layer-Offload Verification

If you have `torch` and `transformers` installed, pass `--model` to load a pretrained model, quantize and pack a live shard of its weights and prompt activations, verify bit-exact execution on the Verilator `Chip` RTL, and print the generated answer:

```bash
python3 scripts/run_verilator_prompt.py \
  --model roneneldan/TinyStories-1M \
  --prompt "Once upon a time"

python3 scripts/run_verilator_prompt.py \
  --model HuggingFaceTB/SmolLM-135M-Instruct \
  --prompt "What's the capital of France?"
```

| Model class | Approx. params | Est. Verilator time / token | Recommended flow |
|---|---:|---:|---|
| Built-in QA shard / Micro-QA (`d=64`) | 256 – 100K | **< 1 – 3 s** | Full end-to-end in Verilator |
| `roneneldan/TinyStories-1M` | ~1M | ~15 – 40 s | Full or layer-offload in Verilator |
| `SmolLM-135M` / `Gemma-3-270M` / `TinyLlama-1.1B` | 135M – 1.1B | 15 min – 2 hr | Layer-offload in Verilator; full model on [FPGA](FPGA.md) |

---

## 3. Behavioral Decaying eDRAM Model

`SimEdramMacro` (`src/test/scala/libretpu/mem/EdramControllerSpec.scala`) implements the normative Table 5.1 `MemoryMacroIO` interface and tracks per-row age in cycles:

- Every write or refresh (`ref_req`) resets the addressed row's age to `0`.
- Any row whose age exceeds `retentionCycles` decays to `0`.
- This verifies both **zero-stall background refresh** during compute drain windows and **retention failure** when `REFRESH_CTRL.REF_EN` is cleared (§5.5).

---

## 4. Helper Scripts

- [`scripts/run_tests.sh`](scripts/run_tests.sh) — runs all ChiselSim specs, emits Profile R1 & F1 SystemVerilog, and runs Verilator lint + Yosys synthesis probes.
- [`scripts/libretpu_host.py`](scripts/libretpu_host.py) — reusable Python library for `INT8` quantization, §5.2.1 weight packing, packet encoding, and bit-exact golden math.
- [`scripts/run_verilator_prompt.py`](scripts/run_verilator_prompt.py) — end-to-end prompt runner executing real shards on `PromptRunnerSpec` (`TwoNodeChainHarness`).
