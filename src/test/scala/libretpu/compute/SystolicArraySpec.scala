package libretpu.compute

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import libretpu.common.Params
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers

import scala.util.Random

/** Checks R-4.1, R-4.2, and R-4.3 for SystolicArray and BlockLoader at N=4 (R1) and N=8 (F1). */
class SystolicArraySpec extends AnyFreeSpec with Matchers with ChiselSim {

  private def runMultiBlockMatmul(p: Params, seed: Int): Unit = {
    val n       = p.arraySize
    val bCount  = p.maxBatch
    val kBlocks = 2 // accumulate across 2 contraction blocks (K = 2*N)
    val rng     = new Random(seed)

    // Generate K x N weights and B x K activations in INT8
    val weights = Array.tabulate(kBlocks, n, n) { (_, _, _) => rng.nextInt(256) - 128 }
    val acts    = Array.tabulate(bCount, kBlocks, n) { (_, _, _) => rng.nextInt(256) - 128 }

    // Software golden reference: Y(v)(j) = sum_{kb, i} X(v)(kb)(i) * W(kb)(i)(j)
    val expected = Array.fill(bCount, n)(0)
    for (v <- 0 until bCount; kb <- 0 until kBlocks; i <- 0 until n; j <- 0 until n) {
      expected(v)(j) = FormatsRef.satAdd32(expected(v)(j), acts(v)(kb)(i) * weights(kb)(i)(j))._1
    }

    simulate(new SystolicArray(p)) { dut =>
      dut.reset.poke(true.B)
      dut.io.wLoad.poke(false.B)
      dut.io.aValid.poke(false.B)
      dut.io.aVecIdx.poke(0.U)
      dut.io.accClear.poke(false.B)
      for (i <- 0 until n) {
        dut.io.aIn(i).poke(0.S)
        for (j <- 0 until n) dut.io.wIn(i)(j).poke(0.S)
      }
      dut.clock.step()
      dut.reset.poke(false.B)

      // Clear accumulators before starting the output block
      dut.io.accClear.poke(true.B)
      dut.clock.step()
      dut.io.accClear.poke(false.B)

      for (kb <- 0 until kBlocks) {
        // Load N x N weight block in 1 cycle
        for (i <- 0 until n; j <- 0 until n) {
          dut.io.wIn(i)(j).poke(weights(kb)(i)(j).S)
        }
        dut.io.wLoad.poke(true.B)
        dut.clock.step()
        dut.io.wLoad.poke(false.B)

        // Stream B activation vectors back-to-back (1 per cycle)
        for (v <- 0 until bCount) {
          for (i <- 0 until n) dut.io.aIn(i).poke(acts(v)(kb)(i).S)
          dut.io.aValid.poke(true.B)
          dut.io.aVecIdx.poke(v.U)
          dut.clock.step()
        }
        dut.io.aValid.poke(false.B)
        for (i <- 0 until n) dut.io.aIn(i).poke(0.S)

        // Drain: 2*N - 1 cycles until last column updates its accumulator
        dut.clock.step(2 * n - 1)
        dut.io.busy.expect(false.B)
      }

      // Verify every (v, j) accumulator against the software matrix multiply
      for (v <- 0 until bCount; j <- 0 until n) {
        dut.io.accOut(v)(j).expect(expected(v)(j).S)
      }
      dut.io.ovfSticky.expect(false.B)
    }
  }

  private def runBlockLoaderTest(p: Params, seed: Int): Unit = {
    val n          = p.arraySize
    val rowBytes   = p.bankRowBytes
    val rowsPerBlk = (n * n) / rowBytes
    val rng        = new Random(seed)

    // Row-major N x N signed weights packed into 64-bit little-endian rows
    val weights = Array.tabulate(n, n) { (_, _) => rng.nextInt(256) - 128 }
    val memRows = Array.tabulate(rowsPerBlk) { r =>
      var word = BigInt(0)
      for (b <- 0 until rowBytes) {
        val idx  = r * rowBytes + b
        val wVal = weights(idx / n)(idx % n) & 0xff
        word = word | (BigInt(wVal) << (b * 8))
      }
      word
    }

    simulate(new BlockLoader(p)) { dut =>
      dut.reset.poke(true.B)
      dut.io.start.poke(false.B)
      dut.io.baseRow.poke(0.U)
      dut.io.memRdata.poke(0.U)
      dut.io.memReady.poke(true.B)
      dut.clock.step()
      dut.reset.poke(false.B)

      val baseRow = 4
      dut.io.baseRow.poke(baseRow.U)
      dut.io.start.poke(true.B)
      dut.clock.step()
      dut.io.start.poke(false.B)

      // Drive 1-cycle-latency memory with a 2-cycle refresh stall injected on row 1
      var cycles     = 0
      var stalled    = false
      var loadedDone = false
      var nextRdata  = BigInt(0)

      while (!loadedDone && cycles < rowsPerBlk + 10) {
        val stallNow = !stalled && (cycles == 1)
        if (stallNow) {
          dut.io.memReady.poke(false.B)
          stalled = true
        } else {
          dut.io.memReady.poke(true.B)
        }

        dut.io.memRdata.poke(nextRdata.U)

        if (dut.io.wLoad.peek().litToBoolean) {
          dut.io.done.expect(true.B)
          for (i <- 0 until n; j <- 0 until n) {
            dut.io.weights(i)(j).expect(weights(i)(j).S)
          }
          loadedDone = true
        }

        if (dut.io.memReadEn.peek().litToBoolean && !stallNow) {
          val addr = dut.io.memAddr.peek().litValue.toInt - baseRow
          nextRdata = memRows(addr)
        }

        dut.clock.step()
        cycles += 1
      }

      loadedDone mustBe true
      // rowsPerBlk read cycles + 1 stall cycle + 1 load cycle
      cycles mustBe (rowsPerBlk + 2)
    }
  }

  "SystolicArray matches software matrix multiply at N=4 (Profile R1) with B=4 vectors" in {
    runMultiBlockMatmul(Params.R1, seed = 101)
  }

  "SystolicArray matches software matrix multiply at N=8 (Profile F1) with B=4 vectors" in {
    runMultiBlockMatmul(Params.F1, seed = 202)
  }

  "BlockLoader unpacks row-major weights and handles refresh stalls at N=4 (Profile R1)" in {
    runBlockLoaderTest(Params.R1, seed = 303)
  }

  "BlockLoader unpacks row-major weights and handles refresh stalls at N=8 (Profile F1)" in {
    runBlockLoaderTest(Params.F1, seed = 404)
  }
}
