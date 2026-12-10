# FPGA Emulation & Multi-Node Inference Guide (Profile F1)

Running full transformer inference (TinyLlama, SmolLM-135M, or Gemma-3-270M) in Verilator is too slow for interactive testing. **Profile F1** maps a LibreTPU node onto a **Sipeed Tang Nano 20K (Gowin GW2AR-18)** FPGA, using its **on-package 8 MB 32-bit SDR SDRAM** to replicate LibreTPU's per-core refresh-managed DRAM architecture at 50–80 MHz, and chains multiple boards together into a live systolic mesh.

---

## 1. Why Tang Nano 20K (Profile F1)?

| Property | Profile R1 (IHP SG13G2 ASIC) | Profile F1 (Tang Nano 20K FPGA) |
|---|---|---|
| Systolic array (`N`) | $4\times 4$ (16 PEs, 0.8 GMAC/s @ 50 MHz) | $8\times 8$ (64 PEs, 3.2 GMAC/s @ 50 MHz) |
| Per-node DRAM | 1 KB eDRAM (2 × 512 B banks) | **8 MB** on-package 32-bit SDR SDRAM |
| Refresh semantics | LibrePDK 2T1C eDRAM (`ref_req` / `ref_busy`) | Genuine SDRAM `AUTO_REFRESH` via `SdramMemoryAdapter` |
| Link beat width | 8-bit (2 beats/flit, 22 pins/port) | **4-bit nibble** (4 beats/flit, 14 pins/port) |
| Paging (`MEM_PAGE`) | `memPageBits = 0` (reads 0) | `memPageBits = 14` (16,384 × 512 B pages = 8 MB) |
| Packet & Command ISA | LibreTPU v1.0 (identical) | LibreTPU v1.0 (identical) |

Because the GW2AR-18 integrates its 64 Mbit SDRAM **inside the QFN88 package**, zero external header pins are consumed by memory—leaving the board's 40 header pins free for inter-node mesh links.

---

## 2. Emitting Profile F1 SystemVerilog

Generate the standalone synthesizable SystemVerilog for `TangNano20kTop` (`src/main/scala/libretpu/fpga/TangNano20kTop.scala`):

```bash
sbt "runMain libretpu.EmitFpgaVerilog"
```

This writes `TangNano20kTop.sv` and its submodules (`Chip`, `Tile`, `SystolicArray`, `Router`, `LinkPort`, `SdramMemoryAdapter`, etc.) into `generated/fpga/`.

### Board-Level Tristate Shim (`IO_sdram_dq`)

`SdramMemoryAdapter` keeps the RTL pure synthesizable Verilog by splitting the bidirectional SDRAM data bus into `io_sdram_dqIn`, `io_sdram_dqOut`, and `io_sdram_dqOe`. Your board-level top file binds the Gowin package pins with a single tristate assignment:

```systemverilog
assign IO_sdram_dq = sdram_dqOe ? sdram_dqOut : 32'bz;
assign sdram_dqIn  = IO_sdram_dq;
assign O_sdram_clk = ~clk_50m; // 180-degree phase-shifted SDRAM clock
```

---

## 3. Building the Bitstream

You can synthesize and place-and-route `generated/fpga/*.sv` with either the **open-source Gowin flow** (Yosys + `nextpnr-himbaechel` + Apicula) or **Gowin EDA**:

### Option A — Open-Source Flow (Yosys + nextpnr-himbaechel + Apicula)

```bash
# 1. Synthesize for Gowin GW2AR-18
yosys -p "read_verilog -sv board/tang_nano_20k_wrap.sv generated/fpga/*.sv; \
          synth_gowin -top tang_nano_20k_wrap -json build/f1.json"

# 2. Place and route (with Tang Nano 20K pin constraints)
nextpnr-himbaechel --json build/f1.json \
  --write build/f1_pnr.json \
  --device GW2AR-LV18QN88C8/I7 \
  --vopt family=GW2A-18C \
  --vopt cst=board/tang_nano_20k.cst

# 3. Pack bitstream and flash via openFPGALoader
gowin_pack -d GW2A-18C -o build/f1.fs build/f1_pnr.json
openFPGALoader -b tangnano20k build/f1.fs
```

### Option B — Gowin EDA

