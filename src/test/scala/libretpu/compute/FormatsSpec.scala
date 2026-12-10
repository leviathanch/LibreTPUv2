package libretpu.compute

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers

import scala.util.Random

/** Thin test wrapper exposing `Formats.satAdd` and `Formats.vpuApply` for ChiselSim. */
class FormatsHarness extends Module {
  val io = IO(new Bundle {
    val a      = Input(SInt(32.W))
    val b      = Input(SInt(32.W))
    val sum    = Output(SInt(32.W))
    val ovf    = Output(Bool())
    val acc    = Input(SInt(32.W))
    val shift  = Input(UInt(4.W))
    val relu   = Input(Bool())
    val sat    = Input(Bool())
    val vpuOut = Output(SInt(32.W))
  })
  val (s, o) = Formats.satAdd(io.a, io.b, 32)
  io.sum    := s
  io.ovf    := o
  io.vpuOut := Formats.vpuApply(io.acc, io.shift, io.relu, io.sat)
}

/** Checks R-3.1, R-3.2, and R-3.3 against `FormatsRef`. */
class FormatsSpec extends AnyFreeSpec with Matchers with ChiselSim {

  "Formats.satAdd matches FormatsRef.satAdd32 on edge cases and random inputs (R-3.2)" in {
    simulate(new FormatsHarness) { dut =>
      val edges = Seq(
        (Int.MaxValue, 0),
        (Int.MaxValue, 1),
        (Int.MaxValue, Int.MaxValue),
        (Int.MinValue, 0),
        (Int.MinValue, -1),
        (Int.MinValue, Int.MinValue),
        (Int.MaxValue, Int.MinValue),
        (-16256, 16384),
      )
      val rng = new Random(7)
      val randPairs = Seq.fill(100)((rng.nextInt(), rng.nextInt()))

      for ((a, b) <- edges ++ randPairs) {
        dut.io.a.poke(a.S)
        dut.io.b.poke(b.S)
        dut.clock.step()
        val (expSum, expOvf) = FormatsRef.satAdd32(a, b)
        dut.io.sum.expect(expSum.S)
        dut.io.ovf.expect(expOvf.B)
      }
    }
  }

  "Formats.vpuApply matches Table 3.1 shift -> relu -> sat order (R-3.3)" in {
    simulate(new FormatsHarness) { dut =>
      val testAccs = Seq(
        0, 1, -1, 127, 128, -128, -129, 511, -511, 100000, -100000,
        Int.MaxValue, Int.MinValue,
      )
      for {
        acc   <- testAccs
        shift <- Seq(0, 1, 2, 7, 15)
        relu  <- Seq(false, true)
        sat   <- Seq(false, true)
      } {
        dut.io.acc.poke(acc.S)
        dut.io.shift.poke(shift.U)
        dut.io.relu.poke(relu.B)
        dut.io.sat.poke(sat.B)
        dut.clock.step()
        val exp = FormatsRef.vpuApply(acc, shift, relu, sat)
        dut.io.vpuOut.expect(exp.S)
      }
    }
  }
}
