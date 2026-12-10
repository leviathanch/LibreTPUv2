package libretpu.noc

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import libretpu.common.Params
import libretpu.tile.PktConst
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers

import scala.collection.mutable.ArrayBuffer

/** Checks R-6.1, R-6.3, R-6.4, and R-6.6 for the wormhole dimension-order Router. */
class RouterSpec extends AnyFreeSpec with Matchers with ChiselSim {

  private def initRouter(dut: Router): Unit = {
    dut.reset.poke(true.B)
    for (p <- 0 until dut.numPorts) {
      dut.io.in(p).valid.poke(false.B)
      dut.io.in(p).bits.data.poke(0.U)
      dut.io.in(p).bits.last.poke(false.B)
      dut.io.out(p).ready.poke(false.B)
    }
    dut.clock.step()
    dut.reset.poke(false.B)
  }

  private def sendAndRecv(dut: Router, inPort: Int, outPort: Int, flits: Seq[Int]): Seq[Int] = {
    val recv = ArrayBuffer.empty[Int]
    var txIdx = 0
    var done  = false
    var cyc   = 0
    dut.io.out(outPort).ready.poke(true.B)

    while (!done && cyc < 100) {
      if (txIdx < flits.length) {
        dut.io.in(inPort).valid.poke(true.B)
        dut.io.in(inPort).bits.data.poke((flits(txIdx) & 0xffff).U)
        dut.io.in(inPort).bits.last.poke((txIdx == flits.length - 1).B)
      } else {
        dut.io.in(inPort).valid.poke(false.B)
        dut.io.in(inPort).bits.last.poke(false.B)
      }

      val inFire  = (txIdx < flits.length) && dut.io.in(inPort).ready.peek().litToBoolean
      val outFire = dut.io.out(outPort).valid.peek().litToBoolean

      if (outFire) {
        recv += dut.io.out(outPort).bits.data.peek().litValue.toInt
        if (dut.io.out(outPort).bits.last.peek().litToBoolean) {
          done = true
        }
      }

      dut.clock.step()
      if (inFire) txIdx += 1
      cyc += 1
    }

    dut.io.in(inPort).valid.poke(false.B)
    dut.io.out(outPort).ready.poke(false.B)
    done mustBe true
    recv.toSeq
  }

  "Router forwards requests east decrementing DIST_X and delivers DIST_X=0 locally (R-6.3)" in {
    simulate(new Router(Params.R1, hasNS = false)) { dut =>
      initRouter(dut)

      // Request from HOST with DIST_X = 2 -> routed to EAST with DIST_X = 1
      val reqEast = Seq(
        (2 << 12) | 0x0000, // DIST_X=2, DIST_Y=0, TILE=0, EP=0
        (PktConst.TYPE_CMD << 12) | (5 << 8) | (2 << 3),
        0x2000,
        0x4000,
      )
      val outEast = sendAndRecv(dut, RouterPort.HOST, RouterPort.EAST, reqEast)
      outEast mustBe Seq((1 << 12) | 0x0000, reqEast(1), reqEast(2), reqEast(3))

      // Request from WEST with DIST_X = 0, EP = 1 -> routed to LOCAL unchanged
      val reqLocal = Seq(
        0x0001, // DIST_X=0, DIST_Y=0, TILE=0, EP=1
        (PktConst.TYPE_REGR << 12) | (3 << 8) | (2 << 3),
        0x1000,
        0x0000,
      )
      val outLocal = sendAndRecv(dut, RouterPort.WEST, RouterPort.LOCAL, reqLocal)
      outLocal mustBe reqLocal
    }
  }

  "Router forwards answers west decrementing DIST_X and delivers DIST_X=0 to HOST (R-6.3)" in {
    simulate(new Router(Params.R1, hasNS = false)) { dut =>
      initRouter(dut)

      // ACK from LOCAL with DIST_X = 3 -> routed to WEST with DIST_X = 2
      val ansWest = Seq(
        (3 << 12) | 0x0000,
        (PktConst.TYPE_ACK << 12) | (7 << 8) | (3 << 3),
        0x0000, 0x00d0, 0x0000,
      )
      val outWest = sendAndRecv(dut, RouterPort.LOCAL, RouterPort.WEST, ansWest)
      outWest mustBe Seq((2 << 12) | 0x0000, ansWest(1), ansWest(2), ansWest(3), ansWest(4))

      // DATA from EAST with DIST_X = 0 -> routed to HOST unchanged
      val ansHost = Seq(
        0x0000,
        (PktConst.TYPE_DATA << 12) | (2 << 8) | (2 << 3),
        0x1234, 0x5678,
      )
      val outHost = sendAndRecv(dut, RouterPort.EAST, RouterPort.HOST, ansHost)
      outHost mustBe ansHost
    }
  }

