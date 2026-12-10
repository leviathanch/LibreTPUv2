#!/usr/bin/env python3
"""LibreTPU v1.0 host library: INT8 quantization, §5.2.1 weight packing,
packet encoding (Chapters 6 & 7), and bit-exact golden reference math.
"""

from __future__ import annotations

import math
from typing import List, Sequence, Tuple

# Packet types (Table 6.1)
TYPE_CMD = 0
TYPE_REGW = 1
TYPE_REGR = 2
TYPE_ACK = 3
TYPE_DATA = 4
TYPE_STATUS = 5

# Endpoints (§6.1.1)
EP_TILE_CMD = 0
EP_TILE_REG = 1
EP_NODE_REG = 2

# Tile command opcodes (Table 7.2)
OP_WWR = 0
OP_GIN = 1
OP_GEM = 2
OP_RD = 3
OP_TST = 4

ACT_BASE_BYTE = 0x100
RES_BASE_BYTE = 0x180


def clamp_int8(v: int) -> int:
    return max(-128, min(127, v))


def clamp_int32(v: int) -> int:
    return max(-(1 << 31), min((1 << 31) - 1, v))


def quantize_int8_2d(mat: Sequence[Sequence[float]]) -> Tuple[List[List[int]], float]:
    """Symmetric per-tensor INT8 quantization without requiring NumPy."""
    max_abs = max((abs(x) for row in mat for x in row), default=0.0)
    scale = max(max_abs / 127.0, 1e-8)
    q = [[clamp_int8(int(round(x / scale))) for x in row] for row in mat]
    return q, scale


def choose_shift(s_x: float, s_w: float, s_y: float) -> int:
    """Choose VPU arithmetic right shift (0..15) so (acc >> shift) fits INT8."""
    ratio = (s_x * s_w) / max(s_y, 1e-8)
    shift = int(round(-math.log2(max(ratio, 1e-6))))
    return max(0, min(15, shift))


def pack_weight_shard(W_shard: Sequence[Sequence[int]], N: int = 4) -> bytes:
    """Pack a (K, J) INT8 weight shard in §5.2.1 order:
    output blocks left-to-right (jb), contraction blocks first-to-last (kb),
    row-major N x N inside each block.
    """
    K = len(W_shard)
    J = len(W_shard[0])
    assert K % 8 == 0 and 8 <= K <= 128, f"Invalid K={K}"
    assert J % N == 0 and N <= J <= 64, f"Invalid J={J}"
    assert K * J <= 256, f"K*J={K*J} exceeds 256-weight bank limit"

    out = bytearray()
    for jb in range(J // N):
        for kb in range(K // N):
            for r in range(N):
                for c in range(N):
                    out.append(W_shard[kb * N + r][jb * N + c] & 0xFF)
    return bytes(out)


def vpu_apply(acc: int, shift: int, relu: bool, sat: bool) -> int:
    """Bit-exact golden reference for Table 3.1 (shift -> ReLU -> sat)."""
    shifted = acc >> shift  # Python >> on int is arithmetic right shift (toward -inf)
    rect = 0 if (relu and shifted < 0) else shifted
    return clamp_int8(rect) if sat else clamp_int32(rect)


def matmul_shard_golden(
    X_q: Sequence[Sequence[int]],
    W_q: Sequence[Sequence[int]],
    shift: int = 0,
    relu: bool = False,
    sat: bool = True,
) -> List[List[int]]:
    """Bit-exact golden reference for one (B, K) x (K, J) LibreTPU GEM shard."""
    B = len(X_q)
    K = len(W_q)
    J = len(W_q[0])
    out: List[List[int]] = []
    for v in range(B):
        row: List[int] = []
        for j in range(J):
            acc = 0
            for k in range(K):
                acc = clamp_int32(acc + X_q[v][k] * W_q[k][j])
            row.append(vpu_apply(acc, shift, relu, sat))
        out.append(row)
    return out


def mk_cmd_pkt(dist_x: int, seq: int, word1: int, extra_words: Sequence[int]) -> List[int]:
    addr = ((dist_x & 0xF) << 12) | EP_TILE_CMD
    length = 2 + len(extra_words)
    ctrl = (TYPE_CMD << 12) | ((seq & 0xF) << 8) | ((length & 0x1F) << 3)
    return [addr, ctrl, addr, word1 & 0xFFFF] + [w & 0xFFFF for w in extra_words]


def mk_gem_words(
    k_blocks: int,
    j_blocks: int,
    batch: int,
    bank: int = 0,
    shift: int = 0,
    relu: bool = False,
    sat: bool = True,
    res_offset: int = 0,
) -> Tuple[int, List[int]]:
    w1 = (OP_GEM << 12) | ((k_blocks & 0x3F) << 6) | ((j_blocks & 0x1F) << 1) | (bank & 1)
    w2 = (((batch - 1) & 0xF) << 12) | ((1 if sat else 0) << 5) | ((1 if relu else 0) << 4) | (shift & 0xF)
    w3 = res_offset & 0x3F
    return w1, [w2, w3]
