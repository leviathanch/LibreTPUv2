package libretpu.top

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import libretpu.common.Params
import libretpu.tile.PktConst
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import scala.collection.mutable.ArrayBuffer

/** Executes an externally prepared INT8 shard job (from `scripts/run_verilator_prompt.py`)
  * through a live two-node LibreTPU chain (`Host <-> Node 0 <-> Node 1`) in Verilator.
  *
  * When `LIBRETPU_SHARD_JOB` is unset (normal `sbt test`), runs a small built-in sanity shard.
  */
class PromptRunnerSpec extends AnyFreeSpec with Matchers with ChiselSim {

  private def hexToBytes(hex: String): Array[Int] = {
    val clean = hex.trim
    Array.tabulate(clean.length / 2) { i =>
      Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16)
    }
  }

  private def parseIntField(json: String, key: String): Int = {
    val pat = ("\"" + key + "\"\\s*:\\s*(\\d+)").r
    pat.findFirstMatchIn(json).getOrElse(sys.error(s"Missing JSON int key: $key")).group(1).toInt
  }

  private def parseStrField(json: String, key: String): String = {
    val pat = ("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").r
    pat.findFirstMatchIn(json).getOrElse(sys.error(s"Missing JSON string key: $key")).group(1)
  }

  private def sendPkt(dut: TwoNodeChainHarness, flits: Seq[Int]): Unit = {
    for ((f, idx) <- flits.zipWithIndex) {
      dut.io.hostTxIn.valid.poke(true.B)
      dut.io.hostTxIn.bits.data.poke((f & 0xffff).U)
      dut.io.hostTxIn.bits.last.poke((idx == flits.length - 1).B)
      var guard = 0
      while (!dut.io.hostTxIn.ready.peek().litToBoolean && guard < 2000) {
        dut.clock.step()
        guard += 1
      }
      dut.io.hostTxIn.ready.expect(true.B)
      dut.clock.step()
    }
    dut.io.hostTxIn.valid.poke(false.B)
    dut.io.hostTxIn.bits.last.poke(false.B)
  }

  private def recvPkt(dut: TwoNodeChainHarness, maxCycles: Int = 5000): Seq[Int] = {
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

  private def mkCmd(distX: Int, seq: Int, w1: Int, extra: Seq[Int]): Seq[Int] = {
    val addr = ((distX & 0xf) << 12) | PktConst.EP_TILE_CMD
    val ctrl = (PktConst.TYPE_CMD << 12) | ((seq & 0xf) << 8) | (((2 + extra.length) & 0x1f) << 3)
    Seq(addr, ctrl, addr, w1 & 0xffff) ++ extra.map(_ & 0xffff)
  }

  "PromptRunnerSpec executes an INT8 inference shard over the two-node Chip RTL chain" in {
    val jobPathOpt = sys.env.get("LIBRETPU_SHARD_JOB").filter(_.nonEmpty)
    val outPathOpt = sys.env.get("LIBRETPU_SHARD_OUT").filter(_.nonEmpty)

    val (k, j, b, shift, relu, sat, wBytes, xBytes) = jobPathOpt match {
      case Some(path) =>
        val raw = new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8)
        (
          parseIntField(raw, "K"),
          parseIntField(raw, "J"),
          parseIntField(raw, "B"),
          parseIntField(raw, "shift"),
          parseIntField(raw, "relu"),
          parseIntField(raw, "sat"),
          hexToBytes(parseStrField(raw, "weights_hex")),
          hexToBytes(parseStrField(raw, "acts_hex")),
        )
      case None =>
        // Default 8x4 sanity shard when run via plain `sbt test`
        (8, 4, 1, 0, 0, 1, Array.fill(32)(1), Array.fill(8)(2))
    }

    val p     = Params.R1
    val n     = p.arraySize
    val distX = 1 // Execute on Node 1 routed through Node 0!

    simulate(new TwoNodeChainHarness(p)) { dut =>
      dut.reset.poke(true.B)
      dut.io.hostTxIn.valid.poke(false.B)
      dut.io.hostTxIn.bits.data.poke(0.U)
      dut.io.hostTxIn.bits.last.poke(false.B)
      dut.io.hostRxOut.ready.poke(false.B)
      dut.clock.step()
      dut.reset.poke(false.B)

      var seq = 1

      // 1. Upload packed weights via WWR (4 rows = 32 bytes per packet)
      val totalRows = (wBytes.length + 7) / 8
      var row       = 0
      while (row < totalRows) {
        val chunkRows = math.min(4, totalRows - row)
        val words = (0 until chunkRows * 4).map { w =>
          val i0 = row * 8 + w * 2
          val b0 = if (i0 < wBytes.length) wBytes(i0) else 0
          val b1 = if (i0 + 1 < wBytes.length) wBytes(i0 + 1) else 0
          (b1 << 8) | b0
        }
        val w1 = (PktConst.OP_WWR << 12) | row
        sendPkt(dut, mkCmd(distX, seq, w1, words))
        val ack = recvPkt(dut)
        ((ack(1) >> 12) & 0xf) mustBe PktConst.TYPE_ACK
        (ack(2) & 0x3) mustBe 0
        seq = (seq + 1) & 0xf
        row += chunkRows
      }

      // 2. Upload activations via GIN (up to 32 bytes per packet)
      var aOff = 0
      while (aOff < xBytes.length) {
        val chunkBytes = math.min(32, xBytes.length - aOff)
        val numWords   = (chunkBytes + 1) / 2
        val words = (0 until numWords).map { w =>
          val i0 = aOff + w * 2
          val b0 = if (i0 < xBytes.length) xBytes(i0) else 0
          val b1 = if (i0 + 1 < xBytes.length) xBytes(i0 + 1) else 0
          (b1 << 8) | b0
        }
        val w1 = (PktConst.OP_GIN << 12) | (PktConst.ACT_BASE_BYTE + aOff)
        sendPkt(dut, mkCmd(distX, seq, w1, words))
        val ack = recvPkt(dut)
        ((ack(1) >> 12) & 0xf) mustBe PktConst.TYPE_ACK
        (ack(2) & 0x3) mustBe 0
        seq = (seq + 1) & 0xf
        aOff += chunkBytes
      }

      // 3. Execute GEM on Node 1
      val gemW1 = (PktConst.OP_GEM << 12) | ((k / n) << 6) | ((j / n) << 1) | 0
      val gemW2 = ((b - 1) << 12) | ((sat & 1) << 5) | ((relu & 1) << 4) | (shift & 0xf)
      sendPkt(dut, mkCmd(distX, seq, gemW1, Seq(gemW2, 0)))
      val gemAck = recvPkt(dut)
      ((gemAck(1) >> 12) & 0xf) mustBe PktConst.TYPE_ACK
      (gemAck(2) & 0x3) mustBe 0
      val gemCycles = (gemAck(4) << 16) | gemAck(3)
      seq = (seq + 1) & 0xf

      // 4. Read back results via RD
      val elemBytes  = if (sat != 0) 1 else 4
      val totalBytes = b * j * elemBytes
      val outBytes   = ArrayBuffer.empty[Int]
      var rOff       = 0
      while (rOff < totalBytes) {
        val chunk = math.min(32, totalBytes - rOff)
        val rdW1  = (PktConst.OP_RD << 12) | (PktConst.RES_BASE_BYTE + rOff)
        sendPkt(dut, mkCmd(distX, seq, rdW1, Seq(chunk)))
        val dataPkt = recvPkt(dut)
        ((dataPkt(1) >> 12) & 0xf) mustBe PktConst.TYPE_DATA
        for (f <- dataPkt.drop(2)) {
          if (outBytes.length < rOff + chunk) outBytes += (f & 0xff)
          if (outBytes.length < rOff + chunk) outBytes += ((f >> 8) & 0xff)
        }
        seq = (seq + 1) & 0xf
        rOff += chunk
      }

      val hexOut = outBytes.map(v => f"${v & 0xff}%02x").mkString
      outPathOpt.foreach { outPath =>
        val json = s"""{"cycles": $gemCycles, "hops": $distX, "result_hex": "$hexOut"}\n"""
        Files.write(Paths.get(outPath), json.getBytes(StandardCharsets.UTF_8))
      }

      if (jobPathOpt.isEmpty) {
        // Default 8x4 sanity shard: 8 * (2 * 1) = 16 for each of the 4 outputs
        outBytes.toSeq mustBe Seq(16, 16, 16, 16)
      }
    }
  }
}
