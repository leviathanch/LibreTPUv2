package libretpu.common

import chisel3.util.log2Ceil

/** Architecture parameters for LibreTPU (Specification §2.4, Table 2.2).
  *
  * Every RTL module takes a `Params` instance so no widths, depths or sizes are
  * hard-coded in module bodies.
  */
final case class Params(
  arraySize: Int = 4,
  tilesPerSide: Int = 1,
  bankRows: Int = 64,
  bankWidthBits: Int = 64,
  bankCount: Int = 2,
  maxBatch: Int = 4,
  maxPayloadFlits: Int = 31,
  cmdQueueDepth: Int = 4,
  dataWidth: Int = 8,
  accWidth: Int = 32,
  flitWidth: Int = 16,
  linkBeatWidth: Int = 8,
  memPageBits: Int = 0,
  clkPeriodNsReset: Int = 20,
  tRetNsReset: Int = 56783,
  implId: Int = 1,
  specVersion: Int = 0x10,
) {
  require(arraySize >= 4 && arraySize <= 64 && (arraySize & (arraySize - 1)) == 0,
    s"arraySize (N) must be a power of two in [4, 64], got $arraySize")
  require(tilesPerSide >= 1 && tilesPerSide <= 4,
    s"tilesPerSide (k) must be in [1, 4], got $tilesPerSide")
  require(bankRows >= 32 && bankRows <= 256,
    s"bankRows (R_B) must be in [32, 256], got $bankRows")
  require(bankWidthBits == 32 || bankWidthBits == 64,
    s"bankWidthBits (W_B) must be 32 or 64, got $bankWidthBits")
  require(bankCount == 2,
    s"bankCount must be 2, got $bankCount")
  require(maxBatch >= 1 && maxBatch <= 16,
    s"maxBatch (B_max) must be in [1, 16], got $maxBatch")
  require(maxPayloadFlits == 31,
    s"maxPayloadFlits (L_max) must be 31, got $maxPayloadFlits")
  require(cmdQueueDepth >= 4 && cmdQueueDepth <= 32 && (cmdQueueDepth & (cmdQueueDepth - 1)) == 0,
    s"cmdQueueDepth (Q_cmd) must be a power of two in [4, 32], got $cmdQueueDepth")
  require(dataWidth == 8 && accWidth == 32,
    s"v1.0 requires INT8 dataWidth and INT32 accWidth, got ($dataWidth, $accWidth)")
  require(flitWidth == 16 && flitWidth % linkBeatWidth == 0 && (linkBeatWidth == 4 || linkBeatWidth == 8),
    s"linkBeatWidth must be 4 or 8 dividing flitWidth=16, got $linkBeatWidth")
  require(memPageBits >= 0 && memPageBits <= 22,
    s"memPageBits must be in [0, 22], got $memPageBits")

  def numTiles: Int      = tilesPerSide * tilesPerSide
  def log2N: Int         = log2Ceil(arraySize)
  def rowAddrWidth: Int  = log2Ceil(bankRows)
  def bankRowBytes: Int  = bankWidthBits / 8
  def bankSizeBytes: Int = bankRows * bankRowBytes
  def beatsPerFlit: Int  = flitWidth / linkBeatWidth

  /** Value of the read-only CHIP_ID register (Table 8.1).
    * Bits 31:16 = implId, 15:8 = specVersion (0x10 = v1.0), 7:4 = log2(N), 3:0 = k.
    */
  def chipIdValue: BigInt =
    (BigInt(implId & 0xffff) << 16) |
      (BigInt(specVersion & 0xff) << 8) |
      (BigInt(log2N & 0xf) << 4) |
      BigInt(tilesPerSide & 0xf)
}

object Params {
  /** Realization profile R1: single-tile 4x4 node on IHP SG13G2 (Table 2.2). */
  val R1: Params = Params(
    arraySize = 4,
    tilesPerSide = 1,
    bankRows = 64,
    bankWidthBits = 64,
    maxBatch = 4,
    cmdQueueDepth = 4,
    linkBeatWidth = 8,
    memPageBits = 0,
    clkPeriodNsReset = 20,
    tRetNsReset = 56783,
  )

  /** FPGA emulation profile F1: Tang Nano 20K (GW2AR-18) with 8 MB on-package SDR SDRAM.
    * Uses 4-bit nibble links (14 pins per bidirectional port) and 14-bit MEM_PAGE
    * addressing (16384 pages x 512 B = 8 MB per node).
    */
  val F1: Params = Params(
    arraySize = 8,
    tilesPerSide = 1,
    bankRows = 64,
    bankWidthBits = 64,
    maxBatch = 4,
    cmdQueueDepth = 4,
    linkBeatWidth = 4,
    memPageBits = 14,
    clkPeriodNsReset = 20,
    tRetNsReset = 64000000, // 64 ms nominal SDR SDRAM retention
    implId = 2,
  )
}
