package libretpu.compute

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers

import scala.util.Random

class PeSpec extends AnyFreeSpec with Matchers with ChiselSim {

  "Pe keeps its weight and accumulates a*w into the partial sum" in {
    val dataWidth = 8
    simulate(new Pe(dataWidth, accWidth = 24)) { dut =>
      dut.reset.poke(true.B)
      dut.clock.step()
      dut.reset.poke(false.B)

      val weight = 170 // deliberately not a power of two
      dut.io.aWest.poke(0.U)
      dut.io.psNorth.poke(0.U)
      dut.io.wIn.poke(weight.U)
      dut.io.wLoad.poke(true.B)
      dut.clock.step()
      dut.io.wLoad.poke(false.B)

      var acc      = BigInt(0)
      var prevA    = 0
      val rng      = new Random(1)
      for (_ <- 0 until 50) {
        val a = rng.nextInt(1 << dataWidth)
        dut.io.aWest.poke(a.U)
        dut.io.psNorth.poke(acc.U)
        // Before the edge the activation register still holds the previous value.
        dut.io.aEast.expect(prevA.U)
        dut.clock.step()
        acc = acc + BigInt(a) * BigInt(weight)
        dut.io.psSouth.expect(acc)
        dut.io.aEast.expect(a.U)
        prevA = a
      }
    }
  }
}
