# libretpuv2

Chisel RTL for LibreTPU, implemented on IHP SG13G2 through LibrePDK and GNU
Highway.

- `docs/spec/` — the LibreTPU specification, version 1.0 (draft), in LaTeX
- [ROADMAP.md](ROADMAP.md) — the implementation plan for the specification
- `Open Source TPU PyTorch Roadmap.md` and `Enhancing LibreTPU Documentation for
  Gemini CLI.pdf` — the two source documents

## Specification

```
cd docs/spec && latexmk -pdf -outdir=build main.tex   # build/main.pdf
```

## Toolchain

JDK 21, sbt 1.10.6, Verilator (ChiselSim) and Yosys (synthesis probe).
Chisel 7.17.0 / Scala 2.13.18, pinned in `build.sbt`.

```
sbt test                              # ChiselSim specs (Verilator)
sbt "runMain libretpu.EmitVerilog"    # SystemVerilog -> generated/
verilator --lint-only -Wall generated/*.sv
yosys -p "read_verilog -sv generated/*.sv; hierarchy -top <Top>; proc; flatten; opt -full; stat"
```

Cell mapping with LibreStandardCells runs in the Highway image
(`leviathanch/highway`): the Yosys installed on this workstation hangs in ABC.
