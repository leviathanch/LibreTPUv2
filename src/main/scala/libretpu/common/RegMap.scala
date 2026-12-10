package libretpu.common

import chisel3._
import chisel3.util.{Cat, is, switch}

sealed trait RegAccess
object RegAccess {
  case object RO extends RegAccess
  case object RW extends RegAccess
}

final case class RegDesc(
  addr: Int,
  name: String,
  access: RegAccess,
  resetValue: BigInt,
  summary: String,
)

/** Single source of truth for the LibreTPU register map (Specification Chapter 8).
  *
  * Supplies register metadata for RTL, tests, and host software header generation.
  */
object RegMap {
  // Node register byte offsets (Endpoint 2, Table 8.1)
  val NODE_CHIP_ID       = 0x00
  val NODE_CYCLE_CNT     = 0x04
  val NODE_PKT_RX_CNT    = 0x08
  val NODE_PKT_DROP_CNT  = 0x0c
  val NODE_REFRESH_CTRL  = 0x10
  val NODE_T_RET_NS      = 0x14
  val NODE_CLK_PERIOD_NS = 0x18
  val NODE_REFRESH_STAT  = 0x1c
  val NODE_LOOPBACK      = 0x20
  val NODE_SCRATCH       = 0x24
  val NODE_CLK_SRC       = 0x28

  // Tile register byte offsets (Endpoint 1, Table 8.2 + MEM_PAGE extension for Profile F1)
  val TILE_STATUS   = 0x00
  val TILE_OVF_CNT  = 0x04
  val TILE_CMD_CNT  = 0x08
  val TILE_CYCLES   = 0x0c
  val TILE_CFG      = 0x10
  val TILE_MEM_PAGE = 0x14

  def nodeRegs(p: Params): Seq[RegDesc] = Seq(
    RegDesc(NODE_CHIP_ID,       "CHIP_ID",       RegAccess.RO, p.chipIdValue,          "Implementation ID, spec version, log2(N), k"),
    RegDesc(NODE_CYCLE_CNT,     "CYCLE_CNT",     RegAccess.RO, 0,                      "Core cycles since reset"),
    RegDesc(NODE_PKT_RX_CNT,    "PKT_RX_CNT",    RegAccess.RO, 0,                      "Packets received on host port"),
    RegDesc(NODE_PKT_DROP_CNT,  "PKT_DROP_CNT",  RegAccess.RO, 0,                      "Packets dropped due to invalid format"),
    RegDesc(NODE_REFRESH_CTRL,  "REFRESH_CTRL",  RegAccess.RW, 1,                      "Bit 0: REF_EN, Bit 1: REF_NOW (W1P)"),
    RegDesc(NODE_T_RET_NS,      "T_RET_NS",      RegAccess.RW, p.tRetNsReset,          "Retention time in ns"),
    RegDesc(NODE_CLK_PERIOD_NS, "CLK_PERIOD_NS", RegAccess.RW, p.clkPeriodNsReset,     "Core clock period in ns"),
    RegDesc(NODE_REFRESH_STAT,  "REFRESH_STAT",  RegAccess.RO, 0,                      "15:0 refresh cycles, 31:16 stall cycles"),
    RegDesc(NODE_LOOPBACK,      "LOOPBACK",      RegAccess.RW, 0,                      "Bit 0: host-port flit loopback"),
    RegDesc(NODE_SCRATCH,       "SCRATCH",       RegAccess.RW, 0,                      "Scratch register"),
    RegDesc(NODE_CLK_SRC,       "CLK_SRC",       RegAccess.RW, 0,                      "Bit 0: 0=host RX clk, 1=west RX clk"),
  )

