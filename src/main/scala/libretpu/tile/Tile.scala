package libretpu.tile

import chisel3._
import chisel3.util.{Cat, Decoupled, Enum, is, switch}
import libretpu.common.{Params, RegBusIO, TileRegBank}
import libretpu.mem.{EdramController, MacroTiming, MemoryMacroIO}

/** Complete LibreTPU compute tile (Specification Chapters 4, 5, 7, 8).
  *
  * Accepts `CMD` packets on `cmdRx` (Endpoint 0), executes `WWR`, `GIN`, `GEM`,
  * `RD`, and `TST` in arrival order, and emits `ACK` or `DATA` response packets
  * on `pktTx`. Register accesses (Endpoint 1) go to `TileRegBank`.
  */
class Tile(
  val p: Params = Params.R1,
  val timing: MacroTiming = MacroTiming.LibrePdkEdram25C,
  val tileIndex: Int = 0,
) extends Module {
  val io = IO(new Bundle {
    // Packet interfaces to Router (Endpoint 0)
    val cmdRx = Flipped(Decoupled(new FlitBeat))
    val pktTx = Decoupled(new FlitBeat)

    // Register interface from Router (Endpoint 1)
    val regBus = new RegBusIO

    // External dual-bank memory macros
    val banks = Vec(p.bankCount, new MemoryMacroIO(p))

    // Refresh control and statistics (wired to NodeRegBank)
    val refEn       = Input(Bool())
    val refNow      = Input(Bool())
    val tRetNs      = Input(UInt(32.W))
    val clkPeriodNs = Input(UInt(32.W))
    val refreshStat = Output(UInt(32.W))
  })

  val memCtrl = Module(new EdramController(p, timing))
  val fsm     = Module(new TileFsm(p))
  val regBank = Module(new TileRegBank(p, tileIndex))

  // Wire memory controller refresh & external macros
  memCtrl.io.banks       <> io.banks
  memCtrl.io.refEn       := io.refEn
  memCtrl.io.refNow      := io.refNow
  memCtrl.io.tRetNs      := io.tRetNs
  memCtrl.io.clkPeriodNs := io.clkPeriodNs
  io.refreshStat         := memCtrl.io.refreshStat

  // Wire TileFsm to EdramController's tile port
  memCtrl.io.tileBank := fsm.io.memBank
  memCtrl.io.tile     <> fsm.io.mem

  // Tile register counters
  val ovfCntReg   = RegInit(0.U(32.W))
  val cmdCntReg   = RegInit(0.U(32.W))
  val lastCycReg  = RegInit(0.U(32.W))
  val ovfStickyR  = RegInit(false.B)

  // Command parser & executor state machine
  val sRxAddr :: sRxCtrl :: sRxRet :: sRxW1 :: sRxBody :: sExecWwr :: sExecGinRead :: sExecGinWrite :: sExecGem :: sExecRdRead :: sExecRdCap :: sTxAck :: sTxData :: Nil =
    Enum(13)
  val state = RegInit(sRxAddr)

  // Latched packet metadata
  val rxSeq     = RegInit(0.U(4.W))
  val rxLen     = RegInit(0.U(5.W))
  val rxNoAck   = RegInit(false.B)
  val rxRetAddr = RegInit(0.U(16.W))
  val rxWord1   = RegInit(0.U(16.W))
  val rxWord2   = RegInit(0.U(16.W))
  val rxWord3   = RegInit(0.U(16.W))
  val flitCnt   = RegInit(0.U(5.W))

  // Bulk data buffer for WWR / GIN / RD (up to 31 payload flits)
  val dataBuf   = Reg(Vec(31, UInt(16.W)))
  val dataCount = RegInit(0.U(5.W))
  val opIdx     = RegInit(0.U(6.W))

  // ACK status fields
  val ackOvf      = RegInit(false.B)
  val ackRejected = RegInit(false.B)
  val ackTstPass  = RegInit(false.B)
  val ackCycles   = RegInit(0.U(32.W))
  val cmdCycCnt   = RegInit(0.U(32.W))
  val txIdx       = RegInit(0.U(6.W))
  val rdByteCnt   = RegInit(0.U(8.W))
  val rdCurAddr   = RegInit(0.U(10.W))

  // Defaults
  io.cmdRx.ready   := false.B
  io.pktTx.valid   := false.B
  io.pktTx.bits.data := 0.U
  io.pktTx.bits.last := false.B

  fsm.io.start    := false.B
  fsm.io.desc     := GemDesc.decode(rxWord1, rxWord2, rxWord3)
  fsm.io.stepMode := regBank.io.stepMode
  fsm.io.stepGo   := regBank.io.stepGo

  memCtrl.io.hostBank   := 0.U
  memCtrl.io.host.req   := false.B
  memCtrl.io.host.we    := false.B
  memCtrl.io.host.addr  := 0.U
  memCtrl.io.host.wdata := 0.U

  // Wire TileRegBank
  regBank.io.bus        <> io.regBus
  regBank.io.fsmState   := fsm.io.fsmState
  regBank.io.busy       := (state =/= sRxAddr) || fsm.io.busy
  regBank.io.ovfSticky  := ovfStickyR
  regBank.io.queueOcc   := Mux(state === sRxAddr, 0.U, 1.U)
  regBank.io.ovfCnt     := ovfCntReg
  regBank.io.cmdCnt     := cmdCntReg
  regBank.io.lastCycles := lastCycReg

  when(state =/= sRxAddr && state =/= sTxAck && state =/= sTxData) {
    cmdCycCnt := cmdCycCnt + 1.U
  }

  val opcode = rxWord1(15, 12)

  switch(state) {
    is(sRxAddr) {
      io.cmdRx.ready := true.B
      when(io.cmdRx.valid) {
        cmdCycCnt := 1.U
        state     := sRxCtrl
      }
    }

    is(sRxCtrl) {
      io.cmdRx.ready := true.B
      when(io.cmdRx.valid) {
        rxSeq   := io.cmdRx.bits.data(11, 8)
        rxLen   := io.cmdRx.bits.data(7, 3)
        rxNoAck := io.cmdRx.bits.data(0)
        state   := Mux(io.cmdRx.bits.last || io.cmdRx.bits.data(7, 3) < 2.U, sRxAddr, sRxRet)
      }
    }

    is(sRxRet) {
      io.cmdRx.ready := true.B
      when(io.cmdRx.valid) {
        rxRetAddr := io.cmdRx.bits.data
        state     := sRxW1
      }
    }

    is(sRxW1) {
      io.cmdRx.ready := true.B
      when(io.cmdRx.valid) {
        rxWord1   := io.cmdRx.bits.data
        flitCnt   := 0.U
        dataCount := 0.U
        when(io.cmdRx.bits.last || rxLen === 2.U) {
          // 2-word command (e.g. TST)
          val op = io.cmdRx.bits.data(15, 12)
          when(op === PktConst.OP_TST.U) {
            ackOvf      := false.B
            ackRejected := false.B
            ackTstPass  := (io.cmdRx.bits.data(7, 0) === 0.U)
            ackCycles   := cmdCycCnt
            cmdCntReg   := cmdCntReg + 1.U
            txIdx       := 0.U
            state       := Mux(rxNoAck, sRxAddr, sTxAck)
          }.otherwise {
            ackOvf      := false.B
            ackRejected := true.B
            ackTstPass  := false.B
            ackCycles   := cmdCycCnt
            cmdCntReg   := cmdCntReg + 1.U
            txIdx       := 0.U
            state       := Mux(rxNoAck, sRxAddr, sTxAck)
          }
        }.otherwise {
          state := sRxBody
        }
      }
    }

    is(sRxBody) {
      io.cmdRx.ready := true.B
      when(io.cmdRx.valid) {
        when(flitCnt === 0.U) { rxWord2 := io.cmdRx.bits.data }
        when(flitCnt === 1.U) { rxWord3 := io.cmdRx.bits.data }
        dataBuf(flitCnt) := io.cmdRx.bits.data
        val nextCnt = flitCnt + 1.U
        flitCnt   := nextCnt
        dataCount := nextCnt

        when(io.cmdRx.bits.last || (nextCnt + 2.U >= rxLen)) {
          // Default for unknown opcodes: reject and ACK
          ackOvf      := false.B
          ackRejected := true.B
          ackTstPass  := false.B
          ackCycles   := cmdCycCnt
          opIdx       := 0.U
          txIdx       := 0.U
          state       := Mux(rxNoAck, sRxAddr, sTxAck)

          switch(opcode) {
            is(PktConst.OP_WWR.U) {
              // LEN = 2 + 4*r, r in 1..7, startRow + r <= bankRows
              val rows    = nextCnt >> 2
              val aligned = (nextCnt(1, 0) === 0.U) && (rows >= 1.U) && (rows <= 7.U)
              val inRange = (rxWord1(5, 0) +& rows) <= p.bankRows.U
              when(aligned && inRange) {
                ackRejected := false.B
                state       := sExecWwr
              }.otherwise {
                cmdCntReg   := cmdCntReg + 1.U
              }
            }

            is(PktConst.OP_GIN.U) {
              val byteOff  = rxWord1(8, 0)
              val numBytes = nextCnt << 1
              val inAct    = (byteOff >= PktConst.ACT_BASE_BYTE.U) && ((byteOff +& numBytes) <= PktConst.ACT_END_BYTE.U)
              when(inAct && nextCnt >= 1.U) {
                ackRejected := false.B
                state       := sExecGinRead
              }.otherwise {
                cmdCntReg   := cmdCntReg + 1.U
              }
            }

            is(PktConst.OP_GEM.U) {
              val w2   = Mux(flitCnt === 0.U, io.cmdRx.bits.data, rxWord2)
              val w3   = Mux(flitCnt === 1.U, io.cmdRx.bits.data, rxWord3)
              val desc = GemDesc.decode(rxWord1, w2, w3)
              when(nextCnt === 2.U && GemDesc.isValid(desc, p)) {
                ackRejected  := false.B
                ovfStickyR   := false.B
                fsm.io.start := true.B
                fsm.io.desc  := desc
                state        := sExecGem
              }.otherwise {
                cmdCntReg    := cmdCntReg + 1.U
              }
            }

            is(PktConst.OP_RD.U) {
              val cnt = Mux(flitCnt === 0.U, io.cmdRx.bits.data(7, 0), rxWord2(7, 0))
              val ok  = (cnt >= 1.U) && (cnt <= 62.U) && ((rxWord1(8, 0) +& cnt) <= p.bankSizeBytes.U)
              when(ok) {
                ackRejected := false.B
                rdByteCnt   := cnt
                rdCurAddr   := rxWord1(9, 0)
                opIdx       := 0.U
                state       := sExecRdRead
              }.otherwise {
                cmdCntReg   := cmdCntReg + 1.U
              }
            }

            is(PktConst.OP_TST.U) {
              ackRejected := false.B
              ackTstPass  := (rxWord1(7, 0) === 0.U)
              cmdCntReg   := cmdCntReg + 1.U
            }
          }
        }
      }
    }

    is(sExecWwr) {
      // Write 64-bit row `opIdx` from 4 consecutive 16-bit flits in dataBuf
      val fBase = (opIdx << 2)(4, 0)
      val rowData = Cat(
        dataBuf(fBase + 3.U),
        dataBuf(fBase + 2.U),
        dataBuf(fBase + 1.U),
        dataBuf(fBase),
      )
      memCtrl.io.hostBank   := rxWord1(6)
      memCtrl.io.host.req   := true.B
      memCtrl.io.host.we    := true.B
      memCtrl.io.host.addr  := rxWord1(5, 0) + opIdx(5, 0)
      memCtrl.io.host.wdata := rowData

      when(memCtrl.io.host.ready) {
        val totalRows = dataCount >> 2
        when(opIdx + 1.U >= totalRows) {
          ackCycles := cmdCycCnt
          cmdCntReg := cmdCntReg + 1.U
          txIdx     := 0.U
          state     := Mux(rxNoAck, sRxAddr, sTxAck)
        }.otherwise {
          opIdx := opIdx + 1.U
        }
      }
    }

    is(sExecGinRead) {
      // Read target row before splicing 2 bytes from dataBuf(opIdx)
      val curByteAddr = rxWord1(8, 0) + (opIdx << 1)
      memCtrl.io.hostBank  := rxWord1(9)
      memCtrl.io.host.req  := true.B
      memCtrl.io.host.we   := false.B
      memCtrl.io.host.addr := curByteAddr(8, 3)
      when(memCtrl.io.host.ready) {
        state := sExecGinWrite
      }
    }

    is(sExecGinWrite) {
      val curByteAddr = rxWord1(8, 0) + (opIdx << 1)
      val bOff        = curByteAddr(2, 0)
      val flitVal     = dataBuf(opIdx(4, 0))

      val newBytes = Wire(Vec(p.bankRowBytes, UInt(8.W)))
      for (b <- 0 until p.bankRowBytes) {
        newBytes(b) := memCtrl.io.host.rdata(b * 8 + 7, b * 8)
      }
      for (b <- 0 until p.bankRowBytes) {
        when(bOff === b.U) { newBytes(b) := flitVal(7, 0) }
        if (b > 0) {
          when((bOff + 1.U) === b.U) { newBytes(b) := flitVal(15, 8) }
        }
      }

      memCtrl.io.hostBank   := rxWord1(9)
      memCtrl.io.host.req   := true.B
      memCtrl.io.host.we    := true.B
      memCtrl.io.host.addr  := curByteAddr(8, 3)
      memCtrl.io.host.wdata := newBytes.asUInt

      when(memCtrl.io.host.ready) {
        when(opIdx + 1.U >= dataCount) {
          ackCycles := cmdCycCnt
          cmdCntReg := cmdCntReg + 1.U
          txIdx     := 0.U
          state     := Mux(rxNoAck, sRxAddr, sTxAck)
        }.otherwise {
          opIdx := opIdx + 1.U
          state := sExecGinRead
        }
      }
    }

    is(sExecGem) {
      when(fsm.io.done) {
        ackOvf     := fsm.io.ovfOut
        ovfStickyR := fsm.io.ovfOut
        when(fsm.io.ovfOut) { ovfCntReg := ovfCntReg + 1.U }
        lastCycReg := fsm.io.cycles
        ackCycles  := fsm.io.cycles
        cmdCntReg  := cmdCntReg + 1.U
        txIdx      := 0.U
        state      := Mux(rxNoAck, sRxAddr, sTxAck)
      }
    }

    is(sExecRdRead) {
      // Read 1 byte at a time (or 2 bytes when in same row) into dataBuf for DATA packet
      val curByte = rdCurAddr(8, 0) + opIdx
      memCtrl.io.hostBank  := rdCurAddr(9)
      memCtrl.io.host.req  := true.B
      memCtrl.io.host.we   := false.B
      memCtrl.io.host.addr := curByte(8, 3)
      when(memCtrl.io.host.ready) {
        state := sExecRdCap
      }
    }

    is(sExecRdCap) {
      val curByte = rdCurAddr(8, 0) + opIdx
      val bOff    = curByte(2, 0)
      val bVal    = (memCtrl.io.host.rdata >> (bOff << 3))(7, 0)
      val fIdx    = opIdx(5, 1)
      when(opIdx(0) === 0.U) {
        dataBuf(fIdx) := Cat(0.U(8.W), bVal)
      }.otherwise {
        dataBuf(fIdx) := Cat(bVal, dataBuf(fIdx)(7, 0))
      }

      when(opIdx + 1.U >= rdByteCnt) {
        cmdCntReg := cmdCntReg + 1.U
        txIdx     := 0.U
        state     := sTxData
      }.otherwise {
        opIdx := opIdx + 1.U
        state := sExecRdRead
      }
    }

    is(sTxAck) {
      // ACK packet: addrFlit (retAddr), ctrlFlit (TYPE=ACK, SEQ, LEN=3, FLG=0),
      // payload 0 = status, payload 1 = cycles[15:0], payload 2 = cycles[31:16] (Table 7.3)
      val ackStatus = Cat(
        0.U(4.W),
        fsm.io.fsmState,
        0.U(5.W),
        ackTstPass,
        ackRejected,
        ackOvf,
      )
      val ctrlFlit = Cat(PktConst.TYPE_ACK.U(4.W), rxSeq, 3.U(5.W), 0.U(3.W))

      io.pktTx.valid     := true.B
      io.pktTx.bits.last := (txIdx === 4.U)
      switch(txIdx) {
        is(0.U) { io.pktTx.bits.data := rxRetAddr }
        is(1.U) { io.pktTx.bits.data := ctrlFlit }
        is(2.U) { io.pktTx.bits.data := ackStatus }
        is(3.U) { io.pktTx.bits.data := ackCycles(15, 0) }
        is(4.U) { io.pktTx.bits.data := ackCycles(31, 16) }
      }
      when(io.pktTx.ready) {
        when(txIdx === 4.U) {
          state := sRxAddr
        }.otherwise {
          txIdx := txIdx + 1.U
        }
      }
    }

    is(sTxData) {
      // DATA packet: addrFlit (retAddr), ctrlFlit (TYPE=DATA, SEQ, LEN=ceil(rdByteCnt/2), FLG=0), payload flits
      val numFlits = ((rdByteCnt + 1.U) >> 1)(4, 0)
      val ctrlFlit = Cat(PktConst.TYPE_DATA.U(4.W), rxSeq, numFlits, 0.U(3.W))
      val lastIdx  = numFlits + 1.U

      io.pktTx.valid     := true.B
      io.pktTx.bits.last := (txIdx === lastIdx)
      when(txIdx === 0.U) {
        io.pktTx.bits.data := rxRetAddr
      }.elsewhen(txIdx === 1.U) {
        io.pktTx.bits.data := ctrlFlit
      }.otherwise {
        io.pktTx.bits.data := dataBuf((txIdx - 2.U)(4, 0))
      }
      when(io.pktTx.ready) {
        when(txIdx === lastIdx) {
          state := sRxAddr
        }.otherwise {
          txIdx := txIdx + 1.U
        }
      }
    }
  }
}
