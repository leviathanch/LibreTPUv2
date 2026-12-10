package libretpu

import _root_.circt.stage.ChiselStage
import libretpu.common.Params
import libretpu.compute.Pe

/** Emits SystemVerilog into `generated/` for the downstream ASIC flow.
  *
  * Usage: sbt "runMain libretpu.EmitVerilog"
  */
object EmitVerilog extends App {
  ChiselStage.emitSystemVerilogFile(
    new Pe(Params.R1),
    args = Array("--target-dir", "generated"),
    firtoolOpts = Array(
      "-disable-all-randomization",
      "-strip-debug-info",
      "-default-layer-specialization=enable",
      // Yosys read_verilog -sv rejects `automatic logic` local variables inside always blocks.
      "--lowering-options=disallowLocalVariables,disallowPackedArrays",
      // Simulation keeps assertions (layers on); this synthesis emit drops them.
      "-disable-layers=Verification,Verification.Assert,Verification.Assume,Verification.Cover",
    ),
  )
  println("SystemVerilog written to generated/")
}
