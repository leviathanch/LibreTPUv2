package libretpu.fpga

import chisel3._
import chisel3.util.{Cat, Enum, is, switch}
import libretpu.common.Params
import libretpu.mem.MemoryMacroIO

/** Physical SDR SDRAM pin bundle matching the Gowin GW2AR-18 on-package 32-bit
  * 64 Mbit (8 MB) SDRAM on the Sipeed Tang Nano 20K.
  *
  * `dq` is split into `(dqIn, dqOut, dqOe)` so the RTL remains pure synthesizable
  * Verilog; the board-level wrapper binds `IO_sdram_dq = dqOe ? dqOut : 32'bz`.
  */
class SdramPinsIO extends Bundle {
  val cke   = Output(Bool())
  val cs_n  = Output(Bool())
  val ras_n = Output(Bool())
  val cas_n = Output(Bool())
  val we_n  = Output(Bool())
  val ba    = Output(UInt(2.W))
  val addr  = Output(UInt(11.W))
  val dqm   = Output(UInt(4.W))
  val dqIn  = Input(UInt(32.W))
  val dqOut = Output(UInt(32.W))
  val dqOe  = Output(Bool())
}

/** Adapts LibreTPU's dual-bank `MemoryMacroIO` (Table 5.1) to the Tang Nano 20K's
  * single 32-bit on-package SDR SDRAM.
  *
  * Preserves real DRAM refresh semantics: `ref_req` from `EdramController` issues
  * a genuine SDRAM `AUTO_REFRESH` command while asserting `ref_busy` and dropping
  * `ready`. Each 64-bit LibreTPU row maps to two consecutive 32-bit SDRAM words,
  * indexed by `(bankSel, memPage[12:0], rowAddr[5:0])`.
  */
class SdramMemoryAdapter(val p: Params = Params.F1, val casLatency: Int = 2) extends Module {
  require(p.bankWidthBits == 64, "SdramMemoryAdapter assumes 64-bit LibreTPU rows (2 x 32-bit SDRAM words)")

  val io = IO(new Bundle {
    val banks   = Vec(p.bankCount, Flipped(new MemoryMacroIO(p)))
    val memPage = Input(UInt(32.W))
    val sdram   = new SdramPinsIO
  })

  // SDR SDRAM command encodings: {cs_n, ras_n, cas_n, we_n}
  private val CMD_NOP   = "b0111".U(4.W)
  private val CMD_ACT   = "b0011".U(4.W)
  private val CMD_READ  = "b0101".U(4.W)
  private val CMD_WRITE = "b0100".U(4.W)
  private val CMD_PRE   = "b0010".U(4.W)
  private val CMD_REF   = "b0001".U(4.W)
  private val CMD_MRS   = "b0000".U(4.W)

  val sInitWait :: sInitPre :: sInitRef1 :: sInitRef2 :: sInitMrs :: sIdle :: sAct :: sRd0 :: sRd1 :: sRdWait :: sWr0 :: sWr1 :: sPre :: sRef :: Nil =
    Enum(14)
  val state = RegInit(sInitWait)
  val timer = RegInit(100.U(16.W)) // power-up settle counter

  val activeBank = RegInit(0.U(1.W))
  val activeWe   = RegInit(false.B)
  val activeRow  = RegInit(0.U(11.W))
  val activeCol  = RegInit(0.U(8.W))
  val activeBa   = RegInit(0.U(2.W))
  val wrDataReg  = RegInit(0.U(64.W))
  val rdLoReg    = RegInit(0.U(32.W))
  val doutRegs   = RegInit(VecInit(Seq.fill(p.bankCount)(0.U(64.W))))

  // Default SDRAM command = NOP
  val cmd = WireInit(CMD_NOP)
  io.sdram.cke   := true.B
  io.sdram.cs_n  := cmd(3)
  io.sdram.ras_n := cmd(2)
  io.sdram.cas_n := cmd(1)
  io.sdram.we_n  := cmd(0)
  io.sdram.ba    := activeBa
  io.sdram.addr  := 0.U
  io.sdram.dqm   := 0.U
  io.sdram.dqOut := 0.U
  io.sdram.dqOe  := false.B

  val inRefresh = (state === sRef)
  val isIdle    = (state === sIdle)

  for (b <- 0 until p.bankCount) {
    io.banks(b).dout     := doutRegs(b)
    io.banks(b).ref_busy := inRefresh
    io.banks(b).ready    := isIdle
  }

  val anyRefReq = io.banks(0).ref_req || io.banks(1).ref_req
  val b0Req     = !io.banks(0).csb
  val b1Req     = !io.banks(1).csb

