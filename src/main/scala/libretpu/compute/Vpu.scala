package libretpu.compute

import chisel3._
import libretpu.common.Params

/** Vector processing unit (Specification §3.3, Table 3.1, R-3.3).
  *
  * Purely combinational across `p.arraySize` lanes so zero extra flip-flops are
  * added to the R1 area budget. Applies shift -> ReLU -> optional INT8 saturation.
  */
class Vpu(val p: Params = Params.R1) extends RawModule {
  private val n = p.arraySize

  val io = IO(new Bundle {
    val in       = Input(Vec(n, SInt(p.accWidth.W)))
    val shift    = Input(UInt(4.W))
    val relu     = Input(Bool())
    val sat      = Input(Bool())
    val out      = Output(Vec(n, SInt(p.accWidth.W)))
    val outBytes = Output(Vec(n, UInt(p.dataWidth.W)))
  })

  for (j <- 0 until n) {
    val res = Formats.vpuApply(io.in(j), io.shift, io.relu, io.sat, p.dataWidth, p.accWidth)
    io.out(j)      := res
    io.outBytes(j) := res(p.dataWidth - 1, 0)
  }
}
