from __future__ import annotations

import struct
from dataclasses import dataclass
from pathlib import Path
from typing import BinaryIO


TYPE_UINT8 = 0
TYPE_INT8 = 1
TYPE_UINT16 = 2
TYPE_INT16 = 3
TYPE_UINT32 = 4
TYPE_INT32 = 5
TYPE_FLOAT32 = 6
TYPE_BOOL = 7
TYPE_STRING = 8
TYPE_ARRAY = 9
TYPE_UINT64 = 10
TYPE_INT64 = 11
TYPE_FLOAT64 = 12


@dataclass
class ShardRange:
    offset: int
    length: int


@dataclass
class ShardPlan:
    total_size: int
    header: bytes
    data_start: int
    ranges: list[ShardRange]


def _u32(f: BinaryIO) -> int:
    return struct.unpack("<I", f.read(4))[0]


def _u64(f: BinaryIO) -> int:
    return struct.unpack("<Q", f.read(8))[0]


def _string(f: BinaryIO) -> str:
    n = _u64(f)
    if n > 1 << 20:
        raise ValueError("bad string length")
    return f.read(n).decode("utf-8", "replace")


def _skip(f: BinaryIO, typ: int) -> None:
    if typ in (TYPE_UINT8, TYPE_INT8, TYPE_BOOL):
        f.seek(1, 1)
    elif typ in (TYPE_UINT16, TYPE_INT16):
        f.seek(2, 1)
    elif typ in (TYPE_UINT32, TYPE_INT32, TYPE_FLOAT32):
        f.seek(4, 1)
    elif typ in (TYPE_UINT64, TYPE_INT64, TYPE_FLOAT64):
        f.seek(8, 1)
    elif typ == TYPE_STRING:
        n = _u64(f)
        if n > 1 << 26:
            raise ValueError("bad string length")
        f.seek(n, 1)
    elif typ == TYPE_ARRAY:
        item = _u32(f)
        count = _u64(f)
        if count > 1 << 24:
            raise ValueError("bad array length")
        for _ in range(count):
            _skip(f, item)
    else:
        raise ValueError(f"unknown gguf type {typ}")


def _align(v: int, a: int) -> int:
    return ((v + a - 1) // a) * a


def plan_prefix(path: Path, split_layer: int) -> ShardPlan:
    """Mirror Android GgufShards.planPrefix for the Windows sender."""
    with path.open("rb") as f:
        if f.read(4) != b"GGUF":
            raise ValueError("not a GGUF file")
        version = _u32(f)
        if version not in (2, 3):
            raise ValueError(f"unsupported GGUF version {version}")
        n_tensors = _u64(f)
        n_kv = _u64(f)
        if not (1 <= n_tensors <= 1_000_000) or n_kv > 100_000:
            raise ValueError("bad GGUF header counts")
        alignment = 32
        for _ in range(n_kv):
            key = _string(f)
            typ = _u32(f)
            if key == "general.alignment" and typ in (TYPE_UINT32, TYPE_INT32):
                alignment = _u32(f)
            else:
                _skip(f, typ)
        alignment = max(1, min(alignment, 1 << 20))
        tensors: list[tuple[str, int]] = []
        for _ in range(n_tensors):
            name = _string(f)
            n_dims = _u32(f)
            for _ in range(n_dims):
                _u64(f)
            _u32(f)  # ggml type
            off = _u64(f)
            tensors.append((name, off))
        header_end = f.tell()
        data_start = _align(header_end, alignment)
        f.seek(0)
        header = f.read(data_start)
        total = path.stat().st_size - data_start
    tensors.sort(key=lambda x: x[1])

    def include(name: str) -> bool:
        if name == "token_embd.weight" or name.startswith("token_embd."):
            return True
        import re
        m = re.search(r"(?:^|\.)blk\.(\d+)\.(.*)$", name)
        if not m:
            return False
        try:
            layer = int(m.group(1))
        except ValueError:
            return False
        return layer <= split_layer

    selected = [include(name) for name, _ in tensors]
    ranges: list[ShardRange] = []
    i = 0
    while i < len(tensors):
        if not selected[i]:
            i += 1
            continue
        start = tensors[i][1]
        end = tensors[i + 1][1] if i + 1 < len(tensors) else total
        if end <= start:
            end = start
        j = i
        while j + 1 < len(tensors) and selected[j + 1] and tensors[j + 1][1] <= end:
            j += 1
            end = tensors[j + 1][1] if j + 1 < len(tensors) else total
        ranges.append(ShardRange(start, max(0, end - start)))
        i = j + 1
    return ShardPlan(path.stat().st_size, header, data_start, ranges)