  // Map (bank, memPage[12:0], row[5:0]) -> SDRAM {ba[1:0], row[10:0], col[7:1]}
  // 2 banks x 8192 pages x 64 rows x 2 words = 2,097,152 32-bit words = 8 MB
  def mapAddr(bankId: UInt, rowIdx: UInt): (UInt, UInt, UInt) = {
    val linear64 = Cat(bankId, io.memPage(12, 0), rowIdx) // 20 bits of 64-bit row index
    val ba       = linear64(19, 18)
    val sRow     = linear64(17, 7)
    val sCol     = Cat(linear64(6, 0), 0.U(1.W)) // even 32-bit word address
    (ba, sRow, sCol)
  }

  switch(state) {
    is(sInitWait) {
      when(timer === 0.U) {
        cmd           := CMD_PRE
        io.sdram.addr := "b10000000000".U // A10 = 1: precharge all banks
        timer         := 2.U
        state         := sInitPre
      }.otherwise {
        timer := timer - 1.U
      }
    }

    is(sInitPre) {
      when(timer === 0.U) {
        cmd   := CMD_REF
        timer := 5.U
        state := sInitRef1
      }.otherwise { timer := timer - 1.U }
    }

    is(sInitRef1) {
      when(timer === 0.U) {
        cmd   := CMD_REF
        timer := 5.U
        state := sInitRef2
      }.otherwise { timer := timer - 1.U }
    }

    is(sInitRef2) {
      when(timer === 0.U) {
        cmd           := CMD_MRS
        // Burst length = 1, sequential, CAS latency = 2
        io.sdram.ba   := 0.U
        io.sdram.addr := "b00000100000".U
        timer         := 2.U
        state         := sInitMrs
      }.otherwise { timer := timer - 1.U }
    }

    is(sInitMrs) {
      when(timer === 0.U) { state := sIdle }.otherwise { timer := timer - 1.U }
    }

    is(sIdle) {
      when(anyRefReq) {
        cmd   := CMD_REF
        timer := 5.U // tRFC >= 60 ns (4-6 cycles at 50-80 MHz)
        state := sRef
      }.elsewhen(b0Req || b1Req) {
        val selBank = Mux(b0Req, 0.U(1.W), 1.U(1.W))
        val selRow  = Mux(b0Req, io.banks(0).addr, io.banks(1).addr)
        val selWe   = Mux(b0Req, !io.banks(0).web, !io.banks(1).web)
        val selDin  = Mux(b0Req, io.banks(0).din, io.banks(1).din)
        val (ba, sRow, sCol) = mapAddr(selBank, selRow)

        activeBank    := selBank
        activeWe      := selWe
        activeBa      := ba
        activeRow     := sRow
        activeCol     := sCol
        wrDataReg     := selDin
        cmd           := CMD_ACT
        io.sdram.ba   := ba
        io.sdram.addr := sRow
        timer         := 1.U // tRCD
        state         := sAct
      }
    }

    is(sAct) {
      when(timer === 0.U) {
        state := Mux(activeWe, sWr0, sRd0)
      }.otherwise { timer := timer - 1.U }
    }

    is(sWr0) {
      cmd            := CMD_WRITE
      io.sdram.addr  := Cat(0.U(3.W), activeCol)
      io.sdram.dqOut := wrDataReg(31, 0)
      io.sdram.dqOe  := true.B
      state          := sWr1
    }

    is(sWr1) {
      cmd            := CMD_WRITE
      io.sdram.addr  := Cat(0.U(3.W), activeCol + 1.U)
      io.sdram.dqOut := wrDataReg(63, 32)
      io.sdram.dqOe  := true.B
      timer          := 1.U // tWR
      state          := sPre
    }

    is(sRd0) {
      cmd           := CMD_READ
      io.sdram.addr := Cat(0.U(3.W), activeCol)
      state         := sRd1
    }

    is(sRd1) {
      cmd           := CMD_READ
      io.sdram.addr := Cat(0.U(3.W), activeCol + 1.U)
      timer         := casLatency.U
      state         := sRdWait
    }

    is(sRdWait) {
      when(timer === 1.U) {
        rdLoReg := io.sdram.dqIn
        timer   := 0.U
      }.elsewhen(timer === 0.U) {
        doutRegs(activeBank) := Cat(io.sdram.dqIn, rdLoReg)
        timer                := 0.U
        state                := sPre
      }.otherwise {
        timer := timer - 1.U
      }
    }

    is(sPre) {
      when(timer === 0.U) {
        cmd           := CMD_PRE
        io.sdram.addr := "b10000000000".U
        state         := sIdle
      }.otherwise { timer := timer - 1.U }
    }

    is(sRef) {
      when(timer === 0.U) { state := sIdle }.otherwise { timer := timer - 1.U }
    }
  }
}
