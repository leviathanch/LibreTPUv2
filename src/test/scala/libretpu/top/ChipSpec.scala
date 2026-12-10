package libretpu.top

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import libretpu.common.{Params, RegMap}
import libretpu.link.LinkPort
import libretpu.mem.{MacroTiming, SimEdramMacro}
import libretpu.tile.{FlitBeat, PktConst}
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers

import scala.collection.mutable.ArrayBuffer

/** Two-node LibreTPU chain harness:
  *   Host LinkPort <-> Node 0 (dist 0) <-> Node 1 (dist 1)
  * Each node has its own dual-bank decaying eDRAM macros.
  */
class TwoNodeChainHarness(val p: Params = Params.R1) extends Module {
  val hostPort = Module(new LinkPort(p))
  val node0    = Module(new Chip(p, MacroTiming.LibrePdkEdram25C))
  val node1    = Module(new Chip(p, MacroTiming.LibrePdkEdram25C))

  val n0b0 = Module(new SimEdramMacro(p, retentionCycles = 20000))
  val n0b1 = Module(new SimEdramMacro(p, retentionCycles = 20000))
  val n1b0 = Module(new SimEdramMacro(p, retentionCycles = 20000))
  val n1b1 = Module(new SimEdramMacro(p, retentionCycles = 20000))

  val io = IO(new Bundle {
    val hostTxIn  = Flipped(chisel3.util.Decoupled(new FlitBeat))
    val hostRxOut = chisel3.util.Decoupled(new FlitBeat)
  })

  hostPort.io.txIn     <> io.hostTxIn
  hostPort.io.rxOut    <> io.hostRxOut
  hostPort.io.loopback := false.B

  // Host <-> Node 0 HOST port
  node0.io.hostRx <> hostPort.io.txLink
  hostPort.io.rxLink <> node0.io.hostTx

  // Node 0 WEST (unused -> idle)
  node0.io.westRx.d  := 0.U
  node0.io.westRx.en := false.B
  node0.io.westTx.stop := false.B

  // Node 0 EAST <-> Node 1 WEST (bidirectional chain link!)
  node1.io.westRx <> node0.io.eastTx
  node0.io.eastRx <> node1.io.westTx

  // Node 1 HOST and EAST (unused -> idle)
  node1.io.hostRx.d    := 0.U
  node1.io.hostRx.en   := false.B
  node1.io.hostTx.stop := false.B
  node1.io.eastRx.d    := 0.U
  node1.io.eastRx.en   := false.B
  node1.io.eastTx.stop := false.B

  // Attach memory macros
  node0.io.banks(0) <> n0b0.io
  node0.io.banks(1) <> n0b1.io
  node1.io.banks(0) <> n1b0.io
  node1.io.banks(1) <> n1b1.io
}

/** Checks M6 & §9.4 bring-up tests: register access over host port, loopback,
  * self-test (TST), and a live two-node chain executing commands on Node 1 through Node 0.
  */
class ChipSpec extends AnyFreeSpec with Matchers with ChiselSim {

  private def initChain(dut: TwoNodeChainHarness): Unit = {
    dut.reset.poke(true.B)
    dut.io.hostTxIn.valid.poke(false.B)
    dut.io.hostTxIn.bits.data.poke(0.U)
    dut.io.hostTxIn.bits.last.poke(false.B)
    dut.io.hostRxOut.ready.poke(false.B)
    dut.clock.step()
    dut.reset.poke(false.B)
  }

  private def sendPkt(dut: TwoNodeChainHarness, flits: Seq[Int]): Unit = {
    for ((f, idx) <- flits.zipWithIndex) {
      dut.io.hostTxIn.valid.poke(true.B)
      dut.io.hostTxIn.bits.data.poke((f & 0xffff).U)
      dut.io.hostTxIn.bits.last.poke((idx == flits.length - 1).B)
      var guard = 0
      while (!dut.io.hostTxIn.ready.peek().litToBoolean && guard < 1000) {
        dut.clock.step()
        guard += 1
      }
      dut.io.hostTxIn.ready.expect(true.B)
      dut.clock.step()
    }
    dut.io.hostTxIn.valid.poke(false.B)
    dut.io.hostTxIn.bits.last.poke(false.B)
  }

