package libretpu.link

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import libretpu.common.Params
import libretpu.tile.{FlitBeat, PktConst}
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers

import scala.collection.mutable.ArrayBuffer

/** Back-to-back LinkPort pair simulating two connected nodes. */
class LinkPairHarness(val p: Params) extends Module {
  val a = Module(new LinkPort(p))
  val b = Module(new LinkPort(p))

  val io = IO(new Bundle {
    val aTxIn     = Flipped(chisel3.util.Decoupled(new FlitBeat))
    val aRxOut    = chisel3.util.Decoupled(new FlitBeat)
    val bTxIn     = Flipped(chisel3.util.Decoupled(new FlitBeat))
    val bRxOut    = chisel3.util.Decoupled(new FlitBeat)
    val bLoopback = Input(Bool())
    val abEn      = Output(Bool())
    val abStop    = Output(Bool())
  })

  a.io.txIn     <> io.aTxIn
  a.io.rxOut    <> io.aRxOut
  a.io.loopback := false.B

  b.io.txIn     <> io.bTxIn
  b.io.rxOut    <> io.bRxOut
  b.io.loopback := io.bLoopback

  // Wire A <-> B physical links
  b.io.rxLink <> a.io.txLink
  a.io.rxLink <> b.io.txLink

  io.abEn   := a.io.txLink.en
  io.abStop := b.io.rxLink.stop
}

/** Checks R-6.5 for LinkPort at both 8-bit R1 links and 4-bit F1 (Tang Nano 20K) nibble links. */
class LinkPortSpec extends AnyFreeSpec with Matchers with ChiselSim {

  private def runLinkTransferTest(p: Params): Unit = {
    val pkt1 = Seq(0x1000, (PktConst.TYPE_CMD << 12) | (1 << 8) | (3 << 3), 0x1000, 0x2345, 0x6789)
    val pkt2 = Seq(0x0002, (PktConst.TYPE_REGR << 12) | (2 << 8) | (2 << 3), 0x0000, 0x0014)

    simulate(new LinkPairHarness(p)) { dut =>
      dut.reset.poke(true.B)
      dut.io.aTxIn.valid.poke(false.B)
      dut.io.aTxIn.bits.data.poke(0.U)
      dut.io.aTxIn.bits.last.poke(false.B)
      dut.io.aRxOut.ready.poke(true.B)
      dut.io.bTxIn.valid.poke(false.B)
      dut.io.bTxIn.bits.data.poke(0.U)
      dut.io.bTxIn.bits.last.poke(false.B)
      dut.io.bRxOut.ready.poke(false.B)
      dut.io.bLoopback.poke(false.B)
      dut.clock.step()
      dut.reset.poke(false.B)

      val allPkts = Seq(pkt1, pkt2)
      val flatTx  = allPkts.flatMap(pkt => pkt.zipWithIndex.map { case (f, i) => (f, i == pkt.length - 1) })
      val rxPkts  = ArrayBuffer.empty[Seq[Int]]
      val curRx   = ArrayBuffer.empty[Int]

      var txIdx      = 0
      var sawStop    = false
      var sawIdleGap = false
      var prevEn     = false
      var cyc        = 0

      while (rxPkts.length < 2 && cyc < 200) {
        // Stall receiver periodically to force flit-level `stop` backpressure
        val rxReady = (cyc % 5) == 0
        dut.io.bRxOut.ready.poke(rxReady.B)

        if (txIdx < flatTx.length) {
          dut.io.aTxIn.valid.poke(true.B)
          dut.io.aTxIn.bits.data.poke(flatTx(txIdx)._1.U)
          dut.io.aTxIn.bits.last.poke(flatTx(txIdx)._2.B)
        } else {
          dut.io.aTxIn.valid.poke(false.B)
        }

        val txFire = (txIdx < flatTx.length) && dut.io.aTxIn.ready.peek().litToBoolean
        val rxFire = rxReady && dut.io.bRxOut.valid.peek().litToBoolean
        val enNow  = dut.io.abEn.peek().litToBoolean
        if (dut.io.abStop.peek().litToBoolean) sawStop = true
        if (prevEn && !enNow) sawIdleGap = true
        prevEn = enNow

        if (rxFire) {
          curRx += dut.io.bRxOut.bits.data.peek().litValue.toInt
          if (dut.io.bRxOut.bits.last.peek().litToBoolean) {
            rxPkts += curRx.toSeq
            curRx.clear()
          }
        }

        dut.clock.step()
        if (txFire) txIdx += 1
        cyc += 1
      }

      rxPkts.toSeq mustBe allPkts
      sawStop mustBe true
      sawIdleGap mustBe true
    }
  }

  private def runLoopbackTest(p: Params): Unit = {
    val pkt = Seq(0x0000, (PktConst.TYPE_ACK << 12) | (9 << 8) | (3 << 3), 0x0004, 0x00d0, 0x0000)

    simulate(new LinkPairHarness(p)) { dut =>
      dut.reset.poke(true.B)
      dut.io.aTxIn.valid.poke(false.B)
      dut.io.aRxOut.ready.poke(true.B)
      dut.io.bTxIn.valid.poke(false.B)
      dut.io.bRxOut.ready.poke(false.B)
      dut.io.bLoopback.poke(true.B)
      dut.clock.step()
      dut.reset.poke(false.B)

      val rx   = ArrayBuffer.empty[Int]
      var txI  = 0
      var done = false
      var cyc  = 0

      while (!done && cyc < 100) {
        if (txI < pkt.length) {
          dut.io.aTxIn.valid.poke(true.B)
          dut.io.aTxIn.bits.data.poke(pkt(txI).U)
          dut.io.aTxIn.bits.last.poke((txI == pkt.length - 1).B)
        } else {
          dut.io.aTxIn.valid.poke(false.B)
        }

        val txFire = (txI < pkt.length) && dut.io.aTxIn.ready.peek().litToBoolean
        val rxFire = dut.io.aRxOut.valid.peek().litToBoolean
        if (rxFire) {
          rx += dut.io.aRxOut.bits.data.peek().litValue.toInt
          if (dut.io.aRxOut.bits.last.peek().litToBoolean) done = true
        }

        dut.clock.step()
        if (txFire) txI += 1
        cyc += 1
      }

      done mustBe true
      rx.toSeq mustBe pkt
    }
  }

  "LinkPort transfers packets with flit-level stop and idle gap on 8-bit R1 links (R-6.5)" in {
    runLinkTransferTest(Params.R1)
  }

  "LinkPort transfers packets with flit-level stop and idle gap on 4-bit F1 nibble links (Tang Nano 20K)" in {
    runLinkTransferTest(Params.F1)
  }

  "LinkPort loopback repeats packets cleanly on R1 and F1" in {
    runLoopbackTest(Params.R1)
    runLoopbackTest(Params.F1)
  }
}
