package libretpu.common

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers

/** Checks R-8.1 for NodeRegBank and TileRegBank across Profile R1 and Profile F1. */
class RegMapSpec extends AnyFreeSpec with Matchers with ChiselSim {

  "NodeRegBank exposes Table 8.1 reset values, RW access, REF_NOW pulse, and zero for unlisted addrs (R-8.1)" in {
    val p = Params.R1
    simulate(new NodeRegBank(p)) { dut =>
      dut.reset.poke(true.B)
      dut.io.bus.wen.poke(false.B)
      dut.io.bus.addr.poke(0.U)
      dut.io.bus.wdata.poke(0.U)
      dut.io.pktRxInc.poke(false.B)
      dut.io.pktDropInc.poke(false.B)
      dut.io.refreshStat.poke(0x0003000aL.U)
      dut.clock.step()
      dut.reset.poke(false.B)

      // Check reset values
      dut.io.bus.addr.poke(RegMap.NODE_CHIP_ID.U)
      dut.io.bus.rdata.expect(p.chipIdValue.U) // 0x00011021 for R1 (impl=1, ver=0x10, log2(4)=2, k=1)

      dut.io.bus.addr.poke(RegMap.NODE_REFRESH_CTRL.U)
      dut.io.bus.rdata.expect(1.U)

      dut.io.bus.addr.poke(RegMap.NODE_T_RET_NS.U)
      dut.io.bus.rdata.expect(56783.U)

      dut.io.bus.addr.poke(RegMap.NODE_CLK_PERIOD_NS.U)
      dut.io.bus.rdata.expect(20.U)

      // Unlisted address reads as zero
      dut.io.bus.addr.poke(0x3c.U)
      dut.io.bus.rdata.expect(0.U)

      // Write SCRATCH and verify
      dut.io.bus.addr.poke(RegMap.NODE_SCRATCH.U)
      dut.io.bus.wdata.poke(0xdeadbeefL.U)
      dut.io.bus.wen.poke(true.B)
      dut.clock.step()
      dut.io.bus.wen.poke(false.B)
      dut.io.bus.rdata.expect(0xdeadbeefL.U)

      // REF_NOW write-1-pulse asserts refNow for one cycle and reads back 0
      dut.io.bus.addr.poke(RegMap.NODE_REFRESH_CTRL.U)
      dut.io.bus.wdata.poke(0x3.U) // REF_EN=1, REF_NOW=1
      dut.io.bus.wen.poke(true.B)
      dut.io.refNow.expect(true.B)
      dut.clock.step()
      dut.io.bus.wen.poke(false.B)
      dut.io.refNow.expect(false.B)
      dut.io.bus.rdata.expect(1.U) // bit 1 reads as 0

      // RO CHIP_ID ignores writes
      dut.io.bus.addr.poke(RegMap.NODE_CHIP_ID.U)
      dut.io.bus.wdata.poke(0xffffffffL.U)
      dut.io.bus.wen.poke(true.B)
      dut.clock.step()
      dut.io.bus.wen.poke(false.B)
      dut.io.bus.rdata.expect(p.chipIdValue.U)
    }
  }

  "TileRegBank supports Table 8.2 registers and MEM_PAGE on Profile F1 (0 on R1)" in {
    // R1: memPageBits = 0 -> MEM_PAGE always reads 0
    simulate(new TileRegBank(Params.R1, tileIndex = 0)) { dut =>
      dut.reset.poke(true.B)
      dut.io.bus.wen.poke(false.B)
      dut.io.bus.addr.poke(0.U)
      dut.io.bus.wdata.poke(0.U)
      dut.io.fsmState.poke(2.U)
      dut.io.busy.poke(true.B)
      dut.io.ovfSticky.poke(true.B)
      dut.io.queueOcc.poke(3.U)
      dut.io.ovfCnt.poke(1.U)
      dut.io.cmdCnt.poke(5.U)
      dut.io.lastCycles.poke(208.U)
      dut.clock.step()
      dut.reset.poke(false.B)

      dut.io.bus.addr.poke(RegMap.TILE_CYCLES.U)
      dut.io.bus.rdata.expect(208.U)

      dut.io.bus.addr.poke(RegMap.TILE_MEM_PAGE.U)
      dut.io.bus.wdata.poke(0x1234.U)
      dut.io.bus.wen.poke(true.B)
      dut.clock.step()
      dut.io.bus.wen.poke(false.B)
      dut.io.bus.rdata.expect(0.U)
    }

    // F1: memPageBits = 14 -> MEM_PAGE stores lower 14 bits
    simulate(new TileRegBank(Params.F1, tileIndex = 0)) { dut =>
      dut.reset.poke(true.B)
      dut.io.bus.wen.poke(false.B)
      dut.io.bus.addr.poke(0.U)
      dut.io.bus.wdata.poke(0.U)
      dut.io.fsmState.poke(0.U)
      dut.io.busy.poke(false.B)
      dut.io.ovfSticky.poke(false.B)
      dut.io.queueOcc.poke(0.U)
      dut.io.ovfCnt.poke(0.U)
      dut.io.cmdCnt.poke(0.U)
      dut.io.lastCycles.poke(0.U)
      dut.clock.step()
      dut.reset.poke(false.B)

      dut.io.bus.addr.poke(RegMap.TILE_MEM_PAGE.U)
      dut.io.bus.wdata.poke(0xffff.U)
      dut.io.bus.wen.poke(true.B)
      dut.clock.step()
      dut.io.bus.wen.poke(false.B)
      dut.io.bus.rdata.expect(0x3fff.U) // 14-bit mask
      dut.io.memPage.expect(0x3fff.U)
    }
  }
}
