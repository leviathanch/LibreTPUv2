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

## 3. Running a Custom Inference Shard in Verilator

To test a custom layer or shard (e.g., one attention projection or MLP block quantized to `INT8`) in Verilator:

1. **Quantize & shard on the host**: split the weight matrix into shards obeying Specification §4.7 ($K \le 128$ multiple of 8, $J \le 64$ multiple of $N$, $K\cdot J \le 256$, $B\cdot K \le 128$, $\text{offset} + B\cdot J\cdot s \le 64$).
2. **Pack weights** in §5.2.1 order (output blocks left-to-right, contraction blocks first-to-last, row-major $N\times N$ inside each block).
3. **Stream packets** into `TileSystemHarness` (single tile) or `TwoNodeChainHarness` (multi-node chain) following the exact sequence in `src/test/scala/libretpu/tile/TileSpec.scala`:
   - `WWR` (opcode 0) $\to$ write packed weight rows (`0x000`–`0x0FF`)
   - `GIN` (opcode 1) $\to$ write activation vectors (`0x100`–`0x17F`)
   - `GEM` (opcode 2) $\to$ run systolic passes with `shift`, `relu`, `sat`
   - `RD` (opcode 3) $\to$ read results (`0x180`–`0x1BF`) and compare against `FormatsRef.vpuApply`

When splitting along the contraction dimension $K$ across multiple nodes, set `sat = 0` (`INT32` partial sums) and sum the returned 32-bit partial results on the host before applying the next layer's shift and saturation.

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
