package libretpu.compute

import chisel3._
import chisel3.util.{Enum, is, log2Ceil, switch}
import libretpu.common.Params

/** Reads one N x N weight block from a memory bank in row-major order and loads
  * it into the systolic array in one cycle (Specification §4.4, §5.2.1, R-4.2).
  *
  * Timing with memReady = 1: `rowsPerBlock` read cycles + 1 load cycle
  * (exact match to Table 4.2: 2 + 1 = 3 cycles in R1, 8 + 1 = 9 cycles in F1).
  *
  * Byte 0 of each memory row is bits [7:0] (R-3.4).
  * Weight of PE (i, j) is byte (N * i + j) of the block.
  */
class BlockLoader(val p: Params = Params.R1) extends Module {
  private val n          = p.arraySize
  private val totalBytes = n * n
  private val rowBytes   = p.bankRowBytes
  require(totalBytes % rowBytes == 0, s"N^2 ($totalBytes) must be divisible by rowBytes ($rowBytes)")
  val rowsPerBlock: Int  = totalBytes / rowBytes
  private val cntWidth   = log2Ceil(rowsPerBlock + 1)

  val io = IO(new Bundle {
    // Control from TileFsm
    val start   = Input(Bool())
    val baseRow = Input(UInt(p.rowAddrWidth.W))
    val busy    = Output(Bool())
    val done    = Output(Bool())

    // Single-port memory read interface (1-cycle read latency, ready-gated for refresh)
    val memReadEn = Output(Bool())
    val memAddr   = Output(UInt(p.rowAddrWidth.W))
    val memRdata  = Input(UInt(p.bankWidthBits.W))
    val memReady  = Input(Bool())

    // Weight output to SystolicArray
    val weights = Output(Vec(n, Vec(n, SInt(p.dataWidth.W))))
    val wLoad   = Output(Bool())
  })

  // Flat byte buffer holding the first (rowsPerBlock - 1) rows; the final row
  // bypasses directly to `io.weights` on the load cycle to save a cycle and FFs.
  val buf = RegInit(VecInit(Seq.fill(totalBytes)(0.S(p.dataWidth.W))))

  val sIdle :: sRead :: sLoad :: Nil = Enum(3)
  val state    = RegInit(sIdle)
  val reqRow   = RegInit(0.U(p.rowAddrWidth.W))
  val reqCnt   = RegInit(0.U(cntWidth.W))
  val capCnt   = RegInit(0.U(cntWidth.W))
  val rPending = RegInit(false.B)

  io.memReadEn := false.B
  io.memAddr   := reqRow
  io.wLoad     := false.B
  io.done      := false.B
  io.busy      := (state =/= sIdle)

  // Capture returning read data into buffer
  when(rPending) {
    for (r <- 0 until rowsPerBlock) {
      when(capCnt === r.U) {
        for (b <- 0 until rowBytes) {
          buf(r * rowBytes + b) := io.memRdata(b * 8 + 7, b * 8).asSInt
        }
      }
    }
    capCnt := capCnt + 1.U
  }

  rPending := false.B

  switch(state) {
    is(sIdle) {
      when(io.start) {
        reqRow := io.baseRow
        reqCnt := 0.U
        capCnt := 0.U
        state  := sRead
      }
    }

    is(sRead) {
      io.memReadEn := true.B
      io.memAddr   := reqRow
      when(io.memReady) {
        rPending := true.B
        reqRow   := reqRow + 1.U
        reqCnt   := reqCnt + 1.U
        when(reqCnt === (rowsPerBlock - 1).U) {
          state := sLoad
        }
      }
    }

    is(sLoad) {
      // Final row arrives on io.memRdata this cycle; bypass it directly onto io.weights.
      io.wLoad := true.B
      io.done  := true.B
      state    := sIdle
    }
  }

  // Output flat row-major buffer onto 2D weights(i)(j), bypassing the final row on sLoad
  val lastRowStart = (rowsPerBlock - 1) * rowBytes
  for (i <- 0 until n; j <- 0 until n) {
    val idx = i * n + j
    if (idx >= lastRowStart) {
      val b = idx - lastRowStart
      io.weights(i)(j) := Mux(state === sLoad, io.memRdata(b * 8 + 7, b * 8).asSInt, buf(idx))
    } else {
      io.weights(i)(j) := buf(idx)
    }
  }
}
