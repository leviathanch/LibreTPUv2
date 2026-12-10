package libretpu.compute

import chisel3._

/** Arithmetic primitives for LibreTPU (Specification Chapter 3: R-3.1, R-3.2, R-3.3).
  *
  * Kept strictly within the Yosys-synthesizable SystemVerilog subset.
  */
object Formats {

  /** Signed addition with saturation to [-2^(width-1), 2^(width-1)-1].
    * Returns `(saturatedSum, overflow)`.
    */
  def satAdd(a: SInt, b: SInt, width: Int): (SInt, Bool) = {
    val maxVal = ((BigInt(1) << (width - 1)) - 1).S(width.W)
    val minVal = (-(BigInt(1) << (width - 1))).S(width.W)

    // Exact (width + 1)-bit signed sum.
    val sum = a +& b
    val signExt = sum(width)
    val signBit = sum(width - 1)
    val posOvf  = !signExt && signBit
    val negOvf  = signExt && !signBit
    val ovf     = posOvf || negOvf

    val result = Wire(SInt(width.W))
    when(posOvf) {
      result := maxVal
    }.elsewhen(negOvf) {
      result := minVal
    }.otherwise {
      result := sum(width - 1, 0).asSInt
    }
    (result, ovf)
  }

  /** Saturate a signed integer `x` to `outWidth` bits ([-2^(outWidth-1), 2^(outWidth-1)-1]). */
  def satSInt(x: SInt, outWidth: Int): SInt = {
    val maxVal = ((BigInt(1) << (outWidth - 1)) - 1).S(outWidth.W)
    val minVal = (-(BigInt(1) << (outWidth - 1))).S(outWidth.W)

    val result = Wire(SInt(outWidth.W))
    when(x > maxVal) {
      result := maxVal
    }.elsewhen(x < minVal) {
      result := minVal
    }.otherwise {
      result := x(outWidth - 1, 0).asSInt
    }
    result
  }

  /** Vector unit operation in the exact order of Table 3.1 (R-3.3):
    * 1. Arithmetic right shift by `shift` (0..15), rounding toward -infinity.
    * 2. Optional ReLU (negative -> 0).
    * 3. Optional saturation to INT8 (sign-extended back to accWidth; caller takes low byte when sat=1).
    */
  def vpuApply(acc: SInt, shift: UInt, relu: Bool, sat: Bool, dataWidth: Int = 8, accWidth: Int = 32): SInt = {
    val shifted  = (acc >> shift).asSInt
    val rect     = Mux(relu && (shifted < 0.S), 0.S(accWidth.W), shifted)
    val satVal   = satSInt(rect, dataWidth).pad(accWidth)
    Mux(sat, satVal, rect)
  }
}

/** Pure Scala golden reference model for Chapter 3 arithmetic. */
object FormatsRef {
  def satAdd32(a: Int, b: Int): (Int, Boolean) = {
    val sum = a.toLong + b.toLong
    if (sum > Int.MaxValue.toLong) (Int.MaxValue, true)
    else if (sum < Int.MinValue.toLong) (Int.MinValue, true)
    else (sum.toInt, false)
  }

  def vpuApply(acc: Int, shift: Int, relu: Boolean, sat: Boolean): Int = {
    require(shift >= 0 && shift <= 15)
    // Java/Scala `>>` on signed Int is arithmetic right shift (rounds toward -infinity).
    val shifted = acc >> shift
    val rect    = if (relu && shifted < 0) 0 else shifted
    if (sat) {
      if (rect > 127) 127
      else if (rect < -128) -128
      else rect
    } else {
      rect
    }
  }
}
