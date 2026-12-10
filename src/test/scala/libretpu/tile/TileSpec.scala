package libretpu.tile

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import libretpu.common.{Params, RegMap}
import libretpu.compute.FormatsRef
import libretpu.mem.{MacroTiming, SimEdramMacro}
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers

import scala.collection.mutable.ArrayBuffer
import scala.util.Random

/** Harness pairing `Tile` with two `SimEdramMacro` banks for end-to-end command tests. */
class TileSystemHarness(val p: Params = Params.R1, val retentionCycles: Int = 20000) extends Module {
  val tile  = Module(new Tile(p, MacroTiming.LibrePdkEdram25C, tileIndex = 0))
  val bank0 = Module(new SimEdramMacro(p, retentionCycles))
  val bank1 = Module(new SimEdramMacro(p, retentionCycles))

  val io = IO(new Bundle {
    val cmdRx       = Flipped(chisel3.util.Decoupled(new FlitBeat))
    val pktTx       = chisel3.util.Decoupled(new FlitBeat)
    val regBus      = new libretpu.common.RegBusIO
    val refEn       = Input(Bool())
    val refreshStat = Output(UInt(32.W))
  })

  tile.io.cmdRx       <> io.cmdRx
  tile.io.pktTx       <> io.pktTx
  tile.io.regBus      <> io.regBus
  tile.io.refEn       := io.refEn
  tile.io.refNow      := false.B
  tile.io.tRetNs      := p.tRetNsReset.U
  tile.io.clkPeriodNs := p.clkPeriodNsReset.U
  io.refreshStat      := tile.io.refreshStat

  tile.io.banks(0) <> bank0.io
  tile.io.banks(1) <> bank1.io
}

/** Checks M4 requirements: §7.5 worked example (K=J=16, B=4), command ordering,
  * acknowledgement format (R-7.1..R-7.4), and invalid shard rejection (R-4.4, R-7.3).
  */
class TileSpec extends AnyFreeSpec with Matchers with ChiselSim {

  private def sendPacket(dut: TileSystemHarness, flits: Seq[Int]): Unit = {
    for ((f, idx) <- flits.zipWithIndex) {
      dut.io.cmdRx.valid.poke(true.B)
      dut.io.cmdRx.bits.data.poke((f & 0xffff).U)
      dut.io.cmdRx.bits.last.poke((idx == flits.length - 1).B)
      var guard = 0
      while (!dut.io.cmdRx.ready.peek().litToBoolean && guard < 2000) {
        dut.clock.step()
        guard += 1
      }
      dut.io.cmdRx.ready.expect(true.B)
      dut.clock.step()
    }
    dut.io.cmdRx.valid.poke(false.B)
    dut.io.cmdRx.bits.last.poke(false.B)
  }

  private def recvPacket(dut: TileSystemHarness, maxCycles: Int = 5000): Seq[Int] = {
    val out = ArrayBuffer.empty[Int]
    dut.io.pktTx.ready.poke(true.B)
    var done   = false
    var cycles = 0
    while (!done && cycles < maxCycles) {
      if (dut.io.pktTx.valid.peek().litToBoolean) {
        out += dut.io.pktTx.bits.data.peek().litValue.toInt
        if (dut.io.pktTx.bits.last.peek().litToBoolean) {
          done = true
        }
      }
      dut.clock.step()
      cycles += 1
    }
    dut.io.pktTx.ready.poke(false.B)
    done mustBe true
    out.toSeq
  }

  private def mkCmdPkt(seq: Int, retAddr: Int, word1: Int, extraWords: Seq[Int]): Seq[Int] = {
    val len      = 2 + extraWords.length
    val addrFlit = 0x0000 // dist_x=0, dist_y=0, tile=0, ep=0
    val ctrlFlit = (PktConst.TYPE_CMD << 12) | ((seq & 0xf) << 8) | ((len & 0x1f) << 3)
    Seq(addrFlit, ctrlFlit, retAddr, word1) ++ extraWords
  }