  private def recvPkt(dut: TwoNodeChainHarness, maxCycles: Int = 2000): Seq[Int] = {
    val out = ArrayBuffer.empty[Int]
    dut.io.hostRxOut.ready.poke(true.B)
    var done = false
    var cyc  = 0
    while (!done && cyc < maxCycles) {
      if (dut.io.hostRxOut.valid.peek().litToBoolean) {
        out += dut.io.hostRxOut.bits.data.peek().litValue.toInt
        if (dut.io.hostRxOut.bits.last.peek().litToBoolean) done = true
      }
      dut.clock.step()
      cyc += 1
    }
    dut.io.hostRxOut.ready.poke(false.B)
    done mustBe true
    out.toSeq
  }

  private def mkRegr(distX: Int, ep: Int, seq: Int, regAddr: Int): Seq[Int] = {
    val addr = ((distX & 0xf) << 12) | (ep & 0xf)
    val ctrl = (PktConst.TYPE_REGR << 12) | ((seq & 0xf) << 8) | (2 << 3)
    Seq(addr, ctrl, addr, regAddr & 0xffff)
  }

  private def mkRegw(distX: Int, ep: Int, seq: Int, regAddr: Int, value: Long): Seq[Int] = {
    val addr = ((distX & 0xf) << 12) | (ep & 0xf)
    val ctrl = (PktConst.TYPE_REGW << 12) | ((seq & 0xf) << 8) | (4 << 3)
    Seq(addr, ctrl, addr, regAddr & 0xffff, (value & 0xffff).toInt, ((value >> 16) & 0xffff).toInt)
  }

