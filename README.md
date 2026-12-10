# libretpuv2

Chisel RTL for LibreTPU, implemented on IHP SG13G2 through LibrePDK and GNU
Highway, with an FPGA emulation profile (Profile F1) for the Sipeed Tang Nano
20K (Gowin GW2AR-18 with on-package 8 MB SDR SDRAM).

## Documentation

- `docs/spec/` — the LibreTPU specification, version 1.0 (draft), in LaTeX (`LibreTPU-SPEC-1.0-draft.pdf` in Git LFS)
- [ROADMAP.md](ROADMAP.md) — implementation milestones (M0–M8)
- [SIMULATION.md](SIMULATION.md) — running unit, tile, decaying-eDRAM, and two-node chain simulations in Verilator / ChiselSim
- [FPGA.md](FPGA.md) — building Profile F1 for Tang Nano 20K (GW2AR-18) and chaining FPGAs for real-time test inference
- `Open Source TPU PyTorch Roadmap.md` and `Enhancing LibreTPU Documentation for Gemini CLI.pdf` — the two source documents

## Specification

```bash
cd docs/spec && latexmk -pdf -outdir=build main.tex   # build/main.pdf
```

## Toolchain

JDK 21, sbt 1.10.6, Verilator (ChiselSim) and Yosys (synthesis probe).
Chisel 7.17.0 / Scala 2.13.18, pinned in `build.sbt`.

```bash
sbt test                                  # ChiselSim specs (Verilator)
sbt "runMain libretpu.EmitVerilog"        # Profile R1 SystemVerilog -> generated/
sbt "runMain libretpu.EmitFpgaVerilog"    # Profile F1 (Tang Nano 20K) -> generated/fpga/
verilator --lint-only -Wall -Wno-PINCONNECTEMPTY -Wno-UNUSEDSIGNAL --top-module Chip generated/*.sv
yosys -p "read_verilog -sv generated/*.sv; hierarchy -top Chip; proc; flatten; opt -full; stat"
```

Cell mapping with LibreStandardCells runs in the Highway image
(`leviathanch/highway`): the Yosys installed on this workstation hangs in ABC.
