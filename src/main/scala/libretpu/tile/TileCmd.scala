package libretpu.tile

import chisel3._
import libretpu.common.Params

/** Packet constants and command definitions (Specification Chapters 6 & 7). */
object PktConst {
  // Packet types (Table 6.1)
  val TYPE_CMD    = 0
  val TYPE_REGW   = 1
  val TYPE_REGR   = 2
  val TYPE_ACK    = 3
  val TYPE_DATA   = 4
  val TYPE_STATUS = 5

  // Endpoints (§6.1.1)
  val EP_TILE_CMD  = 0
  val EP_TILE_REG  = 1
  val EP_NODE_REG  = 2

  // Tile command opcodes (Table 7.2)
  val OP_WWR = 0
  val OP_GIN = 1
  val OP_GEM = 2
  val OP_RD  = 3
  val OP_TST = 4

  // Tile control FSM state codes (Table 4.3)
  val FSM_IDLE    = 0
  val FSM_LOAD    = 1
  val FSM_COMPUTE = 2
  val FSM_STORE   = 3
  val FSM_REFRESH = 4

  // Bank region row/byte boundaries (Table 5.3, 512 B bank)
  val WEIGHT_BASE_ROW = 0
  val ACT_BASE_BYTE   = 0x100
  val ACT_END_BYTE    = 0x180 // exclusive
  val RES_BASE_BYTE   = 0x180
  val RES_SIZE_BYTES  = 64
}

/** 16-bit flit stream with end-of-packet marker used between Router and Tile. */
class FlitBeat extends Bundle {
  val data = UInt(16.W)
  val last = Bool()
}

/** Decoded GEM command parameters (Table 7.2, Opcode 2).
  *
  * Word 1: [15:12] opcode=2, [11:6] kBlocks (K/N, 1..32), [5:1] jBlocks (J/N, 1..16), [0] bank
  * Word 2: [15:12] bMinus1 (B-1, 0..15), [5] sat, [4] relu, [3:0] shift
  * Word 3: [5:0] resOffset (byte offset inside 64-byte results region)
  */
class GemDesc extends Bundle {
  val kBlocks   = UInt(6.W)
  val jBlocks   = UInt(5.W)
  val bank      = UInt(1.W)
  val bMinus1   = UInt(4.W)
  val shift     = UInt(4.W)
  val relu      = Bool()
  val sat       = Bool()
  val resOffset = UInt(6.W)
}

object GemDesc {
  def decode(word1: UInt, word2: UInt, word3: UInt): GemDesc = {
    val d = Wire(new GemDesc)
    d.kBlocks   := word1(11, 6)
    d.jBlocks   := word1(5, 1)
    d.bank      := word1(0)
    d.bMinus1   := word2(15, 12)
    d.sat       := word2(5)
    d.relu      := word2(4)
    d.shift     := word2(3, 0)
    d.resOffset := word3(5, 0)
    d
  }

  /** Checks all shard rules of Specification §4.7 (R-4.4, R-7.3). */
  def isValid(d: GemDesc, p: Params): Bool = {
    val n = p.arraySize
    val k = d.kBlocks * n.U(7.W) // up to 32 * N
    val j = d.jBlocks * n.U(7.W) // up to 16 * N
    val b = d.bMinus1 +& 1.U     // 1..16

    val kMult8  = (k(2, 0) === 0.U)
    val kBounds = (d.kBlocks >= 1.U) && (k <= 128.U) && kMult8
    val jBounds = (d.jBlocks >= 1.U) && (j <= 64.U)
    val bBounds = (b >= 1.U) && (b <= p.maxBatch.U)

    val kjProd  = k * j
    val bkProd  = b * k
    val bjProd  = b * j
    val resSize = Mux(d.sat, bjProd, bjProd << 2)

    val weightOk = kjProd <= 256.U
    val actOk    = bkProd <= 128.U
    val resOk    = (d.resOffset +& resSize) <= PktConst.RES_SIZE_BYTES.U

    kBounds && jBounds && bBounds && weightOk && actOk && resOk
  }
}