  private def runTwoNodeBringup(p: Params): Unit = {
    simulate(new TwoNodeChainHarness(p)) { dut =>
      initChain(dut)

      // 1. Read CHIP_ID from Node 0 (distX = 0)
      sendPkt(dut, mkRegr(distX = 0, ep = PktConst.EP_NODE_REG, seq = 1, RegMap.NODE_CHIP_ID))
      val id0Pkt = recvPkt(dut)
      ((id0Pkt(1) >> 12) & 0xf) mustBe PktConst.TYPE_DATA
      val id0 = (BigInt(id0Pkt(3)) << 16) | BigInt(id0Pkt(2))
      id0 mustBe p.chipIdValue

      // 2. Enumeration: Read CHIP_ID from Node 1 (distX = 1) through Node 0!
      sendPkt(dut, mkRegr(distX = 1, ep = PktConst.EP_NODE_REG, seq = 2, RegMap.NODE_CHIP_ID))
      val id1Pkt = recvPkt(dut)
      id1Pkt(0) mustBe 0x0002 // DIST_X decremented from 1 to 0 on return west!
      ((id1Pkt(1) >> 12) & 0xf) mustBe PktConst.TYPE_DATA
      ((id1Pkt(1) >> 8) & 0xf) mustBe 2
      val id1 = (BigInt(id1Pkt(3)) << 16) | BigInt(id1Pkt(2))
      id1 mustBe p.chipIdValue

      // 3. Write & read SCRATCH on Node 1 (distX = 1) through Node 0
      sendPkt(dut, mkRegw(distX = 1, ep = PktConst.EP_NODE_REG, seq = 3, RegMap.NODE_SCRATCH, 0x1234abcdL))
      val wAck = recvPkt(dut)
      ((wAck(1) >> 12) & 0xf) mustBe PktConst.TYPE_ACK
      ((wAck(1) >> 8) & 0xf) mustBe 3

      sendPkt(dut, mkRegr(distX = 1, ep = PktConst.EP_NODE_REG, seq = 4, RegMap.NODE_SCRATCH))
      val rScr = recvPkt(dut)
      ((BigInt(rScr(3)) << 16) | BigInt(rScr(2))) mustBe BigInt(0x1234abcdL)

      // 4. Send TST (self-test 0) to Node 1 (distX = 1) through Node 0 and verify pass bit
      val tstAddr = (1 << 12) | PktConst.EP_TILE_CMD
      val tstCtrl = (PktConst.TYPE_CMD << 12) | (5 << 8) | (2 << 3)
      val tstW1   = (PktConst.OP_TST << 12) | 0
      sendPkt(dut, Seq(tstAddr, tstCtrl, tstAddr, tstW1))
      val tstAck = recvPkt(dut)
      ((tstAck(1) >> 12) & 0xf) mustBe PktConst.TYPE_ACK
      ((tstAck(1) >> 8) & 0xf) mustBe 5
      ((tstAck(2) >> 2) & 1) mustBe 1 // self-test passed bit

      // 5. Write memory row on Node 1 (WWR) and read back (RD) through Node 0
      val wwrAddr = (1 << 12) | PktConst.EP_TILE_CMD
      val wwrCtrl = (PktConst.TYPE_CMD << 12) | (6 << 8) | (6 << 3) // LEN = 2 + 4*1 = 6
      val wwrW1   = (PktConst.OP_WWR << 12) | 0 // bank 0, row 0
      sendPkt(dut, Seq(wwrAddr, wwrCtrl, wwrAddr, wwrW1, 0x2211, 0x4433, 0x6655, 0x8877))
      val wwrAck = recvPkt(dut)
      ((wwrAck(1) >> 12) & 0xf) mustBe PktConst.TYPE_ACK
      (wwrAck(2) & 0x3) mustBe 0

      val rdCtrl = (PktConst.TYPE_CMD << 12) | (7 << 8) | (3 << 3)
      val rdW1   = (PktConst.OP_RD << 12) | 0 // bank 0, byte 0
      sendPkt(dut, Seq(wwrAddr, rdCtrl, wwrAddr, rdW1, 8))
      val rdData = recvPkt(dut)
      ((rdData(1) >> 12) & 0xf) mustBe PktConst.TYPE_DATA
      rdData.drop(2) mustBe Seq(0x2211, 0x4433, 0x6655, 0x8877)

      // 6. Enable LOOPBACK on Node 0 (with NOACK=1 since enabling loopback takes over hostTx)
      val lbAddr = PktConst.EP_NODE_REG
      val lbCtrl = (PktConst.TYPE_REGW << 12) | (8 << 8) | (4 << 3) | 1 // NOACK = 1
      sendPkt(dut, Seq(lbAddr, lbCtrl, lbAddr, RegMap.NODE_LOOPBACK, 1, 0))
      dut.clock.step(30)

      val echoPkt = Seq(0x0000, (PktConst.TYPE_ACK << 12) | (0xa << 8) | (2 << 3), 0xbeef, 0xcafe)
      // Send and receive concurrently since loopback echoes flits immediately
      val echoed = ArrayBuffer.empty[Int]
      var txI    = 0
      var lbDone = false
      var lbCyc  = 0
      dut.io.hostRxOut.ready.poke(true.B)
      while (!lbDone && lbCyc < 200) {
        if (txI < echoPkt.length) {
          dut.io.hostTxIn.valid.poke(true.B)
          dut.io.hostTxIn.bits.data.poke(echoPkt(txI).U)
          dut.io.hostTxIn.bits.last.poke((txI == echoPkt.length - 1).B)
        } else {
          dut.io.hostTxIn.valid.poke(false.B)
        }
        val txFire = (txI < echoPkt.length) && dut.io.hostTxIn.ready.peek().litToBoolean
        if (dut.io.hostRxOut.valid.peek().litToBoolean) {
          echoed += dut.io.hostRxOut.bits.data.peek().litValue.toInt
          if (dut.io.hostRxOut.bits.last.peek().litToBoolean) lbDone = true
        }
        dut.clock.step()
        if (txFire) txI += 1
        lbCyc += 1
      }
      dut.io.hostTxIn.valid.poke(false.B)
      dut.io.hostRxOut.ready.poke(false.B)
      lbDone mustBe true
      echoed.toSeq mustBe echoPkt
    }
  }

  "Two-node chain bring-up (REGR/REGW, TST, WWR/RD, LOOPBACK) passes on Profile R1 (8-bit links)" in {
    runTwoNodeBringup(Params.R1)
  }

  "Two-node chain bring-up (REGR/REGW, TST, WWR/RD, LOOPBACK) passes on Profile F1 (4-bit Tang Nano 20K links)" in {
    runTwoNodeBringup(Params.F1)
  }
}
