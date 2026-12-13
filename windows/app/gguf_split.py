"""Safe single-file GGUF -> llama.cpp split-GGUF writer.

This module is used by the Windows "远程连接" (remote connection) page so a
single large GGUF file can be repacked into the split layout understood by the
llama.cpp / diskinfer loader:

  * every output part keeps the original metadata table (arch, tokenizer, ...),
  * every part gets ``split.no`` (u16), ``split.count`` (u16) and
    ``split.tensors.count`` (i32), written exactly like ``tools/gguf-split``,
  * tensors are never modified: each tensor blob is copied as-is and only its
    offset inside the part is recomputed with the source alignment,
  * the source file is never touched; output goes to a new/empty directory.

The writer stays memory constant (8 MiB copy buffer, no full-file reads) and
re-reads every produced part to verify layout plus sampled tensor data before
reporting success.  On any failure the partially written files are deleted.
"""

from __future__ import annotations

import os
import re
import struct
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

GGUF_MAGIC = b"GGUF"
GGUF_VERSION_MIN = 2
GGUF_VERSION_MAX = 3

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

_SCALAR_SIZE = {
    TYPE_UINT8: 1, TYPE_INT8: 1, TYPE_UINT16: 2, TYPE_INT16: 2,
    TYPE_UINT32: 4, TYPE_INT32: 4, TYPE_FLOAT32: 4, TYPE_BOOL: 1,
    TYPE_UINT64: 8, TYPE_INT64: 8, TYPE_FLOAT64: 8,
}

KEY_ARCH = "general.architecture"
KEY_ALIGNMENT = "general.alignment"
KEY_SPLIT_NO = "split.no"
KEY_SPLIT_COUNT = "split.count"
KEY_SPLIT_TENSORS = "split.tensors.count"
_SPLIT_KEYS = {KEY_SPLIT_NO, KEY_SPLIT_COUNT, KEY_SPLIT_TENSORS}

MAX_HEADER_BYTES = 256 * 1024 * 1024
MAX_STRING_BYTES = 64 * 1024 * 1024
MAX_KV = 1_000_000
MAX_TENSORS = 4_000_000
MAX_DIMS = 4
MAX_SHARDS = 999
_COPY_CHUNK = 8 * 1024 * 1024
_VERIFY_SAMPLE = 64 * 1024


class GgufError(ValueError):
    """Raised when a file is not a GGUF file we can safely split."""


# --------------------------------------------------------------------------- io
if hasattr(os, "pread"):
    def _pread(fd: int, size: int, offset: int) -> bytes:
        return os.pread(fd, size, offset)
else:  # Windows (Python 3.13 still does not expose os.pread)
    def _pread(fd: int, size: int, offset: int) -> bytes:
        # Every caller owns its own file descriptor, so lseek+read is safe even
        # with concurrent readers.
        os.lseek(fd, offset, os.SEEK_SET)
        return os.read(fd, size)


