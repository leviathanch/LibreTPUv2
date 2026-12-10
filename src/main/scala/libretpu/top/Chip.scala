package libretpu.top

import chisel3._
import chisel3.util.{Cat, Decoupled, Enum, is, switch}
import libretpu.common.{NodeRegBank, Params, RegBusIO}
import libretpu.link.{LinkDirIO, LinkPort}
import libretpu.mem.{MacroTiming, MemoryMacroIO}
import libretpu.noc.{Router, RouterPort}
import libretpu.tile.{FlitBeat, PktConst, Tile}

/** Complete single-tile LibreTPU node chip (Specification Chapters 2, 6, 7, 8, 9).
  *
  * Integrates:
  *   - Three bidirectional link ports (HOST, WEST, EAST), parameterized for 8-bit (R1) or 4-bit (F1)
  *   - 4-port wormhole dimension-order `Router`
  *   - Local endpoint dispatcher (EP 0 -> Tile command queue, EP 1 -> Tile registers, EP 2 -> Node registers)
  *   - `NodeRegBank` and `Tile` (with external `MemoryMacroIO` for eDRAM / SDR SDRAM)
  */
class Chip(
  val p: Params = Params.R1,
  val timing: MacroTiming = MacroTiming.LibrePdkEdram25C,
) extends Module {
  val io = IO(new Bundle {
    // Bidirectional link ports (Table 9.2)
    val hostTx = new LinkDirIO(p)
    val hostRx = Flipped(new LinkDirIO(p))
    val westTx = new LinkDirIO(p)
    val westRx = Flipped(new LinkDirIO(p))
    val eastTx = new LinkDirIO(p)
    val eastRx = Flipped(new LinkDirIO(p))

    // External memory macros (eDRAM in R1, SDR SDRAM adapter in F1)
    val banks = Vec(p.bankCount, new MemoryMacroIO(p))

    // Debug outputs (driven low in R1, Table 9.2)
    val dbg = Output(UInt(4.W))
  })

  val hostLink = Module(new LinkPort(p))
  val westLink = Module(new LinkPort(p))
  val eastLink = Module(new LinkPort(p))
  val router   = Module(new Router(p, hasNS = false))
  val tile     = Module(new Tile(p, timing, tileIndex = 0))
  val nodeRegs = Module(new NodeRegBank(p))

  // Connect physical links
  hostLink.io.txLink   <> io.hostTx
  hostLink.io.rxLink   <> io.hostRx
  hostLink.io.loopback := nodeRegs.io.loopback

  westLink.io.txLink   <> io.westTx
  westLink.io.rxLink   <> io.westRx
  westLink.io.loopback := false.B

  eastLink.io.txLink   <> io.eastTx
  eastLink.io.rxLink   <> io.eastRx
  eastLink.io.loopback := false.B

  // Connect link ports to router
  router.io.in(RouterPort.HOST) <> hostLink.io.rxOut
  hostLink.io.txIn              <> router.io.out(RouterPort.HOST)

  router.io.in(RouterPort.WEST) <> westLink.io.rxOut
  westLink.io.txIn              <> router.io.out(RouterPort.WEST)

  router.io.in(RouterPort.EAST) <> eastLink.io.rxOut
  eastLink.io.txIn              <> router.io.out(RouterPort.EAST)

  // Connect external memory macros and refresh control
  tile.io.banks       <> io.banks
  tile.io.refEn       := nodeRegs.io.refEn
  tile.io.refNow      := nodeRegs.io.refNow
  tile.io.tRetNs      := nodeRegs.io.tRetNs
  tile.io.clkPeriodNs := nodeRegs.io.clkPeriodNs

  // Node status counters (Table 8.1)
  nodeRegs.io.pktRxInc    := hostLink.io.rxOut.fire && hostLink.io.rxOut.bits.last
  nodeRegs.io.pktDropInc  := router.io.pktDrop
  nodeRegs.io.refreshStat := tile.io.refreshStat

  // ---------------------------------------------------------------------------
  // Local endpoint demux (Router LOCAL output -> EP 0 Tile CMD or EP 1/2 Regs)
  // ---------------------------------------------------------------------------
  val epIdle :: epFwdTile :: epRegCtrl :: epRegRet :: epRegAddr :: epRegLo :: epRegHi :: epRegExec :: epRegTx :: Nil =
    Enum(9)
  val epState = RegInit(epIdle)

  val regEp      = RegInit(0.U(4.W))
  val regType    = RegInit(0.U(4.W))
  val regSeq     = RegInit(0.U(4.W))
  val regNoAck   = RegInit(false.B)
  val regRetAddr = RegInit(0.U(16.W))
  val regByteAdr = RegInit(0.U(16.W))
  val regDataLo  = RegInit(0.U(16.W))
  val regDataHi  = RegInit(0.U(16.W))
  val regRdVal   = RegInit(0.U(32.W))
  val regTxIdx   = RegInit(0.U(3.W))

  val locRx = router.io.out(RouterPort.LOCAL)
  locRx.ready := false.B

  tile.io.cmdRx.valid     := false.B
  tile.io.cmdRx.bits.data := locRx.bits.data
  tile.io.cmdRx.bits.last := locRx.bits.last

  nodeRegs.io.bus.addr  := regByteAdr
  nodeRegs.io.bus.wdata := Cat(regDataHi, regDataLo)
  nodeRegs.io.bus.wen   := false.B

  tile.io.regBus.addr  := regByteAdr
  tile.io.regBus.wdata := Cat(regDataHi, regDataLo)
  tile.io.regBus.wen   := false.B

  val regTx = Wire(Decoupled(new FlitBeat))
  regTx.valid     := false.B
  regTx.bits.data := 0.U
  regTx.bits.last := false.B

  switch(epState) {
    is(epIdle) {
      when(locRx.valid) {
        val ep = locRx.bits.data(3, 0)
        when(ep === PktConst.EP_TILE_CMD.U) {
          // Forward flit 0 directly to Tile
          tile.io.cmdRx.valid := true.B
          locRx.ready         := tile.io.cmdRx.ready
          when(tile.io.cmdRx.ready && !locRx.bits.last) {
            epState := epFwdTile
          }
        }.otherwise {
          // EP 1 (tile regs) or EP 2 (node regs)
          locRx.ready := true.B
          regEp       := ep
          epState     := Mux(locRx.bits.last, epIdle, epRegCtrl)
        }
      }
    }

    is(epFwdTile) {
      tile.io.cmdRx.valid := locRx.valid
      locRx.ready         := tile.io.cmdRx.ready
      when(locRx.valid && tile.io.cmdRx.ready && locRx.bits.last) {
        epState := epIdle
      }
    }

    is(epRegCtrl) {
      locRx.ready := true.B
      when(locRx.valid) {
        regType  := locRx.bits.data(15, 12)
        regSeq   := locRx.bits.data(11, 8)
        regNoAck := locRx.bits.data(0)
        epState  := Mux(locRx.bits.last, epIdle, epRegRet)
      }
    }

    is(epRegRet) {
      locRx.ready := true.B
      when(locRx.valid) {
        regRetAddr := locRx.bits.data
        epState    := Mux(locRx.bits.last, epIdle, epRegAddr)
      }
    }

    is(epRegAddr) {
      locRx.ready := true.B
      when(locRx.valid) {
        regByteAdr := locRx.bits.data
        when(regType === PktConst.TYPE_REGR.U || locRx.bits.last) {
          epState := epRegExec
        }.otherwise {
          epState := epRegLo
        }
      }
    }

    is(epRegLo) {
      locRx.ready := true.B
      when(locRx.valid) {
        regDataLo := locRx.bits.data
        epState   := Mux(locRx.bits.last, epRegExec, epRegHi)
      }
    }

    is(epRegHi) {
      locRx.ready := true.B
      when(locRx.valid) {
        regDataHi := locRx.bits.data
        epState   := epRegExec
      }
    }

    is(epRegExec) {
      when(regType === PktConst.TYPE_REGW.U) {
        when(regEp === PktConst.EP_NODE_REG.U) {
          nodeRegs.io.bus.wen := true.B
        }.elsewhen(regEp === PktConst.EP_TILE_REG.U) {
          tile.io.regBus.wen := true.B
        }
        regTxIdx := 0.U
        epState  := Mux(regNoAck, epIdle, epRegTx)
      }.elsewhen(regType === PktConst.TYPE_REGR.U) {
        regRdVal := Mux(regEp === PktConst.EP_NODE_REG.U, nodeRegs.io.bus.rdata, tile.io.regBus.rdata)
        regTxIdx := 0.U
        epState  := epRegTx
      }.otherwise {
        epState := epIdle
      }
    }

    is(epRegTx) {
      regTx.valid := true.B
      when(regType === PktConst.TYPE_REGR.U) {
        // DATA packet: addr, ctrl (TYPE=DATA, SEQ, LEN=2), lo16, hi16
        val ctrl = Cat(PktConst.TYPE_DATA.U(4.W), regSeq, 2.U(5.W), 0.U(3.W))
        regTx.bits.last := (regTxIdx === 3.U)
        switch(regTxIdx) {
          is(0.U) { regTx.bits.data := regRetAddr }
          is(1.U) { regTx.bits.data := ctrl }
          is(2.U) { regTx.bits.data := regRdVal(15, 0) }
          is(3.U) { regTx.bits.data := regRdVal(31, 16) }
        }
        when(regTx.ready) {
          when(regTxIdx === 3.U) { epState := epIdle }.otherwise { regTxIdx := regTxIdx + 1.U }
        }
      }.otherwise {
        // ACK packet for REGW: addr, ctrl (TYPE=ACK, SEQ, LEN=3), status=0, cycLo=1, cycHi=0
        val ctrl = Cat(PktConst.TYPE_ACK.U(4.W), regSeq, 3.U(5.W), 0.U(3.W))
        regTx.bits.last := (regTxIdx === 4.U)
        switch(regTxIdx) {
          is(0.U) { regTx.bits.data := regRetAddr }
          is(1.U) { regTx.bits.data := ctrl }
          is(2.U) { regTx.bits.data := 0.U }
          is(3.U) { regTx.bits.data := 1.U }
          is(4.U) { regTx.bits.data := 0.U }
        }
        when(regTx.ready) {
          when(regTxIdx === 4.U) { epState := epIdle }.otherwise { regTxIdx := regTxIdx + 1.U }
        }
      }
    }
  }

  // ---------------------------------------------------------------------------
  // Whole-packet arbiter merging tile.io.pktTx and regTx into router LOCAL input
  // ---------------------------------------------------------------------------
  val txIdle :: txFromTile :: txFromReg :: Nil = Enum(3)
  val txArbState = RegInit(txIdle)
  val locTx      = router.io.in(RouterPort.LOCAL)

  locTx.valid       := false.B
  locTx.bits.data   := 0.U
  locTx.bits.last   := false.B
  tile.io.pktTx.ready := false.B
  regTx.ready         := false.B

  switch(txArbState) {
    is(txIdle) {
      when(regTx.valid) {
        locTx.valid     := true.B
        locTx.bits      := regTx.bits
        regTx.ready     := locTx.ready
        when(locTx.ready && !regTx.bits.last) { txArbState := txFromReg }
      }.elsewhen(tile.io.pktTx.valid) {
        locTx.valid         := true.B
        locTx.bits          := tile.io.pktTx.bits
        tile.io.pktTx.ready := locTx.ready
        when(locTx.ready && !tile.io.pktTx.bits.last) { txArbState := txFromTile }
      }
    }
    is(txFromReg) {
      locTx.valid := regTx.valid
      locTx.bits  := regTx.bits
      regTx.ready := locTx.ready
      when(regTx.valid && locTx.ready && regTx.bits.last) { txArbState := txIdle }
    }
    is(txFromTile) {
      locTx.valid         := tile.io.pktTx.valid
      locTx.bits          := tile.io.pktTx.bits
      tile.io.pktTx.ready := locTx.ready
      when(tile.io.pktTx.valid && locTx.ready && tile.io.pktTx.bits.last) { txArbState := txIdle }
    }
  }

  io.dbg := 0.U
}
