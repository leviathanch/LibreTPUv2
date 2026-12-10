package libretpu.compute

import chisel3._

/** Weight-stationary systolic processing element (toolchain smoke module).
  *
  * Dataflow per the PyTorch roadmap document: the weight stays put, the
  * activation streams horizontally (west -> east, one cycle later) and the
  * partial sum propagates vertically (north -> south), adding `a * w`.
  * Both streams are registered so no combinational chain spans the array.
  */
class Pe(val dataWidth: Int, val accWidth: Int) extends Module {
  require(dataWidth > 0, "dataWidth must be positive")
  require(accWidth >= 2 * dataWidth, "accumulator must hold a full product")

  val io = IO(new Bundle {
    val aWest  = Input(UInt(dataWidth.W))
    val aEast  = Output(UInt(dataWidth.W))
    val wIn    = Input(UInt(dataWidth.W))
    val wLoad  = Input(Bool())
    val psNorth = Input(UInt(accWidth.W))
    val psSouth = Output(UInt(accWidth.W))
  })

  val weight = RegInit(0.U(dataWidth.W))
  when(io.wLoad) { weight := io.wIn }

  val product = (io.aWest * weight)(2 * dataWidth - 1, 0)
  io.psSouth := RegNext(io.psNorth + product.pad(accWidth))
  io.aEast := RegNext(io.aWest)
}
