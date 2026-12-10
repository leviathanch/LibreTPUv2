package libretpu

import _root_.circt.stage.ChiselStage
import libretpu.common.Params
import libretpu.fpga.TangNano20kTop

/** Emits Profile F1 SystemVerilog for the Sipeed Tang Nano 20K (GW2AR-18) into `generated/fpga/`.
  *
  * Usage: sbt "runMain libretpu.EmitFpgaVerilog"
  */
object EmitFpgaVerilog extends App {
  private val firtoolOpts = Array(
    "-disable-all-randomization",
    "-strip-debug-info",
    "-default-layer-specialization=enable",
    "--lowering-options=disallowLocalVariables,disallowPackedArrays",
    "-disable-layers=Verification,Verification.Assert,Verification.Assume,Verification.Cover",
  )

  ChiselStage.emitSystemVerilogFile(
    new TangNano20kTop(Params.F1),
    args = Array("--target-dir", "generated/fpga"),
    firtoolOpts = firtoolOpts,
  )
  println("Profile F1 FPGA SystemVerilog written to generated/fpga/")
}
