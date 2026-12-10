package libretpu.tile

import chisel3._
import chisel3.util.{Enum, is, log2Ceil, switch}
import libretpu.common.Params
import libretpu.compute.{BlockLoader, SystolicArray, Vpu}
import libretpu.mem.BankPortIO

/** Tile GEM execution state machine (Specification §4.5–§4.8, Table 4.3, R-4.3, R-4.5).
  *
  * Sequences `(K/N) x (J/N)` block passes for one `GEM` command:
  *   - Load weight block via `BlockLoader` (state 1 = Load)
  *   - Stream `B` activation vectors through `SystolicArray` (state 2 = Compute)
  *   - Apply `Vpu` and write `B x N` results via RMW to the result region (state 3 = Store)
  *   - Reports state 4 (`Refresh wait`) whenever a memory access waits for `mem.ready`.
  */
class TileFsm(val p: Params = Params.R1) extends Module {
  private val n          = p.arraySize
  private val vecBits    = math.max(1, log2Ceil(p.maxBatch))
  private val rowsPerBlk = (n * n) / p.bankRowBytes

  val io = IO(new Bundle {
    // Command handshake from Tile command dispatcher
    val start   = Input(Bool())
    val desc    = Input(new GemDesc)
    val busy    = Output(Bool())
    val done    = Output(Bool())
    val ovfOut  = Output(Bool())
    val cycles  = Output(UInt(32.W))

    // Reported FSM state code (Table 4.3)
    val fsmState = Output(UInt(4.W))

    // Single-step debug controls (TILE_CFG)
    val stepMode = Input(Bool())
    val stepGo   = Input(Bool())

    // Tile memory port (bank-selected)
    val memBank = Output(UInt(1.W))
    val mem     = Flipped(new BankPortIO(p))
  })

  val array  = Module(new SystolicArray(p))
  val loader = Module(new BlockLoader(p))
  val vpu    = Module(new Vpu(p))

  val sIdle :: sStepWait :: sLoad :: sActRead :: sActLaunch :: sDrain :: sStoreRead :: sStoreWrite :: sDone :: Nil =
    Enum(9)
  val state = RegInit(sIdle)

  // Latched command descriptor
  val descReg = Reg(new GemDesc)
  val jb      = RegInit(0.U(5.W))
  val kb      = RegInit(0.U(6.W))
  val vecIdx  = RegInit(0.U(5.W))
  val elemIdx = RegInit(0.U(4.W)) // sub-element index within N results during Store
  val cycCnt  = RegInit(0.U(32.W))
  val lastCyc = RegInit(0.U(32.W))
  val ovfLat  = RegInit(false.B)

  // Latched activation byte offset inside 64-bit row for current vector
  val actByteOff = RegInit(0.U(3.W))
  // Latched result byte address for current Store RMW
  val storeRowAddr = RegInit(0.U(p.rowAddrWidth.W))
  val storeByteOff = RegInit(0.U(3.W))
  val storeVal     = RegInit(0.S(32.W))

  // Derived K and J in elements (N is power of 2, so multiply is a shift)
  val kElems = descReg.kBlocks << p.log2N
  val jElems = descReg.jBlocks << p.log2N

  // Default connections
  io.memBank   := descReg.bank
  io.mem.req   := false.B
  io.mem.we    := false.B
  io.mem.addr  := 0.U
  io.mem.wdata := 0.U

  loader.io.start    := false.B
  loader.io.baseRow  := 0.U
  loader.io.memRdata := io.mem.rdata
  loader.io.memReady := io.mem.ready

  array.io.wIn      := loader.io.weights
  array.io.wLoad    := loader.io.wLoad
  array.io.aValid   := false.B
  array.io.aVecIdx  := vecIdx(vecBits - 1, 0)
  array.io.accClear := false.B
  for (i <- 0 until n) {
    array.io.aIn(i) := 0.S
  }

  // VPU feeds from the currently selected vector's N accumulators
  vpu.io.shift := descReg.shift
  vpu.io.relu  := descReg.relu
  vpu.io.sat   := descReg.sat
  for (j <- 0 until n) {
    vpu.io.in(j) := array.io.accOut(vecIdx(vecBits - 1, 0))(j)
  }

