package libretpu.mem

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import libretpu.common.Params
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers

/** Behavioral decaying eDRAM macro implementing Table 5.1 (`MemoryMacroIO`).
  *
  * Each row tracks its age in cycles since its last write or refresh. If a row's
  * age exceeds `retentionCycles`, its contents decay (corrupt to 0), modeling
  * charge leakage when refresh is disabled or too slow.
  */
class SimEdramMacro(val p: Params, val retentionCycles: Int, val refBusyCycles: Int = 2) extends Module {
  val io = IO(Flipped(new MemoryMacroIO(p)))

  val mem    = RegInit(VecInit(Seq.fill(p.bankRows)(0.U(p.bankWidthBits.W))))
  val rowAge = RegInit(VecInit(Seq.fill(p.bankRows)(0.U(32.W))))
  val rdata  = RegInit(0.U(p.bankWidthBits.W))
  val refRem = RegInit(0.U(8.W))

  val busy = refRem =/= 0.U
  io.ref_busy := busy
  io.ready    := !busy
  io.dout     := rdata

  // Age every row each cycle; decay rows exceeding retentionCycles
  for (r <- 0 until p.bankRows) {
    when(rowAge(r) >= retentionCycles.U) {
      mem(r) := 0.U
    }.otherwise {
      rowAge(r) := rowAge(r) + 1.U
    }
  }

  when(busy) {
    refRem := refRem - 1.U
  }.elsewhen(io.ref_req) {
    // Refresh the addressed row and hold ref_busy for (refBusyCycles - 1) additional cycles
    rowAge(io.addr) := 0.U
    if (refBusyCycles > 1) {
      refRem := (refBusyCycles - 1).U
    }
  }.elsewhen(!io.csb) {
    when(!io.web) {
      mem(io.addr)    := io.din
      rowAge(io.addr) := 0.U
    }.otherwise {
      rdata := mem(io.addr)
    }
  }
}

/** Test harness pairing `EdramController` with two `SimEdramMacro` banks. */
class EdramSystemHarness(val p: Params, val retentionCycles: Int) extends Module {
  val ctrl  = Module(new EdramController(p, MacroTiming.LibrePdkEdram25C))
  val bank0 = Module(new SimEdramMacro(p, retentionCycles))
  val bank1 = Module(new SimEdramMacro(p, retentionCycles))

  val io = IO(new Bundle {
    val tileBank    = Input(UInt(1.W))
    val tile        = new BankPortIO(p)
    val hostBank    = Input(UInt(1.W))
    val host        = new BankPortIO(p)
    val refEn       = Input(Bool())
    val refNow      = Input(Bool())
    val tRetNs      = Input(UInt(32.W))
    val clkPeriodNs = Input(UInt(32.W))
    val refreshStat = Output(UInt(32.W))
  })

  ctrl.io.tileBank    := io.tileBank
  ctrl.io.tile        <> io.tile
  ctrl.io.hostBank    := io.hostBank
  ctrl.io.host        <> io.host
  ctrl.io.refEn       := io.refEn
  ctrl.io.refNow      := io.refNow
  ctrl.io.tRetNs      := io.tRetNs
  ctrl.io.clkPeriodNs := io.clkPeriodNs
  io.refreshStat      := ctrl.io.refreshStat

  ctrl.io.banks(0) <> bank0.io
  ctrl.io.banks(1) <> bank1.io
}

/** Checks R-5.1, R-5.2, R-5.4, R-5.5, and R-5.6 for EdramController. */
class EdramControllerSpec extends AnyFreeSpec with Matchers with ChiselSim {

  // Use scaled-down retention (640 cycles at 20 ns/cycle => 12,800 ns) so ChiselSim
  // tests full retention survival & decay quickly while exercising the exact Eq. (5.2) math.
  private val retCycles   = 640
  private val clkPeriodNs = 20
  private val tRetNs      = retCycles * clkPeriodNs // 12,800 ns -> N_int = 0.5*12800/(64*20) = 5 cycles

  private def initHarness(dut: EdramSystemHarness): Unit = {
    dut.reset.poke(true.B)
    dut.io.tileBank.poke(0.U)
    dut.io.tile.req.poke(false.B)
    dut.io.tile.we.poke(false.B)
    dut.io.tile.addr.poke(0.U)
    dut.io.tile.wdata.poke(0.U)
    dut.io.hostBank.poke(1.U)
    dut.io.host.req.poke(false.B)
    dut.io.host.we.poke(false.B)
    dut.io.host.addr.poke(0.U)
    dut.io.host.wdata.poke(0.U)
    dut.io.refEn.poke(true.B)
    dut.io.refNow.poke(false.B)
    dut.io.tRetNs.poke(tRetNs.U)
    dut.io.clkPeriodNs.poke(clkPeriodNs.U)
    dut.clock.step()
    dut.reset.poke(false.B)
  }