  "Worked example §7.5 (K=16, J=16, B=4, shift=2, relu=1, sat=1) matches software model bit-for-bit" in {
    val p   = Params.R1
    val n   = p.arraySize // 4
    val k   = 16
    val j   = 16
    val b   = 4
    val rng = new Random(2026)

    // Generate K x J weights and B x K activations in INT8 (small range so shift=2 exercises both clamp & non-clamp)
    val W = Array.tabulate(k, j) { (_, _) => rng.nextInt(41) - 20 }
    val X = Array.tabulate(b, k) { (_, _) => rng.nextInt(41) - 20 }

    // Golden software model: Y(v)(col) = vpuApply(sum_r X(v)(r)*W(r)(col), shift=2, relu=true, sat=true)
    val expectedBytes = Array.tabulate(b * j) { idx =>
      val v   = idx / j
      val col = idx % j
      var acc = 0
      for (r <- 0 until k) {
        acc = FormatsRef.satAdd32(acc, X(v)(r) * W(r)(col))._1
      }
      FormatsRef.vpuApply(acc, shift = 2, relu = true, sat = true) & 0xff
    }

    // Pack weights in §5.2.1 order: output blocks jb=0..3, contraction blocks kb=0..3, row-major N x N
    val packedWeightBytes = ArrayBuffer.empty[Int]
    for (jb <- 0 until (j / n); kb <- 0 until (k / n)) {
      for (r <- 0 until n; c <- 0 until n) {
        packedWeightBytes += (W(kb * n + r)(jb * n + c) & 0xff)
      }
    }
    packedWeightBytes.length mustBe 256

    simulate(new TileSystemHarness(p)) { dut =>
      dut.reset.poke(true.B)
      dut.io.cmdRx.valid.poke(false.B)
      dut.io.cmdRx.bits.data.poke(0.U)
      dut.io.cmdRx.bits.last.poke(false.B)
      dut.io.pktTx.ready.poke(false.B)
      dut.io.regBus.addr.poke(0.U)
      dut.io.regBus.wdata.poke(0.U)
      dut.io.regBus.wen.poke(false.B)
      dut.io.refEn.poke(true.B)
      dut.clock.step()
      dut.reset.poke(false.B)

      var seq = 1
      val ret = 0x1000

      // 1. Write 32 weight rows using 8 WWR packets of 4 rows each (LEN = 2 + 16 = 18)
      for (pktIdx <- 0 until 8) {
        val startRow = pktIdx * 4
        val words = (0 until 16).map { w =>
          val b0 = packedWeightBytes(pktIdx * 32 + w * 2)
          val b1 = packedWeightBytes(pktIdx * 32 + w * 2 + 1)
          (b1 << 8) | b0
        }
        val w1 = (PktConst.OP_WWR << 12) | (0 << 6) | startRow
        sendPacket(dut, mkCmdPkt(seq, ret, w1, words))
        val ack = recvPacket(dut)
        ack(0) mustBe ret
        ((ack(1) >> 12) & 0xf) mustBe PktConst.TYPE_ACK
        ((ack(1) >> 8) & 0xf) mustBe (seq & 0xf)
        (ack(2) & 0x7) mustBe 0 // no ovf, not rejected
        seq = (seq + 1) & 0xf
      }

      // 2. Write 4 activation vectors (64 bytes) at 0x100 using two GIN packets of 32 bytes each
      val flatActs = (0 until b).flatMap(v => (0 until k).map(r => X(v)(r) & 0xff))
      for (pktIdx <- 0 until 2) {
        val byteAddr = PktConst.ACT_BASE_BYTE + pktIdx * 32
        val words = (0 until 16).map { w =>
          val b0 = flatActs(pktIdx * 32 + w * 2)
          val b1 = flatActs(pktIdx * 32 + w * 2 + 1)
          (b1 << 8) | b0
        }
        val w1 = (PktConst.OP_GIN << 12) | byteAddr
        sendPacket(dut, mkCmdPkt(seq, ret, w1, words))
        val ack = recvPacket(dut)
        ((ack(1) >> 12) & 0xf) mustBe PktConst.TYPE_ACK
        (ack(2) & 0x7) mustBe 0
        seq = (seq + 1) & 0xf
      }

      // 3. Send GEM: K/N=4, J/N=4, bank=0, B-1=3, sat=1, relu=1, shift=2, offset=0
      val gemW1 = (PktConst.OP_GEM << 12) | ((k / n) << 6) | ((j / n) << 1) | 0
      val gemW2 = ((b - 1) << 12) | (1 << 5) | (1 << 4) | 2
      val gemW3 = 0
      sendPacket(dut, mkCmdPkt(seq, ret, gemW1, Seq(gemW2, gemW3)))
      val gemAck = recvPacket(dut)
      ((gemAck(1) >> 12) & 0xf) mustBe PktConst.TYPE_ACK
      ((gemAck(1) >> 8) & 0xf) mustBe (seq & 0xf)
      (gemAck(2) & 0x3) mustBe 0 // no ovf, not rejected

      val ackCycles = (gemAck(4) << 16) | gemAck(3)
      // Verify TILE_CYCLES register equals ACK cycles
      dut.io.regBus.addr.poke(RegMap.TILE_CYCLES.U)
      dut.io.regBus.rdata.expect(ackCycles.U)
      ackCycles must be >= 208 // 208 block-pass cycles + C_drain
      seq = (seq + 1) & 0xf

      // 4. Read back all 64 result bytes with two RD packets of 32 bytes each
      val gotBytes = ArrayBuffer.empty[Int]
      for (pktIdx <- 0 until 2) {
        val byteAddr = PktConst.RES_BASE_BYTE + pktIdx * 32
        val rdW1     = (PktConst.OP_RD << 12) | byteAddr
        val rdW2     = 32
        sendPacket(dut, mkCmdPkt(seq, ret, rdW1, Seq(rdW2)))
        val dataPkt = recvPacket(dut)
        dataPkt(0) mustBe ret
        ((dataPkt(1) >> 12) & 0xf) mustBe PktConst.TYPE_DATA
        ((dataPkt(1) >> 3) & 0x1f) mustBe 16 // 16 flits = 32 bytes
        for (f <- dataPkt.drop(2)) {
          gotBytes += (f & 0xff)
          gotBytes += ((f >> 8) & 0xff)
        }
        seq = (seq + 1) & 0xf
      }

      gotBytes.toArray mustBe expectedBytes
    }
  }