  io.busy   := (state =/= sIdle)
  io.done   := (state === sDone)
  io.ovfOut := ovfLat
  io.cycles := lastCyc

  // Cycle counter runs for the full GEM command
  when(state =/= sIdle && state =/= sDone) {
    cycCnt := cycCnt + 1.U
  }

  // Detect whether we are currently stalled waiting on memory (refresh)
  val memWaiting = io.mem.req && !io.mem.ready

  // Map internal state to normative Table 4.3 state code
  io.fsmState := PktConst.FSM_IDLE.U
  switch(state) {
    is(sIdle)       { io.fsmState := PktConst.FSM_IDLE.U }
    is(sStepWait)   { io.fsmState := PktConst.FSM_LOAD.U }
    is(sLoad)       { io.fsmState := Mux(memWaiting, PktConst.FSM_REFRESH.U, PktConst.FSM_LOAD.U) }
    is(sActRead)    { io.fsmState := Mux(memWaiting, PktConst.FSM_REFRESH.U, PktConst.FSM_COMPUTE.U) }
    is(sActLaunch)  { io.fsmState := Mux(memWaiting, PktConst.FSM_REFRESH.U, PktConst.FSM_COMPUTE.U) }
    is(sDrain)      { io.fsmState := PktConst.FSM_COMPUTE.U }
    is(sStoreRead)  { io.fsmState := Mux(memWaiting, PktConst.FSM_REFRESH.U, PktConst.FSM_STORE.U) }
    is(sStoreWrite) { io.fsmState := Mux(memWaiting, PktConst.FSM_REFRESH.U, PktConst.FSM_STORE.U) }
    is(sDone)       { io.fsmState := PktConst.FSM_IDLE.U }
  }

  // Weight block base row: weightBlockIdx = jb * kBlocks + kb (§5.2.1)
  val weightBlockIdx = (jb * descReg.kBlocks) + kb
  val weightBaseRow  = (weightBlockIdx * rowsPerBlk.U)(p.rowAddrWidth - 1, 0)

  // Activation byte address for (vecIdx, kb): 0x100 + vecIdx * K + kb * N
  val actByteAddr = PktConst.ACT_BASE_BYTE.U(9.W) + (vecIdx * kElems)(8, 0) + (kb << p.log2N)
  val actRowAddr  = actByteAddr(8, 3)

  // Result byte address for (vecIdx, jb, elemIdx):
  // 0x180 + resOffset + (vecIdx * J + jb * N + elemIdx) * (sat ? 1 : 4)
  val resElemLinear = (vecIdx * jElems) + (jb << p.log2N) + elemIdx
  val resByteOffInReg = descReg.resOffset + Mux(descReg.sat, resElemLinear, resElemLinear << 2)
  val resByteAddr     = PktConst.RES_BASE_BYTE.U(9.W) + resByteOffInReg(8, 0)

