package libretpu.compute

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import libretpu.common.Params
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers

import scala.util.Random

class VpuHarness(p: Params) extends Module {
  val vpu = Module(new Vpu(p))
  val io  = IO(chiselTypeOf(vpu.io))
  vpu.io <> io
}

/** Checks R-3.3 for Vpu at N=4 (Profile R1) and N=8 (Profile F1). */
class VpuSpec extends AnyFreeSpec with Matchers with ChiselSim {

  private def runVpuTest(p: Params, seed: Int): Unit = {
    val n   = p.arraySize
    val rng = new Random(seed)

    simulate(new VpuHarness(p)) { dut =>
      for (_ <- 0 until 40) {
        val shift = rng.nextInt(16)
        val relu  = rng.nextBoolean()
        val sat   = rng.nextBoolean()
        val ins   = Array.fill(n)(rng.nextInt())

        dut.io.shift.poke(shift.U)
        dut.io.relu.poke(relu.B)
        dut.io.sat.poke(sat.B)
        for (j <- 0 until n) dut.io.in(j).poke(ins(j).S)
        dut.clock.step()

        for (j <- 0 until n) {
          val exp = FormatsRef.vpuApply(ins(j), shift, relu, sat)
          dut.io.out(j).expect(exp.S)
          dut.io.outBytes(j).expect((exp & 0xff).U)
        }
      }
    }
  }

  "Vpu matches FormatsRef across all lanes at N=4 (Profile R1)" in {
    runVpuTest(Params.R1, seed = 11)
  }

  "Vpu matches FormatsRef across all lanes at N=8 (Profile F1)" in {
    runVpuTest(Params.F1, seed = 22)
  }
}