def _align(value: int, alignment: int) -> int:
    return ((value + alignment - 1) // alignment) * alignment


class _Reader:
    def __init__(self, f, size: int) -> None:
        self.f = f
        self.size = size

    def tell(self) -> int:
        return self.f.tell()

    def read_exact(self, n: int) -> bytes:
        data = self.f.read(n)
        if data is None or len(data) != n:
            raise GgufError("GGUF 文件被截断")
        return data

    def u8(self) -> int:
        return self.read_exact(1)[0]

    def u16(self) -> int:
        return struct.unpack("<H", self.read_exact(2))[0]

    def u32(self) -> int:
        return struct.unpack("<I", self.read_exact(4))[0]

    def i32(self) -> int:
        return struct.unpack("<i", self.read_exact(4))[0]

    def u64(self) -> int:
        return struct.unpack("<Q", self.read_exact(8))[0]

    def string(self) -> str:
        n = self.u64()
        if n > MAX_STRING_BYTES:
            raise GgufError("GGUF 字符串长度异常")
        return self.read_exact(n).decode("utf-8", "replace")

    def skip(self, typ: int, depth: int = 0) -> None:
        if depth > 8:
            raise GgufError("GGUF 元数据嵌套过深")
        if typ in _SCALAR_SIZE:
            self._skip_bytes(_SCALAR_SIZE[typ])
            return
        if typ == TYPE_STRING:
            n = self.u64()
            if n > MAX_STRING_BYTES:
                raise GgufError("GGUF 字符串长度异常")
            self._skip_bytes(n)
            return
        if typ == TYPE_ARRAY:
            item = self.u32()
            count = self.u64()
            if count > 100_000_000:
                raise GgufError("GGUF 数组长度异常")
            if item in _SCALAR_SIZE:
                self._skip_bytes(_SCALAR_SIZE[item] * count)
            else:
                for _ in range(count):
                    self.skip(item, depth + 1)
            return
        raise GgufError(f"未知 GGUF 类型 {typ}")

    def _skip_bytes(self, n: int) -> None:
        if n < 0 or self.tell() + n > self.size:
            raise GgufError("GGUF 元数据越界")
        self.f.seek(n, os.SEEK_CUR)


@dataclass
class TensorInfo:
    name: str
    dims: tuple[int, ...]
    ggml_type: int
    offset: int          # byte offset relative to the data section
    padded: int = 0      # bytes occupied in the file (tensor + alignment padding)


@dataclass
class GgufInfo:
    path: Path
    file_size: int
    version: int
    alignment: int
    kv_raw: list[bytes]
    tensors: list[TensorInfo]
    data_offset: int
    arch: str
    split_no: int | None = None
    split_count: int | None = None
    split_tensors_count: int | None = None

    @property
    def data_size(self) -> int:
        return self.file_size - self.data_offset


def _read_small_int(r: _Reader, typ: int) -> int | None:
    if typ == TYPE_UINT16:
        return r.u16()
    if typ == TYPE_INT16:
        return struct.unpack("<h", r.read_exact(2))[0]
    if typ == TYPE_UINT32:
        return r.u32()
    if typ == TYPE_INT32:
        return r.i32()
    if typ == TYPE_UINT8:
        return r.u8()
    if typ == TYPE_INT8:
        return struct.unpack("<b", r.read_exact(1))[0]
    r.skip(typ)
    return None


def read_gguf(path: str | Path) -> GgufInfo:  # noqa: F811 - final implementation
    """Parse and validate the GGUF header/tensor table of ``path``."""
    path = Path(path)
    try:
        file_size = path.stat().st_size
    except OSError as exc:
        raise GgufError(f"文件不可读: {exc}") from exc
    if file_size < 32:
        raise GgufError("文件太小，不是有效的 GGUF")

    with path.open("rb") as f:
        r = _Reader(f, file_size)
        if r.read_exact(4) != GGUF_MAGIC:
            raise GgufError("不是 GGUF 文件（缺少 GGUF magic）")
        version = r.u32()
        if version < GGUF_VERSION_MIN or version > GGUF_VERSION_MAX:
            raise GgufError(f"不支持的 GGUF 版本 {version}")
        n_tensors = r.u64()
        n_kv = r.u64()
        if n_tensors > MAX_TENSORS:
            raise GgufError("GGUF 张量数量异常")
        if n_kv > MAX_KV:
            raise GgufError("GGUF 元数据数量异常")

        alignment = 32
        arch = ""
        split_no: int | None = None
        split_count: int | None = None
        split_tensors: int | None = None
        spans: list[tuple[int, int, str]] = []

        for _ in range(n_kv):
            start = r.tell()
            key = r.string()
            typ = r.u32()
            if key == KEY_ALIGNMENT:
                if typ != TYPE_UINT32:
                    raise GgufError("general.alignment 必须是 uint32")
                alignment = r.u32()
            elif key == KEY_ARCH:
                if typ != TYPE_STRING:
                    raise GgufError("general.architecture 必须是字符串")
                arch = r.string()
            elif key == KEY_SPLIT_NO:
                split_no = _read_small_int(r, typ)
            elif key == KEY_SPLIT_COUNT:
                split_count = _read_small_int(r, typ)
            elif key == KEY_SPLIT_TENSORS:
                split_tensors = _read_small_int(r, typ)
            else:
                r.skip(typ)
            end = r.tell()
            if end <= start or end > file_size:
                raise GgufError("GGUF 元数据越界")
            spans.append((start, end, key))

        tensors: list[TensorInfo] = []
        seen: set[str] = set()
        for _ in range(n_tensors):
            name = r.string()
            if not name or name in seen:
                raise GgufError("GGUF 张量名为空或重复")
            seen.add(name)
            n_dims = r.u32()
            if n_dims > MAX_DIMS:
                raise GgufError(f"张量 {name} 维度数量异常")
            dims = tuple(r.u64() for _ in range(n_dims))
            ggml_type = r.u32()
            offset = r.u64()
            if ggml_type > 255:
                raise GgufError(f"张量 {name} 类型异常")
            tensors.append(TensorInfo(name=name, dims=dims, ggml_type=ggml_type, offset=offset))

        header_end = r.tell()
        if header_end > MAX_HEADER_BYTES:
            raise GgufError("GGUF 头部过大，拒绝处理")

    if not tensors:
        raise GgufError("GGUF 没有张量")
    if alignment <= 0 or alignment > (1 << 20) or (alignment & (alignment - 1)) != 0:
        raise GgufError(f"GGUF alignment 异常: {alignment}")
    if not arch:
        raise GgufError("GGUF 缺少 general.architecture")

    data_offset = _align(header_end, alignment)
    if data_offset >= file_size:
        raise GgufError("GGUF 数据区缺失")
    data_size = file_size - data_offset
    run = 0
    for i, t in enumerate(tensors):
        if t.offset != run:
            raise GgufError(f"张量 {t.name} 偏移不连续")
        if t.offset % alignment != 0:
            raise GgufError(f"张量 {t.name} 偏移未对齐")
        nxt = tensors[i + 1].offset if i + 1 < len(tensors) else data_size
        padded = nxt - run
        if padded <= 0:
            raise GgufError(f"张量 {t.name} 大小异常")
        if i + 1 < len(tensors) and padded % alignment != 0:
            raise GgufError(f"张量 {t.name} 大小未对齐")
        t.padded = padded
        run = nxt
    if run != data_size:
        raise GgufError("GGUF 张量数据长度不匹配")

    with path.open("rb") as f:
        f.seek(0)
        header = f.read(header_end)
    if len(header) != header_end:
        raise GgufError("GGUF 头部读取失败")
    kv_raw = [header[start:end] for start, end, key in spans if key not in _SPLIT_KEYS]

    return GgufInfo(
        path=path,
        file_size=file_size,
        version=version,
        alignment=alignment,
        kv_raw=kv_raw,
        tensors=tensors,
        data_offset=data_offset,
        arch=arch,
        split_no=split_no,
        split_count=split_count,
        split_tensors_count=split_tensors,
    )


# ----------------------------------------------------------------------- writer
def _kv_u16(key: str, value: int) -> bytes:
    raw = key.encode("utf-8")
    return (struct.pack("<Q", len(raw)) + raw
            + struct.pack("<I", TYPE_UINT16) + struct.pack("<H", value))


def _kv_i32(key: str, value: int) -> bytes:
    raw = key.encode("utf-8")
    return (struct.pack("<Q", len(raw)) + raw
            + struct.pack("<I", TYPE_INT32) + struct.pack("<i", value))


def _tensor_info(t: TensorInfo, offset: int) -> bytes:
    raw = t.name.encode("utf-8")
    parts = [struct.pack("<Q", len(raw)), raw, struct.pack("<I", len(t.dims))]
    parts.extend(struct.pack("<Q", int(d)) for d in t.dims)
    parts.append(struct.pack("<I", t.ggml_type))
    parts.append(struct.pack("<Q", offset))
    return b"".join(parts)


def _build_header(info: GgufInfo, tensors: list[TensorInfo],
                  split_no: int, split_count: int) -> bytes:
    parts = [
        GGUF_MAGIC,
        struct.pack("<I", info.version),
        struct.pack("<Q", len(tensors)),
        struct.pack("<Q", len(info.kv_raw) + 3),
    ]
    parts.extend(info.kv_raw)
    parts.append(_kv_u16(KEY_SPLIT_NO, split_no))
    parts.append(_kv_u16(KEY_SPLIT_COUNT, split_count))
    parts.append(_kv_i32(KEY_SPLIT_TENSORS, len(info.tensors)))
    offset = 0
    for t in tensors:
        parts.append(_tensor_info(t, offset))
        offset += t.padded
    header = b"".join(parts)
    return header + b"\x00" * ((-len(header)) % info.alignment)


_INVALID_NAME = re.compile(r'[<>:"/\\|?*\x00-\x1f]')


def sanitize_stem(name: str) -> str:
    cleaned = _INVALID_NAME.sub("_", str(name)).strip().rstrip(".")
    return cleaned or "model"


def _plan(info: GgufInfo, target_bytes: int) -> list[list[TensorInfo]]:
    shards: list[list[TensorInfo]] = []
    current: list[TensorInfo] = []
    current_size = 0
    for tensor in info.tensors:
        if current and current_size + tensor.padded > target_bytes:
            shards.append(current)
            current = []
            current_size = 0
        current.append(tensor)
        current_size += tensor.padded
    if current:
        shards.append(current)
    return shards


def _copy_tensor(src_fd: int, out, info: GgufInfo, tensor: TensorInfo,
                 progress: Callable[[int], None] | None) -> None:
    offset = info.data_offset + tensor.offset
    remaining = tensor.padded
    while remaining > 0:
        chunk_len = min(_COPY_CHUNK, remaining)
        chunk = _pread(src_fd, chunk_len, offset)
        if len(chunk) != chunk_len:
            raise GgufError(f"读取源张量 {tensor.name} 失败（文件被截断？）")
        out.write(chunk)
        offset += chunk_len
        remaining -= chunk_len
        if progress:
            progress(chunk_len)


def _verify_shard(info: GgufInfo, path: Path, tensors: list[TensorInfo],
                  split_no: int, split_count: int) -> None:
    part = read_gguf(path)
    if part.split_no != split_no or part.split_count != split_count:
        raise GgufError(f"{path.name}: split.no/count 元数据校验失败")
    if part.split_tensors_count != len(info.tensors):
        raise GgufError(f"{path.name}: split.tensors.count 校验失败")
    if part.alignment != info.alignment:
        raise GgufError(f"{path.name}: alignment 校验失败")
    if len(part.tensors) != len(tensors):
        raise GgufError(f"{path.name}: 张量数量校验失败")
    expected_size = part.data_offset + sum(t.padded for t in part.tensors)
    if path.stat().st_size != expected_size:
        raise GgufError(f"{path.name}: 文件大小校验失败")
    src_fd = os.open(info.path, os.O_RDONLY | getattr(os, "O_BINARY", 0))
    dst_fd = os.open(path, os.O_RDONLY | getattr(os, "O_BINARY", 0))
    try:
        for got, want in zip(part.tensors, tensors):
            if (got.name, got.dims, got.ggml_type) != (want.name, want.dims, want.ggml_type):
                raise GgufError(f"{path.name}: 张量 {want.name} 元数据校验失败")
            if got.padded != want.padded:
                raise GgufError(f"{path.name}: 张量 {want.name} 长度校验失败")
            sample = min(_VERIFY_SAMPLE, want.padded)
            for sample_offset in (0, want.padded - sample):
                a = _pread(src_fd, sample, info.data_offset + want.offset + sample_offset)
                b = _pread(dst_fd, sample, part.data_offset + got.offset + sample_offset)
                if a != b:
                    raise GgufError(f"{path.name}: 张量 {want.name} 数据校验失败")
    finally:
        os.close(src_fd)
        os.close(dst_fd)


def split_gguf(
    path: str | Path,
    shard_mb: int,
    out_dir: str | Path,
    *,
    progress: Callable[[int, int], None] | None = None,
) -> dict:
    """Split one GGUF file into llama.cpp compatible split GGUF parts.

    ``shard_mb`` is the target *data* size of each part (a single tensor larger
    than the target is always kept whole).  Returns metadata about the result.
    """
    started = time.time()
    path = Path(path)
    out_dir = Path(out_dir)
    target_mb = int(shard_mb)
    if target_mb < 1 or target_mb > 102400:
        raise GgufError("shard_mb 必须在 1..102400 之间")
    target_bytes = target_mb * 1024 * 1024

    info = read_gguf(path)
    if info.split_count and info.split_count > 1:
        raise GgufError("源文件已经是分片 GGUF，无需再次拆分")

    shards = _plan(info, target_bytes)
    count = len(shards)
    if count < 2:
        raise GgufError("目标分片大小大于模型数据大小，无需拆分（请减小 shard_mb）")
    if count > MAX_SHARDS:
        raise GgufError(f"会生成 {count} 个分片，超过上限 {MAX_SHARDS}，请增大 shard_mb")

    out_dir = out_dir.expanduser()
    if out_dir.exists():
        if not out_dir.is_dir():
            raise GgufError(f"输出路径不是目录: {out_dir}")
        if any(out_dir.iterdir()):
            raise GgufError(f"输出目录必须为空: {out_dir}")
        created_dir = False
    else:
        out_dir.mkdir(parents=True)
        created_dir = True

    stem = sanitize_stem(path.stem)
    files = [out_dir / f"{stem}-{i + 1:05d}-of-{count:05d}.gguf" for i in range(count)]
    for target in files:
        if target.exists():
            raise GgufError(f"输出文件已存在: {target}")

    total = sum(t.padded for shard in shards for t in shard)
    done = 0

    def tick(n: int) -> None:
        nonlocal done
        done += n
        if progress and total:
            progress(min(done, total), total)

    src_fd = os.open(path, os.O_RDONLY | getattr(os, "O_BINARY", 0))
    try:
        if progress:
            progress(0, total)
        for index, tensors in enumerate(shards):
            header = _build_header(info, tensors, index, count)
            with files[index].open("wb") as out:
                out.write(header)
                for tensor in tensors:
                    _copy_tensor(src_fd, out, info, tensor, tick)
                out.flush()
                os.fsync(out.fileno())
        for index, tensors in enumerate(shards):
            _verify_shard(info, files[index], tensors, index, count)
    except BaseException:
        for target in files:
            try:
                target.unlink(missing_ok=True)
            except OSError:
                pass
        if created_dir:
            try:
                out_dir.rmdir()
            except OSError:
                pass
        raise
    finally:
        os.close(src_fd)

    return {
        "ok": True,
        "source": str(path),
        "out_dir": str(out_dir),
        "files": [str(f) for f in files],
        "shard_count": count,
        "tensor_count": len(info.tensors),
        "total_bytes": total,
        "file_bytes": sum(f.stat().st_size for f in files),
        "elapsed": round(time.time() - started, 3),
    }