  "Invalid GEM shard is rejected with ACK status bit 1 set and SEQ echoed (R-4.4, R-7.3)" in {
    simulate(new TileSystemHarness(Params.R1)) { dut =>
      dut.reset.poke(true.B)
      dut.io.cmdRx.valid.poke(false.B)
      dut.io.cmdRx.bits.data.poke(0.U)
      dut.io.cmdRx.bits.last.poke(false.B)
      dut.io.pktTx.ready.poke(false.B)
      dut.io.regBus.addr.poke(0.U)
      dut.io.regBus.wdata.poke(0.U)
      dut.io.regBus.wen.poke(false.B)
      dut.io.refEn.poke(false.B)
      dut.clock.step()
      dut.reset.poke(false.B)

      // Violate K*J <= 256: K/N=8 (K=32), J/N=4 (J=16) => K*J = 512 > 256
      val badW1 = (PktConst.OP_GEM << 12) | (8 << 6) | (4 << 1) | 0
      val badW2 = (0 << 12) | (1 << 5) | 0
      val badW3 = 0
      sendPacket(dut, mkCmdPkt(seq = 9, retAddr = 0x2000, badW1, Seq(badW2, badW3)))

      val ack = recvPacket(dut)
      ack(0) mustBe 0x2000
      ((ack(1) >> 12) & 0xf) mustBe PktConst.TYPE_ACK
      ((ack(1) >> 8) & 0xf) mustBe 9
      ((ack(2) >> 1) & 1) mustBe 1 // rejected bit set

      dut.io.regBus.addr.poke(RegMap.TILE_CMD_CNT.U)
      dut.io.regBus.rdata.expect(1.U)
    }
  }
}