  def tileRegs(p: Params): Seq[RegDesc] = Seq(
    RegDesc(TILE_STATUS,   "TILE_STATUS",   RegAccess.RO, 0, "3:0 state, 4 busy, 5 ovf, 11:8 qocc, 15:12 tileIdx"),
    RegDesc(TILE_OVF_CNT,  "TILE_OVF_CNT",  RegAccess.RO, 0, "Matrix commands with accumulator overflow"),
    RegDesc(TILE_CMD_CNT,  "TILE_CMD_CNT",  RegAccess.RO, 0, "Commands completed including rejected"),
    RegDesc(TILE_CYCLES,   "TILE_CYCLES",   RegAccess.RO, 0, "Total cycles of last completed GEM"),
    RegDesc(TILE_CFG,      "TILE_CFG",      RegAccess.RW, 0, "Bit 0: STEP, Bit 8: GO (W1P)"),
    RegDesc(TILE_MEM_PAGE, "MEM_PAGE",      RegAccess.RW, 0, "SDRAM bank page index for Profile F1 (0 on R1)"),
  )

  /** Generates a C/Python-friendly register address table for the host controller. */
  def emitMarkdownTable(p: Params): String = {
    val sb = new StringBuilder
    sb.append("# LibreTPU Register Map\n\n## Node Registers (Endpoint 2)\n\n")
    sb.append("| Addr | Name | Access | Reset | Summary |\n|---|---|---|---|---|\n")
    for (r <- nodeRegs(p)) {
      sb.append(f"| `0x${r.addr}%02X` | `${r.name}` | ${r.access} | `0x${r.resetValue}%X` | ${r.summary} |\n")
    }
    sb.append("\n## Tile Registers (Endpoint 1)\n\n")
    sb.append("| Addr | Name | Access | Reset | Summary |\n|---|---|---|---|---|\n")
    for (r <- tileRegs(p)) {
      sb.append(f"| `0x${r.addr}%02X` | `${r.name}` | ${r.access} | `0x${r.resetValue}%X` | ${r.summary} |\n")
    }
    sb.toString()
  }
}

/** Simple 32-bit byte-addressed register bus interface. */
class RegBusIO extends Bundle {
  val addr  = Input(UInt(16.W))
  val wdata = Input(UInt(32.W))
  val wen   = Input(Bool())
  val rdata = Output(UInt(32.W))
}

/** Node register bank (Endpoint 2, Specification Table 8.1, R-8.1). */
class NodeRegBank(val p: Params) extends Module {
  val io = IO(new Bundle {
    val bus = new RegBusIO
    // Hardware status inputs
    val pktRxInc      = Input(Bool())
    val pktDropInc    = Input(Bool())
    val refreshStat   = Input(UInt(32.W))
    // Hardware control outputs
    val refEn         = Output(Bool())
    val refNow        = Output(Bool())
    val tRetNs        = Output(UInt(32.W))
    val clkPeriodNs   = Output(UInt(32.W))
    val loopback      = Output(Bool())
    val clkSrc        = Output(Bool())
  })

  val cycleCnt    = RegInit(0.U(32.W))
  val pktRxCnt    = RegInit(0.U(32.W))
  val pktDropCnt  = RegInit(0.U(32.W))
  val refEnReg    = RegInit(true.B)
  val tRetReg     = RegInit(p.tRetNsReset.U(32.W))
  val clkPerReg   = RegInit(p.clkPeriodNsReset.U(32.W))
  val loopbackReg = RegInit(false.B)
  val scratchReg  = RegInit(0.U(32.W))
  val clkSrcReg   = RegInit(false.B)

  cycleCnt := cycleCnt + 1.U
  when(io.pktRxInc)   { pktRxCnt   := pktRxCnt + 1.U }
  when(io.pktDropInc) { pktDropCnt := pktDropCnt + 1.U }

  // Write-1-pulse for REF_NOW
  io.refNow := io.bus.wen && (io.bus.addr === RegMap.NODE_REFRESH_CTRL.U) && io.bus.wdata(1)

  when(io.bus.wen) {
    switch(io.bus.addr) {
      is(RegMap.NODE_REFRESH_CTRL.U)  { refEnReg    := io.bus.wdata(0) }
      is(RegMap.NODE_T_RET_NS.U)      { tRetReg     := io.bus.wdata }
      is(RegMap.NODE_CLK_PERIOD_NS.U) { clkPerReg   := io.bus.wdata }
      is(RegMap.NODE_LOOPBACK.U)      { loopbackReg := io.bus.wdata(0) }
      is(RegMap.NODE_SCRATCH.U)       { scratchReg  := io.bus.wdata }
      is(RegMap.NODE_CLK_SRC.U)       { clkSrcReg   := io.bus.wdata(0) }
    }
  }

