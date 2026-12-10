package libretpu.link

import chisel3._
import chisel3.util.{Cat, Decoupled, Enum, Queue, is, log2Ceil, switch}
import libretpu.common.Params
import libretpu.tile.FlitBeat

/** Unidirectional link wire bundle (Specification Table 6.2, R-6.5).
  *
  * Parameterized by `p.linkBeatWidth`:
  *   - 8 bits (2 beats/flit) for Profile R1 ASIC
  *   - 4 bits (4 beats/flit) for Profile F1 Tang Nano 20K FPGA
  */
class LinkDirIO(val p: Params) extends Bundle {
  val d    = Output(UInt(p.linkBeatWidth.W))
  val en   = Output(Bool())
  val stop = Input(Bool())
}

/** Link transmitter: serializes 16-bit flits LSB-first, honours flit-level `stop`,
  * and inserts at least one idle beat (`en = 0`) after every packet (R-6.5).
  */
class LinkTx(val p: Params = Params.R1) extends Module {
  private val beatW   = p.linkBeatWidth
  private val nBeats  = p.beatsPerFlit
  private val beatBit = log2Ceil(nBeats)

  val io = IO(new Bundle {
    val in   = Flipped(Decoupled(new FlitBeat))
    val link = new LinkDirIO(p)
  })

  val sIdle :: sSend :: sGap :: Nil = Enum(3)
  val state    = RegInit(sIdle)
  val flitReg  = RegInit(0.U(16.W))
  val lastReg  = RegInit(false.B)
  val beatIdx  = RegInit(0.U(beatBit.W))

  io.in.ready := false.B
  io.link.d   := 0.U
  io.link.en  := false.B

  switch(state) {
    is(sIdle) {
      // Only start a new flit when downstream receiver is not asserting `stop`
      io.in.ready := !io.link.stop
      when(io.in.valid && !io.link.stop) {
        // Send beat 0 immediately on this cycle
        io.link.d  := io.in.bits.data(beatW - 1, 0)
        io.link.en := true.B
        flitReg    := io.in.bits.data
        lastReg    := io.in.bits.last
        beatIdx    := 1.U
        state      := sSend
      }
    }

    is(sSend) {
      // Finish remaining beats of the flit already in flight
      val shiftAmt = beatIdx * beatW.U
      io.link.d  := (flitReg >> shiftAmt)(beatW - 1, 0)
      io.link.en := true.B

      when(beatIdx === (nBeats - 1).U) {
        when(lastReg) {
          // Mandatory idle beat after the last flit of a packet (R-6.5)
          state := sGap
        }.otherwise {
          state := sIdle
        }
      }.otherwise {
        beatIdx := beatIdx + 1.U
      }
    }

    is(sGap) {
      // Drive en = 0 for one idle beat between packets
      io.link.en := false.B
      state      := sIdle
    }
  }
}

/** Link receiver: reassembles 16-bit flits LSB-first, reconstructs packet `last`
  * from the control flit's `LEN` field, and asserts flit-level `stop` whenever
  * its 2-flit skid buffer has fewer than 2 free slots (R-6.5).
  */
class LinkRx(val p: Params = Params.R1) extends Module {
  private val beatW   = p.linkBeatWidth
  private val nBeats  = p.beatsPerFlit
  private val beatBit = log2Ceil(nBeats)

  val io = IO(new Bundle {
    val link = Flipped(new LinkDirIO(p))
    val out  = Decoupled(new FlitBeat)
  })

  // 2-flit skid buffer absorbs 1 flit in flight when `stop` is asserted
  val skidQ = Module(new Queue(new FlitBeat, entries = 2))
  io.out <> skidQ.io.deq
  // Assert stop whenever 1 or more entries are occupied (leaving 1 slot for in-flight flit)
  io.link.stop := (skidQ.io.count >= 1.U)

  // Beat assembler
  val beatIdx = RegInit(0.U(beatBit.W))
  val accBits = RegInit(VecInit(Seq.fill(nBeats)(0.U(beatW.W))))

  // Packet framing tracker: 0 = addr flit, 1 = ctrl flit, 2.. = payload flits
  val fAddr :: fCtrl :: fPayload :: Nil = Enum(3)
  val frameState = RegInit(fAddr)
  val remPayload = RegInit(0.U(5.W))

  skidQ.io.enq.valid     := false.B
  skidQ.io.enq.bits.data := 0.U
  skidQ.io.enq.bits.last := false.B

  when(io.link.en) {
    accBits(beatIdx) := io.link.d
    when(beatIdx === (nBeats - 1).U) {
      beatIdx := 0.U
      // Assemble full 16-bit flit LSB-first (current beat is MSB slice)
      val prevSlices = (0 until (nBeats - 1)).map(accBits(_))
      val fullFlit   = Cat((prevSlices :+ io.link.d).reverse)

      val isLast = WireInit(false.B)
      switch(frameState) {
        is(fAddr) {
          isLast     := false.B
          frameState := fCtrl
        }
        is(fCtrl) {
          val len = fullFlit(7, 3)
          when(len === 0.U) {
            isLast     := true.B
            frameState := fAddr
          }.otherwise {
            isLast     := false.B
            remPayload := len - 1.U
            frameState := fPayload
          }
        }
        is(fPayload) {
          when(remPayload === 0.U) {
            isLast     := true.B
            frameState := fAddr
          }.otherwise {
            isLast     := false.B
            remPayload := remPayload - 1.U
          }
        }
      }

      skidQ.io.enq.valid     := true.B
      skidQ.io.enq.bits.data := fullFlit
      skidQ.io.enq.bits.last := isLast
    }.otherwise {
      beatIdx := beatIdx + 1.U
    }
  }
}

/** Bidirectional link port combining `LinkTx` and `LinkRx` with optional loopback
  * (for the `LOOPBACK` bring-up test of Table 8.1 and §9.4).
  */
class LinkPort(val p: Params = Params.R1) extends Module {
  val io = IO(new Bundle {
    val txIn     = Flipped(Decoupled(new FlitBeat))
    val rxOut    = Decoupled(new FlitBeat)
    val txLink   = new LinkDirIO(p)
    val rxLink   = Flipped(new LinkDirIO(p))
    val loopback = Input(Bool())
  })

  val tx = Module(new LinkTx(p))
  val rx = Module(new LinkRx(p))

  tx.io.link <> io.txLink
  rx.io.link <> io.rxLink

  when(io.loopback) {
    // Loop received flits directly back to the transmitter
    tx.io.in    <> rx.io.out
    io.txIn.ready  := false.B
    io.rxOut.valid := false.B
    io.rxOut.bits  := 0.U.asTypeOf(new FlitBeat)
  }.otherwise {
    tx.io.in <> io.txIn
    io.rxOut <> rx.io.out
  }
}
