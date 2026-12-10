package libretpu.fpga

import chisel3._
import libretpu.common.Params
import libretpu.link.LinkDirIO
import libretpu.mem.MacroTiming
import libretpu.top.Chip

/** Sipeed Tang Nano 20K (Gowin GW2AR-18) FPGA top-level for LibreTPU Profile F1.
  *
  * Connects a Profile F1 `Chip` (8x8 INT8 systolic array, 4-bit nibble links)
  * to the GW2AR-18's on-package 8 MB 32-bit SDR SDRAM via `SdramMemoryAdapter`,
  * replicating LibreTPU's per-core refresh-managed DRAM architecture on real hardware.
  */
class TangNano20kTop(val p: Params = Params.F1) extends Module {
  val io = IO(new Bundle {
    // 4-bit nibble bidirectional links (14 pins per port -> fits on Tang Nano 20K headers)
    val hostTx = new LinkDirIO(p)
    val hostRx = Flipped(new LinkDirIO(p))
    val westTx = new LinkDirIO(p)
    val westRx = Flipped(new LinkDirIO(p))
    val eastTx = new LinkDirIO(p)
    val eastRx = Flipped(new LinkDirIO(p))

    // On-package 32-bit SDR SDRAM pins
    val sdram = new SdramPinsIO

    // 4-bit debug LEDs
    val dbg = Output(UInt(4.W))
  })

  val chip  = Module(new Chip(p, MacroTiming.TangNano20kSdram))
  val sdram = Module(new SdramMemoryAdapter(p))

  chip.io.hostTx <> io.hostTx
  chip.io.hostRx <> io.hostRx
  chip.io.westTx <> io.westTx
  chip.io.westRx <> io.westRx
  chip.io.eastTx <> io.eastTx
  chip.io.eastRx <> io.eastRx
  io.dbg         := chip.io.dbg

  sdram.io.banks   <> chip.io.banks
  sdram.io.memPage := 0.U // wired to TileRegBank.memPage when paging is exposed on Chip
  sdram.io.sdram   <> io.sdram
}
