package libretpu.compute

import chisel3._
import chisel3.util.log2Ceil
import libretpu.common.Params

/** Weight-stationary N x N systolic array with west-edge activation skew registers
  * and B_max x N saturating INT32 column accumulators (Specification §4.3–§4.5, R-4.1, R-4.3).
  */
class SystolicArray(val p: Params = Params.R1) extends Module {
  private val n       = p.arraySize
  private val vecBits = math.max(1, log2Ceil(p.maxBatch))
  private val pipeLen = 2 * n - 1 // max latency: col (n-1), row (n-1) exits at cycle 2N-1

  val io = IO(new Bundle {
    // Weight loading (1 cycle for all N^2 weights)
    val wIn   = Input(Vec(n, Vec(n, SInt(p.dataWidth.W))))
    val wLoad = Input(Bool())

    // Activation vector launch (1 vector per cycle, unskewed at input)
    val aIn     = Input(Vec(n, SInt(p.dataWidth.W)))
    val aValid  = Input(Bool())
    val aVecIdx = Input(UInt(vecBits.W))

    // Accumulator control and readout
    val accClear  = Input(Bool())
    val accOut    = Output(Vec(p.maxBatch, Vec(n, SInt(p.accWidth.W))))
    val ovfSticky = Output(Bool())
    val busy      = Output(Bool())
  })

  // Instantiate N x N grid of PEs
  val pes = Seq.tabulate(n, n) { (_, _) => Module(new Pe(p)) }

  // West-edge triangular skew registers: row i delayed by i cycles
  val skewedA = Wire(Vec(n, SInt(p.dataWidth.W)))
  for (i <- 0 until n) {
    var sig = io.aIn(i)
    for (_ <- 0 until i) {
      sig = RegNext(sig, 0.S(p.dataWidth.W))
    }
    skewedA(i) := sig
  }

  // Wire PEs: activations west -> east, partial sums north -> south
  for (i <- 0 until n; j <- 0 until n) {
    pes(i)(j).io.wIn     := io.wIn(i)(j)
    pes(i)(j).io.wLoad   := io.wLoad
    pes(i)(j).io.aWest   := (if (j == 0) skewedA(i) else pes(i)(j - 1).io.aEast)
    pes(i)(j).io.psNorth := (if (i == 0) 0.S(p.accWidth.W) else pes(i - 1)(j).io.psSouth)
  }

  // Pipeline tracking which vector exits each column at row (n-1).
  // A vector launched at cycle t exits column j at cycle t + n + j,
  // corresponding to pipe stage index (n + j - 1).
  val validPipe = RegInit(VecInit(Seq.fill(pipeLen)(false.B)))
  val vecPipe   = RegInit(VecInit(Seq.fill(pipeLen)(0.U(vecBits.W))))

  validPipe(0) := io.aValid
  vecPipe(0)   := io.aVecIdx
  for (k <- 1 until pipeLen) {
    validPipe(k) := validPipe(k - 1)
    vecPipe(k)   := vecPipe(k - 1)
  }

  // B_max x N column accumulators (INT32, saturating)
  val accRegs = RegInit(VecInit(Seq.fill(p.maxBatch)(VecInit(Seq.fill(n)(0.S(p.accWidth.W))))))
  val ovfReg  = RegInit(false.B)

  // Collect PE overflow flags across the array (any active cycle)
  val peOvfAny = pes.flatten.map(_.io.ovf).reduce(_ || _)

  val colOvf = Wire(Vec(n, Bool()))
  for (j <- 0 until n) {
    colOvf(j) := false.B
  }

  when(io.accClear) {
    for (v <- 0 until p.maxBatch; j <- 0 until n) {
      accRegs(v)(j) := 0.S(p.accWidth.W)
    }
    ovfReg := false.B
  }.otherwise {
    for (j <- 0 until n) {
      val stageIdx = n + j - 1
      val colValid = validPipe(stageIdx)
      val colVec   = vecPipe(stageIdx)
      val colSum   = pes(n - 1)(j).io.psSouth

      val curVal         = accRegs(colVec)(j)
      val (nextVal, ovf) = Formats.satAdd(curVal, colSum, p.accWidth)
      when(colValid) {
        accRegs(colVec)(j) := nextVal
        colOvf(j)          := ovf
      }
    }
    val accOvfAny = colOvf.reduce(_ || _)
    when(peOvfAny || accOvfAny) {
      ovfReg := true.B
    }
  }

  io.accOut    := accRegs
  io.ovfSticky := ovfReg
  io.busy      := io.aValid || validPipe.reduce(_ || _)
}
