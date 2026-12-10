package libretpu.mem

import chisel3._
import chisel3.util.{Cat, Enum, is, log2Ceil, switch}
import libretpu.common.Params

/** Timing parameters carried by a memory macro (Specification §5.1.1, Table 5.2, R-5.1). */
final case class MacroTiming(
  tAaNs: Double,
  tWrNs: Double,
  tRefNs: Double,
  tRetNs: Double,
)

object MacroTiming {
  /** Measured extracted-netlist typical 25 C timing of LibrePDK 2T1C eDRAM (Table 5.2). */
  val LibrePdkEdram25C: MacroTiming = MacroTiming(
    tAaNs = 1.02,
    tWrNs = 0.97,
    tRefNs = 2.19,
    tRetNs = 56783.0,
  )

  /** Nominal timing of the Tang Nano 20K (GW2AR-18) on-package SDR SDRAM (Profile F1). */
  val TangNano20kSdram: MacroTiming = MacroTiming(
    tAaNs = 15.0,
    tWrNs = 15.0,
    tRefNs = 60.0,
    tRetNs = 64000000.0,
  )
}

/** Normative single-port memory macro interface with refresh (Specification Table 5.1, R-5.1).
  *
  * Shared by:
  *   - LibrePDK 2T1C eDRAM macros (Profile R1 ASIC)
  *   - Tang Nano 20K SDR SDRAM adapter (Profile F1 FPGA)
  *   - IHP open-PDK SRAM macros (tie ref_busy=0, ready=1)
  *   - Behavioral decaying eDRAM simulation model
  */
class MemoryMacroIO(val p: Params) extends Bundle {
  val csb      = Output(Bool())
  val web      = Output(Bool())
  val addr     = Output(UInt(p.rowAddrWidth.W))
  val din      = Output(UInt(p.bankWidthBits.W))
  val dout     = Input(UInt(p.bankWidthBits.W))
  val ref_req  = Output(Bool())
  val ref_busy = Input(Bool())
  val ready    = Input(Bool())
}

/** Simple synchronous row access port used by the tile and host packet interface. */
class BankPortIO(val p: Params) extends Bundle {
  val req   = Input(Bool())
  val we    = Input(Bool())
  val addr  = Input(UInt(p.rowAddrWidth.W))
  val wdata = Input(UInt(p.bankWidthBits.W))
  val rdata = Output(UInt(p.bankWidthBits.W))
  val ready = Output(Bool())
}

/** Single-bank controller with divider-free refresh scheduling (Specification §5.3–§5.4, R-5.4).
  *
  * Computes refresh cadence directly from `tRetNs` and `clkPeriodNs` by accumulating
  * `clkPeriodNs` against `(tRetNs >> (log2(R_B) + 1))`, matching Eq. (5.2) without a
  * hardware divider.
  */
class BankController(val p: Params = Params.R1, val timing: MacroTiming = MacroTiming.LibrePdkEdram25C) extends Module {
  require((p.bankRows & (p.bankRows - 1)) == 0, s"bankRows (${p.bankRows}) must be a power of two")
  private val rowShift = log2Ceil(p.bankRows) + 1 // divide by 2 * R_B -> 0.5 * T_ret / R_B
  private val tRefNsCeil = math.max(1, math.ceil(timing.tRefNs).toInt)

  val io = IO(new Bundle {
    val tile        = new BankPortIO(p)
    val host        = new BankPortIO(p)
    val macroIf     = new MemoryMacroIO(p)
    // Refresh control from NodeRegBank
    val refEn       = Input(Bool())
    val refNow      = Input(Bool())
    val tRetNs      = Input(UInt(32.W))
    val clkPeriodNs = Input(UInt(32.W))
    // Stats (1-cycle pulses aggregated by EdramController)
    val refDonePulse   = Output(Bool())
    val tileStallPulse = Output(Bool())
  })

  // Refresh cadence accumulator (in nanoseconds):
  // Fires when refTimeAcc * (2 * R_B) >= tRetNs  <=>  refTimeAcc >= 0.5 * tRetNs / R_B
  val refTimeAcc     = RegInit(0.U((32 - rowShift).W))
  val refDue         = RegInit(false.B)
  val refNowPending  = RegInit(false.B)
  val refRow         = RegInit(0.U(p.rowAddrWidth.W))

  // Refresh stall state machine
  val sNormal :: sRef :: Nil = Enum(2)
  val state      = RegInit(sNormal)
  val stallCnt   = RegInit(0.U(8.W))
  val stallTime  = RegInit(0.U(16.W))

  when(io.refNow) {
    refNowPending := true.B
  }

  // Advance refresh timer when enabled
  when(!io.refEn) {
    refTimeAcc := 0.U
    refDue     := false.B
  }.elsewhen(state === sNormal && !refDue) {
    val nextTime   = refTimeAcc + io.clkPeriodNs(31 - rowShift, 0)
    val scaledTime = Cat(nextTime, 0.U(rowShift.W))
    when(scaledTime >= io.tRetNs && io.tRetNs =/= 0.U) {
      refTimeAcc := 0.U
      refDue     := true.B
    }.otherwise {
      refTimeAcc := nextTime
    }
  }

  // Defaults
  io.macroIf.csb     := true.B
  io.macroIf.web     := true.B
  io.macroIf.addr    := 0.U
  io.macroIf.din     := 0.U
  io.macroIf.ref_req := false.B

  io.tile.rdata      := io.macroIf.dout
  io.tile.ready      := false.B
  io.host.rdata      := io.macroIf.dout
  io.host.ready      := false.B