  "Router drops packets with invalid TYPE or reserved EP and pulses pktDrop (R-6.6)" in {
    simulate(new Router(Params.R1, hasNS = false)) { dut =>
      initRouter(dut)

      // Invalid EP = 7 for local delivery
      val badPkt = Seq(
        0x0007,
        (PktConst.TYPE_CMD << 12) | (1 << 8) | (1 << 3),
        0xaaaa,
      )
      var dropped = false
      for ((f, idx) <- badPkt.zipWithIndex) {
        dut.io.in(RouterPort.HOST).valid.poke(true.B)
        dut.io.in(RouterPort.HOST).bits.data.poke(f.U)
        dut.io.in(RouterPort.HOST).bits.last.poke((idx == badPkt.length - 1).B)
        if (dut.io.pktDrop.peek().litToBoolean) dropped = true
        dut.clock.step()
      }
      dut.io.in(RouterPort.HOST).valid.poke(false.B)
      if (dut.io.pktDrop.peek().litToBoolean) dropped = true
      dut.clock.step()
      dropped mustBe true
    }
  }

  "Router arbitrates contested outputs without loss or interleaving (R-6.4)" in {
    simulate(new Router(Params.R1, hasNS = false)) { dut =>
      initRouter(dut)

      // Both EAST (port 2) and LOCAL (port 3) send answers to HOST (port 0) simultaneously
      val pktA = Seq(0x0000, (PktConst.TYPE_DATA << 12) | (1 << 8) | (2 << 3), 0xaaaa, 0xbbbb)
      val pktB = Seq(0x0000, (PktConst.TYPE_DATA << 12) | (2 << 8) | (2 << 3), 0x1111, 0x2222)

      val received = ArrayBuffer.empty[Seq[Int]]
      val cur      = ArrayBuffer.empty[Int]
      var idxA     = 0
      var idxB     = 0
      var cyc      = 0

      // Apply backpressure every 3rd cycle on HOST output to stress flit-level stalls
      while (received.length < 2 && cyc < 100) {
        val outReady = (cyc % 3) != 0
        dut.io.out(RouterPort.HOST).ready.poke(outReady.B)

        if (idxA < pktA.length) {
          dut.io.in(RouterPort.EAST).valid.poke(true.B)
          dut.io.in(RouterPort.EAST).bits.data.poke(pktA(idxA).U)
          dut.io.in(RouterPort.EAST).bits.last.poke((idxA == pktA.length - 1).B)
        } else {
          dut.io.in(RouterPort.EAST).valid.poke(false.B)
        }

        if (idxB < pktB.length) {
          dut.io.in(RouterPort.LOCAL).valid.poke(true.B)
          dut.io.in(RouterPort.LOCAL).bits.data.poke(pktB(idxB).U)
          dut.io.in(RouterPort.LOCAL).bits.last.poke((idxB == pktB.length - 1).B)
        } else {
          dut.io.in(RouterPort.LOCAL).valid.poke(false.B)
        }

        val fireA   = (idxA < pktA.length) && dut.io.in(RouterPort.EAST).ready.peek().litToBoolean
        val fireB   = (idxB < pktB.length) && dut.io.in(RouterPort.LOCAL).ready.peek().litToBoolean
        val fireOut = outReady && dut.io.out(RouterPort.HOST).valid.peek().litToBoolean

        if (fireOut) {
          cur += dut.io.out(RouterPort.HOST).bits.data.peek().litValue.toInt
          if (dut.io.out(RouterPort.HOST).bits.last.peek().litToBoolean) {
            received += cur.toSeq
            cur.clear()
          }
        }

        dut.clock.step()
        if (fireA) idxA += 1
        if (fireB) idxB += 1
        cyc += 1
      }

      // Port 2 (EAST) < Port 3 (LOCAL), so pktA wins first, then pktB cleanly without interleaving
      received.toSeq mustBe Seq(pktA, pktB)
    }
  }
}
