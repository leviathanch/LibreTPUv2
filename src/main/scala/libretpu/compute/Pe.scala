package libretpu.compute

import chisel3._
import libretpu.common.Params

/** Weight-stationary systolic processing element (Specification §4.2, R-3.1, R-3.2, R-4.1).
  *
  * Holds one INT8 weight, multiplies it by the incoming INT8 activation `aWest`
  * (exact 16-bit signed product), and saturating-accumulates into the incoming
  * INT32 partial sum `psNorth`. Both data paths (`aEast` and `psSouth`, plus
  * the saturation overflow indicator `ovf`) are registered so no combinational
  * chain spans more than one multiply and one saturating add.
  */
class Pe(val p: Params = Params.R1) extends Module {
  val io = IO(new Bundle {
    val aWest   = Input(SInt(p.dataWidth.W))
    val aEast   = Output(SInt(p.dataWidth.W))
    val wIn     = Input(SInt(p.dataWidth.W))
    val wLoad   = Input(Bool())
    val psNorth = Input(SInt(p.accWidth.W))
    val psSouth = Output(SInt(p.accWidth.W))
    val ovf     = Output(Bool())
  })

  val weight = RegInit(0.S(p.dataWidth.W))
  when(io.wLoad) { weight := io.wIn }

  // Exact 16-bit signed product, sign-extended to accWidth (32 bits).
  val product   = (io.aWest * weight).pad(p.accWidth)
  val (sum, of) = Formats.satAdd(io.psNorth, product, p.accWidth)

  io.psSouth := RegNext(sum, 0.S(p.accWidth.W))
  io.ovf     := RegNext(of, false.B)
  io.aEast   := RegNext(io.aWest, 0.S(p.dataWidth.W))
}