  switch(state) {
    is(sIdle) {
      when(io.start) {
        descReg           := io.desc
        jb                := 0.U
        kb                := 0.U
        vecIdx            := 0.U
        elemIdx           := 0.U
        cycCnt            := 1.U
        ovfLat            := false.B
        array.io.accClear := true.B
        state             := Mux(io.stepMode, sStepWait, sLoad)
      }
    }

    is(sStepWait) {
      when(!io.stepMode || io.stepGo) {
        state := sLoad
      }
    }

    is(sLoad) {
      // Connect BlockLoader to tile memory port
      io.mem.req  := loader.io.memReadEn
      io.mem.we   := false.B
      io.mem.addr := loader.io.memAddr
      when(!loader.io.busy && !loader.io.done) {
        loader.io.start   := true.B
        loader.io.baseRow := weightBaseRow
      }
      when(loader.io.done) {
        vecIdx := 0.U
        state  := sActRead
      }
    }

    is(sActRead) {
      // Issue read for vector 0's contraction block (1 row, 1-cycle latency)
      io.mem.req  := true.B
      io.mem.we   := false.B
      io.mem.addr := actRowAddr
      when(io.mem.ready) {
        actByteOff := actByteAddr(2, 0)
        state      := sActLaunch
      }
    }

    is(sActLaunch) {
      // Extract N signed bytes from returning io.mem.rdata and launch vector `vecIdx`
      for (i <- 0 until n) {
        val bytePos = actByteOff + i.U
        val byteVal = (io.mem.rdata >> (bytePos << 3))(7, 0).asSInt
        array.io.aIn(i) := byteVal
      }
      array.io.aValid  := true.B
      array.io.aVecIdx := vecIdx(vecBits - 1, 0)

      val lastVec = (vecIdx === descReg.bMinus1)
      when(lastVec) {
        state := sDrain
      }.otherwise {
        // Prefetch next vector (vecIdx + 1) in parallel with launching vecIdx!
        val nextVec     = vecIdx + 1.U
        val nextByteAdr = PktConst.ACT_BASE_BYTE.U(9.W) + (nextVec * kElems)(8, 0) + (kb << p.log2N)
        io.mem.req  := true.B
        io.mem.we   := false.B
        io.mem.addr := nextByteAdr(8, 3)
        when(io.mem.ready) {
          vecIdx     := nextVec
          actByteOff := nextByteAdr(2, 0)
        }.otherwise {
          // If memory stalled for refresh during prefetch, pause launch on next cycle
          // by retrying the prefetch in sActRead after current vector launched.
          vecIdx := nextVec
          state  := sActRead
        }
      }
    }

    is(sDrain) {
      when(!array.io.busy) {
        when(kb === (descReg.kBlocks - 1.U)) {
          // Output block jb complete -> apply VPU and store B x N results
          vecIdx  := 0.U
          elemIdx := 0.U
          state   := sStoreRead
        }.otherwise {
          kb    := kb + 1.U
          state := Mux(io.stepMode, sStepWait, sLoad)
        }
      }
    }

    is(sStoreRead) {
      // Read-modify-write target result row for (vecIdx, jb, elemIdx)
      io.mem.req  := true.B
      io.mem.we   := false.B
      io.mem.addr := resByteAddr(8, 3)
      when(io.mem.ready) {
        storeRowAddr := resByteAddr(8, 3)
        storeByteOff := resByteAddr(2, 0)
        storeVal     := vpu.io.out(elemIdx(p.log2N - 1, 0))
        state        := sStoreWrite
      }
    }

    is(sStoreWrite) {
      // Splice 1 byte (sat=1) or 4 bytes (sat=0) into the 64-bit row and write back
      val origBytes = Wire(Vec(p.bankRowBytes, UInt(8.W)))
      val newBytes  = Wire(Vec(p.bankRowBytes, UInt(8.W)))
      for (b <- 0 until p.bankRowBytes) {
        origBytes(b) := io.mem.rdata(b * 8 + 7, b * 8)
        newBytes(b)  := origBytes(b)
      }
      when(descReg.sat) {
        for (b <- 0 until p.bankRowBytes) {
          when(storeByteOff === b.U) {
            newBytes(b) := storeVal(7, 0)
          }
        }
      }.otherwise {
        // 4-byte little-endian INT32 write (aligned to 4 bytes: offset 0 or 4)
        for (b <- 0 until 4) {
          when(storeByteOff(2) === 0.U) {
            newBytes(b) := storeVal(b * 8 + 7, b * 8)
          }.otherwise {
            newBytes(b + 4) := storeVal(b * 8 + 7, b * 8)
          }
        }
      }

      io.mem.req   := true.B
      io.mem.we    := true.B
      io.mem.addr  := storeRowAddr
      io.mem.wdata := newBytes.asUInt

      when(io.mem.ready) {
        val lastElem = (elemIdx === (n - 1).U)
        val lastVec  = (vecIdx === descReg.bMinus1)
        when(lastElem && lastVec) {
          when(array.io.ovfSticky) {
            ovfLat := true.B
          }
          when(jb === (descReg.jBlocks - 1.U)) {
            lastCyc := cycCnt
            state   := sDone
          }.otherwise {
            jb                := jb + 1.U
            kb                := 0.U
            array.io.accClear := true.B
            state             := Mux(io.stepMode, sStepWait, sLoad)
          }
        }.elsewhen(lastElem) {
          elemIdx := 0.U
          vecIdx  := vecIdx + 1.U
          state   := sStoreRead
        }.otherwise {
          elemIdx := elemIdx + 1.U
          state   := sStoreRead
        }
      }
    }

    is(sDone) {
      state := sIdle
    }
  }
}
