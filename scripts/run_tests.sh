#!/usr/bin/env bash
# Run the full LibreTPU verification suite:
#   1. All ChiselSim (Verilator) unit, tile, memory, router, link, and two-node chain specs
#   2. SystemVerilog emission for Profile R1 (ASIC) and Profile F1 (Tang Nano 20K FPGA)
#   3. Verilator --lint-only -Wall on both Chip (R1) and TangNano20kTop (F1)
#   4. Yosys synthesizable-subset probe on both targets
set -euo pipefail

cd "$(dirname "$0")/.."

echo "=== 1/4 Running ChiselSim (Verilator) test suite ==="
sbt test

echo "=== 2/4 Emitting SystemVerilog (Profile R1 + Profile F1) ==="
sbt "runMain libretpu.EmitVerilog"
sbt "runMain libretpu.EmitFpgaVerilog"

echo "=== 3/4 Running Verilator lint ==="
verilator --lint-only -Wall -Wno-PINCONNECTEMPTY -Wno-UNUSEDSIGNAL \
  --top-module Chip generated/*.sv
verilator --lint-only -Wall -Wno-PINCONNECTEMPTY -Wno-UNUSEDSIGNAL \
  --top-module TangNano20kTop generated/fpga/*.sv

echo "=== 4/4 Running Yosys synthesis probe ==="
yosys -q -p "read_verilog -sv generated/*.sv; hierarchy -top Chip; proc; flatten; opt -full; stat"
yosys -q -p "read_verilog -sv generated/fpga/*.sv; hierarchy -top TangNano20kTop; proc; flatten; opt -full; stat"

echo "ALL GATES PASSED."