  io.bus.rdata := 0.U
  switch(io.bus.addr) {
    is(RegMap.NODE_CHIP_ID.U)       { io.bus.rdata := p.chipIdValue.U(32.W) }
    is(RegMap.NODE_CYCLE_CNT.U)     { io.bus.rdata := cycleCnt }
    is(RegMap.NODE_PKT_RX_CNT.U)    { io.bus.rdata := pktRxCnt }
    is(RegMap.NODE_PKT_DROP_CNT.U)  { io.bus.rdata := pktDropCnt }
    is(RegMap.NODE_REFRESH_CTRL.U)  { io.bus.rdata := refEnReg.asUInt }
    is(RegMap.NODE_T_RET_NS.U)      { io.bus.rdata := tRetReg }
    is(RegMap.NODE_CLK_PERIOD_NS.U) { io.bus.rdata := clkPerReg }
    is(RegMap.NODE_REFRESH_STAT.U)  { io.bus.rdata := io.refreshStat }
    is(RegMap.NODE_LOOPBACK.U)      { io.bus.rdata := loopbackReg.asUInt }
    is(RegMap.NODE_SCRATCH.U)       { io.bus.rdata := scratchReg }
    is(RegMap.NODE_CLK_SRC.U)       { io.bus.rdata := clkSrcReg.asUInt }
  }

  io.refEn       := refEnReg
  io.tRetNs      := tRetReg
  io.clkPeriodNs := clkPerReg
  io.loopback    := loopbackReg
  io.clkSrc      := clkSrcReg
}

/** Tile register bank (Endpoint 1, Specification Table 8.2 + MEM_PAGE for Profile F1). */
class TileRegBank(val p: Params, val tileIndex: Int = 0) extends Module {
  val io = IO(new Bundle {
    val bus = new RegBusIO
    // Hardware status inputs
    val fsmState   = Input(UInt(4.W))
    val busy       = Input(Bool())
    val ovfSticky  = Input(Bool())
    val queueOcc   = Input(UInt(4.W))
    val ovfCnt     = Input(UInt(32.W))
    val cmdCnt     = Input(UInt(32.W))
    val lastCycles = Input(UInt(32.W))
    // Hardware control outputs
    val stepMode   = Output(Bool())
    val stepGo     = Output(Bool())
    val memPage    = Output(UInt(32.W))
  })

  val stepReg = RegInit(false.B)
  val pageReg = if (p.memPageBits > 0) Some(RegInit(0.U(p.memPageBits.W))) else None

  // Write-1-pulse for GO (bit 8)
  io.stepGo := io.bus.wen && (io.bus.addr === RegMap.TILE_CFG.U) && io.bus.wdata(8)

  when(io.bus.wen) {
    switch(io.bus.addr) {
      is(RegMap.TILE_CFG.U) {
        stepReg := io.bus.wdata(0)
      }
      is(RegMap.TILE_MEM_PAGE.U) {
        pageReg.foreach { r => r := io.bus.wdata(p.memPageBits - 1, 0) }
      }
    }
  }

  val statusWord = Cat(
    0.U(16.W),
    tileIndex.U(4.W),
    io.queueOcc,
    0.U(2.W),
    io.ovfSticky,
    io.busy,
    io.fsmState,
  )

  val pageVal = pageReg.map(_.pad(32)).getOrElse(0.U(32.W))

  io.bus.rdata := 0.U
  switch(io.bus.addr) {
    is(RegMap.TILE_STATUS.U)   { io.bus.rdata := statusWord }
    is(RegMap.TILE_OVF_CNT.U)  { io.bus.rdata := io.ovfCnt }
    is(RegMap.TILE_CMD_CNT.U)  { io.bus.rdata := io.cmdCnt }
    is(RegMap.TILE_CYCLES.U)   { io.bus.rdata := io.lastCycles }
    is(RegMap.TILE_CFG.U)      { io.bus.rdata := stepReg.asUInt }
    is(RegMap.TILE_MEM_PAGE.U) { io.bus.rdata := pageVal }
  }

  io.stepMode := stepReg
  io.memPage  := pageVal
}