  io.refDonePulse    := false.B
  io.tileStallPulse  := false.B

  val wantRefresh = (io.refEn && refDue) || refNowPending

  switch(state) {
    is(sNormal) {
      when(wantRefresh) {
        // Start a refresh cycle (bank owns macro for at least N_stall cycles, Eq. 5.1)
        io.macroIf.ref_req := true.B
        io.macroIf.addr    := refRow
        refDue             := false.B
        refNowPending      := false.B
        stallCnt           := 1.U
        stallTime          := io.clkPeriodNs(15, 0)
        state              := sRef
        when(io.tile.req) {
          io.tileStallPulse := true.B
        }
      }.elsewhen(io.tile.req) {
        io.macroIf.csb  := false.B
        io.macroIf.web  := !io.tile.we
        io.macroIf.addr := io.tile.addr
        io.macroIf.din  := io.tile.wdata
        io.tile.ready   := io.macroIf.ready && !io.macroIf.ref_busy
      }.elsewhen(io.host.req) {
        io.macroIf.csb  := false.B
        io.macroIf.web  := !io.host.we
        io.macroIf.addr := io.host.addr
        io.macroIf.din  := io.host.wdata
        io.host.ready   := io.macroIf.ready && !io.macroIf.ref_busy
      }
    }

    is(sRef) {
      // Hold off tile/host while refresh owns the bank; count tile stalls
      when(io.tile.req) {
        io.tileStallPulse := true.B
      }
      val nextCnt  = stallCnt + 1.U
      val nextTime = stallTime + io.clkPeriodNs(15, 0)
      stallCnt  := nextCnt
      stallTime := nextTime

      // Eq. (5.1): N_stall = max(2, ceil(T_REF / T_clk)), and also wait for macro ref_busy to clear
      val minCyclesMet = (stallCnt >= 1.U) && (nextTime >= tRefNsCeil.U)
      when(minCyclesMet && !io.macroIf.ref_busy) {
        refRow          := refRow + 1.U
        io.refDonePulse := true.B
        state           := sNormal
      }
    }
  }
}

/** Dual-bank memory controller with ping-pong access and refresh statistics
  * (Specification §5.2–§5.4, R-5.2, R-5.4, R-5.6).
  */
class EdramController(val p: Params = Params.R1, val timing: MacroTiming = MacroTiming.LibrePdkEdram25C) extends Module {
  val io = IO(new Bundle {
    // Tile bank-selected port
    val tileBank = Input(UInt(1.W))
    val tile     = new BankPortIO(p)

    // Host/packet bank-selected port (simultaneous access when hostBank != tileBank)
    val hostBank = Input(UInt(1.W))
    val host     = new BankPortIO(p)

    // External memory macros (Bank 0 and Bank 1)
    val banks = Vec(p.bankCount, new MemoryMacroIO(p))

    // Refresh control and statistics (wired to NodeRegBank)
    val refEn       = Input(Bool())
    val refNow      = Input(Bool())
    val tRetNs      = Input(UInt(32.W))
    val clkPeriodNs = Input(UInt(32.W))
    val refreshStat = Output(UInt(32.W))
  })

  val ctrls = Seq.fill(p.bankCount)(Module(new BankController(p, timing)))

  for (b <- 0 until p.bankCount) {
    ctrls(b).io.macroIf     <> io.banks(b)
    ctrls(b).io.refEn       := io.refEn
    ctrls(b).io.refNow      := io.refNow
    ctrls(b).io.tRetNs      := io.tRetNs
    ctrls(b).io.clkPeriodNs := io.clkPeriodNs

    ctrls(b).io.tile.req   := io.tile.req && (io.tileBank === b.U)
    ctrls(b).io.tile.we    := io.tile.we
    ctrls(b).io.tile.addr  := io.tile.addr
    ctrls(b).io.tile.wdata := io.tile.wdata

    ctrls(b).io.host.req   := io.host.req && (io.hostBank === b.U)
    ctrls(b).io.host.we    := io.host.we
    ctrls(b).io.host.addr  := io.host.addr
    ctrls(b).io.host.wdata := io.host.wdata
  }

  // Register bank selection for 1-cycle-latency read data muxing
  val tileReadBank = RegNext(io.tileBank, 0.U(1.W))
  val hostReadBank = RegNext(io.hostBank, 0.U(1.W))

  io.tile.ready := Mux(io.tileBank === 0.U, ctrls(0).io.tile.ready, ctrls(1).io.tile.ready)
  io.tile.rdata := Mux(tileReadBank === 0.U, ctrls(0).io.tile.rdata, ctrls(1).io.tile.rdata)

  io.host.ready := Mux(io.hostBank === 0.U, ctrls(0).io.host.ready, ctrls(1).io.host.ready)
  io.host.rdata := Mux(hostReadBank === 0.U, ctrls(0).io.host.rdata, ctrls(1).io.host.rdata)

  // Refresh statistics (Table 8.1 REFRESH_STAT):
  // Bits 15:0 = refresh cycles completed, Bits 31:16 = cycles tile waited for refresh
  val refDoneCnt   = RegInit(0.U(16.W))
  val tileStallCnt = RegInit(0.U(16.W))

  val refDoneInc = ctrls(0).io.refDonePulse.asUInt +& ctrls(1).io.refDonePulse.asUInt
  refDoneCnt := refDoneCnt + refDoneInc

  when(ctrls(0).io.tileStallPulse || ctrls(1).io.tileStallPulse) {
    tileStallCnt := tileStallCnt + 1.U
  }

  io.refreshStat := Cat(tileStallCnt, refDoneCnt)
}
