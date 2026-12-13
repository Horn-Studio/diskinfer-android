from __future__ import annotations

import ctypes
import ipaddress
import os
import socket
import struct
from dataclasses import dataclass
from pathlib import Path
from typing import Any

# PLE (per-layer token embedding) row sharding for the Windows cluster.
#
# The Qwen4 35B PLE table lives in its own PLE-only GGUF shard
# (per_layer_token_embd.weight, 160,003,584 rows x 72 bytes = 10.9 GB).  A
# cluster device only needs the rows it owns; the engine fetches the remaining
# rows from the other devices over the LAN (LLAMA_DISK_PLE_* environment).
#
# A slice is a sparse copy of the PLE GGUF: the original header is copied
# byte-for-byte (full tensor shape and split metadata stay intact), the file
# length equals the original size, but only the local row range is written.
# The engine reads local rows from `data_offset + row * row_bytes` and asks the
# owning peer for the others.

GGUF_TYPE_UINT32 = 4
GGUF_TYPE_INT32 = 5


@dataclass
class PleLayout:
    path: Path
    header_len: int      # bytes copied from the original file start (GGUF header)
    data_offset: int     # absolute offset of row 0 of the PLE tensor
    total_rows: int
    row_bytes: int
    total_size: int

    def rows_for(self, index: int, count: int) -> tuple[int, int]:
        """[start, end) rows owned by split `index` of `count`."""
        if count <= 1:
            return 0, self.total_rows
        per = (self.total_rows + count - 1) // count
        start = min(self.total_rows, per * index)
        end = min(self.total_rows, start + per)
        return start, end


def _read_u32(f) -> int:
    return struct.unpack("<I", f.read(4))[0]


def _read_u64(f) -> int:
    return struct.unpack("<Q", f.read(8))[0]


def _read_str(f) -> str:
    n = _read_u64(f)
    if n > 1 << 24:
        raise ValueError("bad GGUF string length")
    return f.read(n).decode("utf-8", "replace")


def _skip_value(f, typ: int) -> None:
    if typ in (0, 1, 7):
        f.seek(1, 1)
    elif typ in (2, 3):
        f.seek(2, 1)
    elif typ in (4, 5, 6):
        f.seek(4, 1)
    elif typ in (10, 11, 12):
        f.seek(8, 1)
    elif typ == 8:
        f.seek(_read_u64(f), 1)
    elif typ == 9:
        item = _read_u32(f)
        count = _read_u64(f)
        if count > 1 << 24:
            raise ValueError("bad GGUF array length")
        for _ in range(count):
            _skip_value(f, item)
    else:
        raise ValueError(f"unknown GGUF type {typ}")