  private def hostWrite(dut: EdramSystemHarness, bank: Int, row: Int, data: BigInt): Unit = {
    dut.io.hostBank.poke(bank.U)
    dut.io.host.req.poke(true.B)
    dut.io.host.we.poke(true.B)
    dut.io.host.addr.poke(row.U)
    dut.io.host.wdata.poke(data.U)
    var guard = 0
    while (!dut.io.host.ready.peek().litToBoolean && guard < 20) {
      dut.clock.step()
      guard += 1
    }
    dut.io.host.ready.expect(true.B)
    dut.clock.step()
    dut.io.host.req.poke(false.B)
    dut.io.host.we.poke(false.B)
  }

  private def tileRead(dut: EdramSystemHarness, bank: Int, row: Int): BigInt = {
    dut.io.tileBank.poke(bank.U)
    dut.io.tile.req.poke(true.B)
    dut.io.tile.we.poke(false.B)
    dut.io.tile.addr.poke(row.U)
    var guard = 0
    while (!dut.io.tile.ready.peek().litToBoolean && guard < 20) {
      dut.clock.step()
      guard += 1
    }
    dut.io.tile.ready.expect(true.B)
    dut.clock.step()
    dut.io.tile.req.poke(false.B)
    dut.io.tile.rdata.peek().litValue
  }

  "Shard survives longer than T_ret with refresh enabled and incurs 0 stalls during idle windows (R-5.4)" in {
    simulate(new EdramSystemHarness(Params.R1, retCycles)) { dut =>
      initHarness(dut)

      // Write 8 rows to bank 0
      val pattern = (0 until 8).map(r => BigInt("0102030405060700", 16) + r)
      for (r <- 0 until 8) {
        hostWrite(dut, bank = 0, row = r, data = pattern(r))
      }

      // Wait 1.5x retentionCycles with bank idle (refresh runs with zero tile stalls)
      dut.clock.step((retCycles * 3) / 2)

      val stat      = dut.io.refreshStat.peek().litValue
      val refDone   = (stat & 0xffff).toInt
      val tileStall = ((stat >> 16) & 0xffff).toInt
      refDone must be >= 64
      tileStall mustBe 0

      // Verify all 8 rows survived intact
      for (r <- 0 until 8) {
        tileRead(dut, bank = 0, row = r) mustBe pattern(r)
      }
    }
  }

  "Shard decays after T_ret when refresh is disabled (R-5.6 retention measurement)" in {
    simulate(new EdramSystemHarness(Params.R1, retCycles)) { dut =>
      initHarness(dut)
      dut.io.refEn.poke(false.B)

      val testVal = BigInt("CAFEBABE12345678", 16)
      hostWrite(dut, bank = 0, row = 3, data = testVal)

      // Immediately readable
      tileRead(dut, bank = 0, row = 3) mustBe testVal

      // Wait beyond retentionCycles without refresh -> row decays to 0
      dut.clock.step(retCycles + 20)
      tileRead(dut, bank = 0, row = 3) mustBe BigInt(0)
    }
  }

  "Dual-bank ping-pong allows simultaneous tile and host accesses without contention (R-5.2)" in {
    simulate(new EdramSystemHarness(Params.R1, retCycles)) { dut =>
      initHarness(dut)
      dut.io.refEn.poke(false.B) // isolate ping-pong behavior from refresh

      val tileVal = BigInt("1122334455667788", 16)
      val hostVal = BigInt("AABBCCDDEEFF0011", 16)
      hostWrite(dut, bank = 0, row = 0, data = tileVal)

      // Simultaneously: tile reads bank 0 while host writes bank 1
      dut.io.tileBank.poke(0.U)
      dut.io.tile.req.poke(true.B)
      dut.io.tile.we.poke(false.B)
      dut.io.tile.addr.poke(0.U)

      dut.io.hostBank.poke(1.U)
      dut.io.host.req.poke(true.B)
      dut.io.host.we.poke(true.B)
      dut.io.host.addr.poke(5.U)
      dut.io.host.wdata.poke(hostVal.U)

      dut.io.tile.ready.expect(true.B)
      dut.io.host.ready.expect(true.B)
      dut.clock.step()

      dut.io.tile.req.poke(false.B)
      dut.io.host.req.poke(false.B)
      dut.io.tile.rdata.expect(tileVal.U)

      // Verify host write to bank 1 landed
      tileRead(dut, bank = 1, row = 5) mustBe hostVal
    }
  }

  "Continuous tile access during refresh is stalled and counted in REFRESH_STAT (R-5.4)" in {
    simulate(new EdramSystemHarness(Params.R1, retCycles)) { dut =>
      initHarness(dut)

      // Hold tile.req high continuously on bank 0 for 30 cycles -> must encounter refreshes
      dut.io.tileBank.poke(0.U)
      dut.io.tile.req.poke(true.B)
      dut.io.tile.we.poke(false.B)
      dut.io.tile.addr.poke(0.U)
      dut.clock.step(30)
      dut.io.tile.req.poke(false.B)

      val stat      = dut.io.refreshStat.peek().litValue
      val tileStall = ((stat >> 16) & 0xffff).toInt
      tileStall must be > 0
    }
  }
}
