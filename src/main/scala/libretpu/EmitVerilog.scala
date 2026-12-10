package libretpu

import _root_.circt.stage.ChiselStage
import libretpu.common.Params
import libretpu.compute.{BlockLoader, Pe, SystolicArray, Vpu}
import libretpu.link.LinkPort
import libretpu.mem.EdramController
import libretpu.noc.Router
import libretpu.tile.Tile
import libretpu.top.Chip

/** Emits SystemVerilog into `generated/` for the downstream ASIC/FPGA flows.
  *
  * Usage: sbt "runMain libretpu.EmitVerilog"
  */
object EmitVerilog extends App {
  private val firtoolOpts = Array(
    "-disable-all-randomization",
    "-strip-debug-info",
    "-default-layer-specialization=enable",
    // Yosys read_verilog -sv rejects `automatic logic` local variables inside always blocks.
    "--lowering-options=disallowLocalVariables,disallowPackedArrays",
    // Simulation keeps assertions (layers on); this synthesis emit drops them.
    "-disable-layers=Verification,Verification.Assert,Verification.Assume,Verification.Cover",
  )

  private val targetArgs = Array("--target-dir", "generated")

  ChiselStage.emitSystemVerilogFile(new Pe(Params.R1), args = targetArgs, firtoolOpts = firtoolOpts)
  ChiselStage.emitSystemVerilogFile(new SystolicArray(Params.R1), args = targetArgs, firtoolOpts = firtoolOpts)
  ChiselStage.emitSystemVerilogFile(new BlockLoader(Params.R1), args = targetArgs, firtoolOpts = firtoolOpts)
  ChiselStage.emitSystemVerilogFile(new Vpu(Params.R1), args = targetArgs, firtoolOpts = firtoolOpts)
  ChiselStage.emitSystemVerilogFile(new EdramController(Params.R1), args = targetArgs, firtoolOpts = firtoolOpts)
  ChiselStage.emitSystemVerilogFile(new Tile(Params.R1), args = targetArgs, firtoolOpts = firtoolOpts)
  ChiselStage.emitSystemVerilogFile(new Router(Params.R1), args = targetArgs, firtoolOpts = firtoolOpts)
  ChiselStage.emitSystemVerilogFile(new LinkPort(Params.R1), args = targetArgs, firtoolOpts = firtoolOpts)
  ChiselStage.emitSystemVerilogFile(new Chip(Params.R1), args = targetArgs, firtoolOpts = firtoolOpts)
  println("SystemVerilog written to generated/")
}
