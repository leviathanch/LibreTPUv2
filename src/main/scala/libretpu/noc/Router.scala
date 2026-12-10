package libretpu.noc

import chisel3._
import chisel3.util.{Cat, Decoupled, Enum, is, log2Ceil, switch}
import libretpu.common.Params
import libretpu.tile.{FlitBeat, PktConst}

/** Port indices for the LibreTPU router (lowest port number wins arbitration, R-6.4). */
object RouterPort {
  val HOST  = 0
  val WEST  = 1
  val EAST  = 2
  val LOCAL = 3
  val NORTH = 4
  val SOUTH = 5
}

/** Deterministic dimension-order wormhole router with output reservation
  * (Specification §6.2–§6.3, R-6.3, R-6.4, R-6.6).
  *
  * Each input port buffers the two header flits (32 bits), decodes the target
  * output port, reserves it for the whole packet, and streams remaining payload
  * flits cut-through with flit-level backpressure.
  *
  * Default `hasNS = false` generates the 4-port chain router (HOST, WEST, EAST, LOCAL)
  * used by Profile R1 and Profile F1. Setting `hasNS = true` adds NORTH and SOUTH.
  */
class Router(val p: Params = Params.R1, val hasNS: Boolean = false) extends Module {
  val numPorts: Int    = if (hasNS) 6 else 4
  private val portBits = log2Ceil(numPorts)

  val io = IO(new Bundle {
    val in      = Vec(numPorts, Flipped(Decoupled(new FlitBeat)))
    val out     = Vec(numPorts, Decoupled(new FlitBeat))
    val pktDrop = Output(Bool())
  })

  // Per-input-port FSM states
  val sRxAddr :: sRxCtrl :: sWaitGrant :: sSendAddr :: sSendCtrl :: sStream :: sDrop :: Nil = Enum(7)

  val inState    = RegInit(VecInit(Seq.fill(numPorts)(sRxAddr)))
  val hdrAddr    = RegInit(VecInit(Seq.fill(numPorts)(0.U(16.W))))
  val hdrCtrl    = RegInit(VecInit(Seq.fill(numPorts)(0.U(16.W))))
  val hdrCtrlLst = RegInit(VecInit(Seq.fill(numPorts)(false.B)))
  val targetPort = RegInit(VecInit(Seq.fill(numPorts)(0.U(portBits.W))))
  val dropPulse  = WireInit(VecInit(Seq.fill(numPorts)(false.B)))

  // Per-output-port reservation state
  val outOwned = RegInit(VecInit(Seq.fill(numPorts)(false.B)))
  val outOwner = RegInit(VecInit(Seq.fill(numPorts)(0.U(portBits.W))))

  // Default outputs and input readies
  for (i <- 0 until numPorts) {
    io.in(i).ready     := false.B
    io.out(i).valid    := false.B
    io.out(i).bits.data := 0.U
    io.out(i).bits.last := false.B
  }

  // Decode routing decision from (addrFlit, ctrlFlit) per §6.2
  def decodeRoute(addrFlit: UInt, ctrlFlit: UInt): (Bool, UInt, UInt) = {
    val distX = addrFlit(15, 12)
    val distY = addrFlit(11, 8)
    val tile  = addrFlit(7, 4)
    val ep    = addrFlit(3, 0)
    val ptype = ctrlFlit(15, 12)

    val isReq = (ptype === PktConst.TYPE_CMD.U) || (ptype === PktConst.TYPE_REGW.U) || (ptype === PktConst.TYPE_REGR.U)
    val isAns = (ptype === PktConst.TYPE_ACK.U) || (ptype === PktConst.TYPE_DATA.U) || (ptype === PktConst.TYPE_STATUS.U)

    val valid   = WireInit(false.B)
    val dstPort = WireInit(0.U(portBits.W))
    val newAddr = WireInit(addrFlit)

    when(isReq) {
      when(distX =/= 0.U) {
        valid   := true.B
        dstPort := RouterPort.EAST.U
        newAddr := Cat(distX - 1.U, distY, tile, ep)
      }.elsewhen(distY =/= 0.U) {
        if (hasNS) {
          valid   := true.B
          dstPort := RouterPort.SOUTH.U
          newAddr := Cat(distX, distY - 1.U, tile, ep)
        }
      }.otherwise {
        // Local delivery: EP must be 0, 1, or 2
        when(ep <= PktConst.EP_NODE_REG.U) {
          valid   := true.B
          dstPort := RouterPort.LOCAL.U
          newAddr := addrFlit
        }
      }
    }.elsewhen(isAns) {
      when(distX =/= 0.U) {
        valid   := true.B
        dstPort := RouterPort.WEST.U
        newAddr := Cat(distX - 1.U, distY, tile, ep)
      }.elsewhen(distY =/= 0.U) {
        if (hasNS) {
          valid   := true.B
          dstPort := RouterPort.NORTH.U
          newAddr := Cat(distX, distY - 1.U, tile, ep)
        }
      }.otherwise {
        valid   := true.B
        dstPort := RouterPort.HOST.U
        newAddr := addrFlit
      }
    }

    (valid, dstPort, newAddr)
  }