1. Create a new project targeting `GW2AR-LV18QN88C8/I7` (C8/I7 speed grade).
2. Add `generated/fpga/*.sv`, your board wrapper (`IO_sdram_dq` tristate + 27 MHz $\to$ 50 MHz rPLL), and the Tang Nano 20K `.cst` pin constraint file.
3. Run Synthesis, Place & Route, and program with `openFPGALoader -b tangnano20k` or Gowin Programmer.

---

## 4. Wiring Multiple FPGAs into a Chain / Mesh

In Profile F1 (`linkBeatWidth = 4`), each unidirectional link requires **7 pins** (`clk`, `d[3:0]`, `en`, `stop`), so a full **bidirectional port** takes **14 pins**:

| Port | Direction | Pins | Signals |
|---|---|---|---|
| **HOST** (Node 0 only) | RX + TX | 14 | `HCLK`, `HD[3:0]`, `HEN`, `HSTOP` + `HTCLK`, `HTD[3:0]`, `HTEN`, `HTSTOP` |
| **WEST** (Node $i \ge 1$) | RX + TX | 14 | `WCLK`, `WD[3:0]`, `WEN`, `WSTOP` + `WTCLK`, `WTD[3:0]`, `WTEN`, `WTSTOP` |
| **EAST** (all nodes except tail) | RX + TX | 14 | `ECLK`, `ED[3:0]`, `EEN`, `ESTOP` + `ETCLK`, `ETD[3:0]`, `ETEN`, `ETSTOP` |
| Control & Debug | — | 5 | `RSTN` (1), `DBG[3:0]` (4 onboard LEDs) |

**Chaining Node $i$ to Node $i+1$:**
- Connect Node $i$'s **EAST TX** (`ETCLK`, `ETD[3:0]`, `ETEN`) $\to$ Node $i+1$'s **WEST RX** (`WCLK`, `WD[3:0]`, `WEN`), and Node $i+1$'s `WSTOP` $\to$ Node $i$'s `ETSTOP`.
- Connect Node $i+1$'s **WEST TX** (`WTCLK`, `WTD[3:0]`, `WTEN`) $\to$ Node $i$'s **EAST RX** (`ECLK`, `ED[3:0]`, `EEN`), and Node $i$'s `ESTOP` $\to$ Node $i+1$'s `WTSTOP`.
- Share a common `GND` and `RSTN` line across the chain (keep ribbon cables short, $\le 10\text{ cm}$, at 50 MHz, or lower the host link clock to 10–25 MHz for longer jumper wires).

On a single-board host bridge (e.g., an RP2040 PIO state machine, FT232H, or a Raspberry Pi GPIO header), drive Node 0's **HOST** port with the exact 4-bit nibble link protocol verified in `LinkPortSpec` and `ChipSpec`.

---

## 5. Bring-Up & Running Test Inference

Follow the Specification §9.4 bring-up sequence from the host controller:

1. **Link loopback**: write `NODE_LOOPBACK = 1` (`EP 2`, `0x20`, `NOACK=1`) on Node 0 and verify packets echo verbatim.
2. **Chain enumeration**: send `REGR CHIP_ID` (`EP 2`, `0x00`) to `DIST_X = 0, 1, 2, ...` until no response arrives. Each Tang Nano 20K node returns `0x00021031` (`implId=2`, `v1.0`, `log2(8)=3`, `k=1`).
3. **Configure refresh**: write `CLK_PERIOD_NS` (`0x18`, e.g., `20` for 50 MHz) and `T_RET_NS` (`0x14`, e.g., `64000000` for 64 ms SDR SDRAM retention).
4. **Retention decay check (§5.5)**: clear `REFRESH_CTRL.REF_EN`, write a pattern with `WWR`, wait beyond SDRAM retention, and read back with `RD` to confirm real DRAM decay—then re-enable `REF_EN = 1`.
5. **Load model shards & run inference**:
   - Select the target 512 B SDRAM page via `MEM_PAGE` (`EP 1`, `0x14`), write weight shards across nodes with `WWR`, stream activations with `GIN`, launch `GEM`, and read back results with `RD`.
   - With **8 MB/node**, a 16-node Tang Nano 20K chain holds **128 MB** of `INT8` weights—enough to keep an entire tiny LLM (such as SmolLM-135M) resident in per-node DRAM with zero host weight reloading.