def _align(v: int, a: int) -> int:
    return ((v + a - 1) // a) * a


def parse_ple(path: Path) -> PleLayout | None:
    """Parses a PLE-only GGUF and validates the tensor, returns None if not PLE."""
    path = Path(path)
    try:
        with path.open("rb") as f:
            if f.read(4) != b"GGUF":
                return None
            version = _read_u32(f)
            if version not in (2, 3):
                return None
            n_tensors = _read_u64(f)
            n_kv = _read_u64(f)
            if not (1 <= n_tensors <= 1_000_000) or n_kv > 100_000:
                return None
            alignment = 32
            for _ in range(n_kv):
                key = _read_str(f)
                typ = _read_u32(f)
                if key == "general.alignment" and typ in (GGUF_TYPE_UINT32, GGUF_TYPE_INT32):
                    alignment = _read_u32(f)
                else:
                    _skip_value(f, typ)
            alignment = max(1, min(int(alignment), 1 << 20))
            ple_offset = -1
            ple_rows = -1
            for _ in range(n_tensors):
                name = _read_str(f)
                n_dims = _read_u32(f)
                dims = [_read_u64(f) for _ in range(n_dims)]
                _read_u32(f)  # ggml type
                off = _read_u64(f)
                if name == "per_layer_token_embd.weight":
                    ple_offset = int(off)
                    ple_rows = int(dims[1]) if len(dims) > 1 else -1
            header_end = f.tell()
            data_start = _align(header_end, alignment)
            total_size = path.stat().st_size
            if ple_offset < 0 or ple_rows <= 0:
                return None
            data_offset = data_start + ple_offset
            data_bytes = total_size - data_offset
            if data_bytes <= 0 or data_bytes % ple_rows != 0:
                return None
            return PleLayout(
                path=path,
                header_len=data_start,
                data_offset=data_offset,
                total_rows=ple_rows,
                row_bytes=data_bytes // ple_rows,
                total_size=total_size,
            )
    except Exception:
        return None


def _set_sparse(path: Path) -> None:
    """Best effort FSCTL_SET_SPARSE so the slice file does not allocate holes."""
    if os.name != "nt":
        return
    try:
        FSCTL_SET_SPARSE = 0x000900C4
        GENERIC_WRITE = 0x40000000
        OPEN_EXISTING = 3
        kernel32 = ctypes.windll.kernel32  # type: ignore[attr-defined]
        handle = kernel32.CreateFileW(
            str(path), GENERIC_WRITE, 0, None, OPEN_EXISTING, 0, None
        )
        if handle in (None, -1, 0xFFFFFFFFFFFFFFFF):
            return
        try:
            returned = ctypes.c_ulong(0)
            kernel32.DeviceIoControl(
                handle, FSCTL_SET_SPARSE, None, 0, None, 0,
                ctypes.byref(returned), None,
            )
        finally:
            kernel32.CloseHandle(handle)
    except Exception:
        pass


def create_slice(source: Path, layout: PleLayout, target: Path, start_row: int, end_row: int) -> Path:
    """Creates a sparse PLE slice holding [start_row, end_row) materialised."""
    source = Path(source)
    target = Path(target)
    start_row = max(0, min(int(start_row), layout.total_rows))
    end_row = max(start_row, min(int(end_row), layout.total_rows))
    target.parent.mkdir(parents=True, exist_ok=True)
    with source.open("rb") as src, target.open("wb+") as dst:
        dst.truncate(layout.total_size)
        src.seek(0)
        dst.seek(0)
        dst.write(src.read(layout.header_len))
    _set_sparse(target)
    row_off = layout.data_offset + start_row * layout.row_bytes
    left = (end_row - start_row) * layout.row_bytes
    with source.open("rb") as src, target.open("r+b") as dst:
        src.seek(row_off)
        dst.seek(row_off)
        while left > 0:
            chunk = src.read(min(1 << 20, left))
            if not chunk:
                raise RuntimeError("PLE source file ended unexpectedly")
            dst.write(chunk)
            left -= len(chunk)
    return target


def find_ple_file(model: dict[str, Any]) -> Path | None:
    """Finds the separate PLE shard for a selected model (first-shard path)."""
    raw = str(model.get("path") or "")
    if not raw:
        return None
    path = Path(raw)
    layout = parse_ple(path)
    if layout is not None:
        return path
    # split GGUF: look for a PLE-only sibling such as ...-00002-of-00002.gguf
    parent = path.parent
    name = path.name
    if parent.is_dir():
        for candidate in sorted(parent.glob("*.gguf")):
            if candidate.name == name:
                continue
            low = candidate.name.lower()
            if "ple" not in low and "-00002-of-" not in low:
                continue
            if parse_ple(candidate) is not None:
                return candidate
        for candidate in sorted(parent.glob("*.gguf")):
            if candidate.name == name:
                continue
            if parse_ple(candidate) is not None:
                return candidate
    return None


def local_ipv4() -> str:
    """Best-effort LAN IPv4 address of this machine."""
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            ip = s.getsockname()[0]
            if ip and not ip.startswith("127."):
                return ip
    except Exception:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = str(info[4][0])
            if not ip.startswith("127."):
                return ip
    except Exception:
        pass
    return "127.0.0.1"


def ple_env(
    index: int,
    count: int,
    serve_port: int,
    servers: list[str],
    slice_path: Path | None,
) -> dict[str, str]:
    """Environment shared by master and worker engines for PLE row sharding."""
    env = {
        "LLAMA_DISK_PLE_SPLIT": f"{index}/{count}",
        "LLAMA_DISK_PLE_SERVE": str(serve_port),
        "LLAMA_DISK_PLE_SERVERS": ",".join(servers),
        "LLAMA_MODEL_EXPLICIT_SPLITS": "1",
    }
    if slice_path is not None:
        env["LLAMA_DISK_EXTRA_SHARDS"] = str(slice_path)
    return env


def slice_plan(layout: PleLayout, start_row: int, end_row: int):
    """Returns (header bytes, data_start, ranges) for ClusterManager._send_shard."""
    from .shards import ShardRange
    with layout.path.open("rb") as f:
        header = f.read(layout.header_len)
    tensor_offset = layout.data_offset - layout.header_len
    count = max(0, end_row - start_row)
    ranges = [ShardRange(tensor_offset + start_row * layout.row_bytes, count * layout.row_bytes)]
    return header, layout.header_len, ranges
