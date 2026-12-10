package libretpu.compute

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import libretpu.common.Params
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers

import scala.util.Random

/** Checks R-3.1, R-3.2, and R-4.1 for the signed saturating processing element. */
class PeSpec extends AnyFreeSpec with Matchers with ChiselSim {

  "Pe keeps its signed INT8 weight and accumulates signed a*w into INT32 (R-3.1, R-4.1)" in {
    simulate(new Pe(Params.R1)) { dut =>
      dut.reset.poke(true.B)
      dut.clock.step()
      dut.reset.poke(false.B)

      val weight = -73 // signed INT8
      dut.io.aWest.poke(0.S)
      dut.io.psNorth.poke(0.S)
      dut.io.wIn.poke(weight.S)
      dut.io.wLoad.poke(true.B)
      dut.clock.step()
      dut.io.wLoad.poke(false.B)

      var acc   = 0
      var prevA = 0
      val rng   = new Random(42)
      for (_ <- 0 until 64) {
        val a = rng.nextInt(256) - 128 // [-128, +127]
        dut.io.aWest.poke(a.S)
        dut.io.psNorth.poke(acc.S)
        dut.io.aEast.expect(prevA.S)
        dut.clock.step()

        val (nextAcc, ovf) = FormatsRef.satAdd32(acc, a * weight)
        dut.io.psSouth.expect(nextAcc.S)
        dut.io.ovf.expect(ovf.B)
        dut.io.aEast.expect(a.S)
        acc = nextAcc
        prevA = a
      }
    }
  }

  "Pe saturates at INT32 limits and raises ovf on both positive and negative overflow (R-3.2)" in {
    simulate(new Pe(Params.R1)) { dut =>
      dut.reset.poke(true.B)
      dut.clock.step()
      dut.reset.poke(false.B)

      // Load weight = -128 -> (-128)*(-128) = +16384, (+127)*(-128) = -16256
      dut.io.wIn.poke((-128).S)
      dut.io.wLoad.poke(true.B)
      dut.clock.step()
      dut.io.wLoad.poke(false.B)

      // Positive overflow: (Int.MaxValue - 10) + 16384 -> Int.MaxValue, ovf = true
      dut.io.aWest.poke((-128).S)
      dut.io.psNorth.poke((Int.MaxValue - 10).S)
      dut.clock.step()
      dut.io.psSouth.expect(Int.MaxValue.S)
      dut.io.ovf.expect(true.B)

      // Negative overflow: (Int.MinValue + 10) + (-16256) -> Int.MinValue, ovf = true
      dut.io.aWest.poke(127.S)
      dut.io.psNorth.poke((Int.MinValue + 10).S)
      dut.clock.step()
      dut.io.psSouth.expect(Int.MinValue.S)
      dut.io.ovf.expect(true.B)

      // Non-overflowing next cycle clears ovf
      dut.io.aWest.poke(1.S)
      dut.io.psNorth.poke(100.S)
      dut.clock.step()
      dut.io.psSouth.expect((100 - 128).S)
      dut.io.ovf.expect(false.B)
    }
  }
}