  // Track which inputs are requesting which outputs in sWaitGrant
  val reqMat = Wire(Vec(numPorts, Vec(numPorts, Bool())))
  for (o <- 0 until numPorts; i <- 0 until numPorts) {
    reqMat(o)(i) := (inState(i) === sWaitGrant) && (targetPort(i) === o.U)
  }

  // Output arbitration: lowest input port number wins when output is free (R-6.4)
  val grantIn = WireInit(VecInit(Seq.fill(numPorts)(false.B)))
  for (o <- 0 until numPorts) {
    when(!outOwned(o)) {
      var found = false.B
      for (i <- 0 until numPorts) {
        when(!found && reqMat(o)(i)) {
          outOwned(o) := true.B
          outOwner(o) := i.U
          grantIn(i)  := true.B
        }
        found = found || reqMat(o)(i)
      }
    }
  }

  // Per-input-port FSM transitions
  for (i <- 0 until numPorts) {
    val dst = targetPort(i)

    switch(inState(i)) {
      is(sRxAddr) {
        io.in(i).ready := true.B
        when(io.in(i).valid) {
          hdrAddr(i) := io.in(i).bits.data
          when(io.in(i).bits.last) {
            // Truncated 1-flit packet -> drop
            dropPulse(i) := true.B
          }.otherwise {
            inState(i) := sRxCtrl
          }
        }
      }

      is(sRxCtrl) {
        io.in(i).ready := true.B
        when(io.in(i).valid) {
          val (ok, dstP, modAddr) = decodeRoute(hdrAddr(i), io.in(i).bits.data)
          hdrAddr(i)    := modAddr
          hdrCtrl(i)    := io.in(i).bits.data
          hdrCtrlLst(i) := io.in(i).bits.last
          targetPort(i) := dstP
          when(ok) {
            inState(i) := sWaitGrant
          }.otherwise {
            dropPulse(i) := true.B
            inState(i)   := Mux(io.in(i).bits.last, sRxAddr, sDrop)
          }
        }
      }

      is(sWaitGrant) {
        when(grantIn(i)) {
          inState(i) := sSendAddr
        }
      }

      is(sSendAddr) {
        // Drive reserved output port with modified address flit
        for (o <- 0 until numPorts) {
          when(dst === o.U) {
            io.out(o).valid     := true.B
            io.out(o).bits.data := hdrAddr(i)
            io.out(o).bits.last := false.B
            when(io.out(o).ready) {
              inState(i) := sSendCtrl
            }
          }
        }
      }

      is(sSendCtrl) {
        for (o <- 0 until numPorts) {
          when(dst === o.U) {
            io.out(o).valid     := true.B
            io.out(o).bits.data := hdrCtrl(i)
            io.out(o).bits.last := hdrCtrlLst(i)
            when(io.out(o).ready) {
              when(hdrCtrlLst(i)) {
                outOwned(o) := false.B
                inState(i)  := sRxAddr
              }.otherwise {
                inState(i) := sStream
              }
            }
          }
        }
      }

      is(sStream) {
        // Cut-through streaming of payload flits with flit-level backpressure
        for (o <- 0 until numPorts) {
          when(dst === o.U) {
            io.out(o).valid     := io.in(i).valid
            io.out(o).bits.data := io.in(i).bits.data
            io.out(o).bits.last := io.in(i).bits.last
            io.in(i).ready      := io.out(o).ready
            when(io.in(i).valid && io.out(o).ready && io.in(i).bits.last) {
              outOwned(o) := false.B
              inState(i)  := sRxAddr
            }
          }
        }
      }

      is(sDrop) {
        // Drain remaining flits of a dropped invalid packet
        io.in(i).ready := true.B
        when(io.in(i).valid && io.in(i).bits.last) {
          inState(i) := sRxAddr
        }
      }
    }
  }

  io.pktDrop := dropPulse.reduce(_ || _)
}
