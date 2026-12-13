from __future__ import annotations

import hashlib
import json
import struct
from pathlib import Path
from typing import Any

from .config import Config


GGUF_SCALAR = {0, 1, 2, 3, 4, 5, 6, 7, 10, 11, 12}


def _read_str(f) -> str:
    n = struct.unpack("<Q", f.read(8))[0]
    return f.read(n).decode("utf-8", "replace")


def gguf_meta(path: Path) -> dict[str, Any]:
    """Read the GGUF metadata table without loading tensor data."""
    out: dict[str, Any] = {"arch": "", "layers": 0, "context": 0, "params": 0}
    scalar_sizes = {0: 1, 1: 1, 2: 2, 3: 2, 4: 4, 5: 4, 6: 4, 7: 1, 10: 8, 11: 8, 12: 8}

    def read_str(f) -> str:
        n = struct.unpack("<Q", f.read(8))[0]
        return f.read(n).decode("utf-8", "replace")

    def skip_value(f, typ: int) -> None:
        if typ == 8:
            n = struct.unpack("<Q", f.read(8))[0]
            f.seek(n, 1)
            return
        if typ == 9:
            etype = struct.unpack("<I", f.read(4))[0]
            count = struct.unpack("<Q", f.read(8))[0]
            if etype in scalar_sizes:
                f.seek(scalar_sizes[etype] * count, 1)
            else:
                for _ in range(min(count, 2_000_000)):
                    skip_value(f, etype)
            return
        sz = scalar_sizes.get(typ)
        if sz is None:
            raise ValueError(f"unknown gguf type {typ}")
        f.seek(sz, 1)

    try:
        with path.open("rb") as f:
            if f.read(4) != b"GGUF":
                return out
            version = struct.unpack("<I", f.read(4))[0]
            if version < 2:
                return out
            ntensors, nkv = struct.unpack("<QQ", f.read(16))
            out["tensors"] = ntensors
            wanted = ("general.architecture", "general.parameter_count")
            wanted_suffix = (".block_count", ".context_length", ".embedding_length")
            for _ in range(nkv):
                key = read_str(f)
                typ = struct.unpack("<I", f.read(4))[0]
                want = key in wanted or key.endswith(wanted_suffix)
                if not want:
                    skip_value(f, typ)
                    continue
                if typ == 8:
                    val: Any = read_str(f)
                elif typ in (4, 5, 10, 11):
                    raw = f.read(8 if typ in (10, 11) else 4)
                    if typ == 4:
                        val = struct.unpack("<I", raw)[0]
                    elif typ == 5:
                        val = struct.unpack("<i", raw)[0]
                    elif typ == 10:
                        val = struct.unpack("<Q", raw)[0]
                    else:
                        val = struct.unpack("<q", raw)[0]
                elif typ == 6:
                    val = struct.unpack("<f", f.read(4))[0]
                elif typ == 12:
                    val = struct.unpack("<d", f.read(8))[0]
                elif typ in scalar_sizes:
                    val = f.read(scalar_sizes[typ])[0]
                else:
                    skip_value(f, typ)
                    continue
                if key == "general.architecture":
                    out["arch"] = str(val or "")
                elif key.endswith(".block_count"):
                    out["layers"] = int(val or 0)
                elif key.endswith(".context_length"):
                    out["context"] = int(val or 0)
                elif key == "general.parameter_count":
                    out["params"] = int(val or 0)
            return out
    except Exception:
        return out


class ModelStore:
    def __init__(self, config: Config) -> None:
        self.config = config

    def scan(self) -> list[dict[str, Any]]:
        root = Path(str(self.config.get("model_dir", ""))).expanduser()
        found: list[dict[str, Any]] = []
        if root.exists():
            for p in sorted(root.rglob("*.gguf")):
                if not p.is_file():
                    continue
                try:
                    st = p.stat()
                except OSError:
                    continue
                meta = gguf_meta(p)
                found.append({
                    "id": hashlib.sha1(str(p.resolve()).encode("utf-8")).hexdigest()[:16],
                    "path": str(p.resolve()),
                    "name": p.stem,
                    "file": p.name,
                    "size": st.st_size,
                    "mtime": int(st.st_mtime),
                    **meta,
                })
        # Keep explicitly imported models that live outside model_dir; they are
        # user-selected files, not disposable scan results.
        existing = self.config.get("models", [])
        seen = {m.get("path") for m in found}
        for m in existing:
            pth = Path(str(m.get("path", "")))
            if str(pth) in seen or not pth.is_file():
                continue
            meta = gguf_meta(pth)
            item = dict(m)
            item.update({k: v for k, v in meta.items() if v})
            item["size"] = pth.stat().st_size
            item["mtime"] = int(pth.stat().st_mtime)
            found.append(item)
            seen.add(str(pth))
        self.config.update({"models": found})
        return found

    def add_path(self, path: str) -> dict[str, Any]:
        p = Path(path).expanduser().resolve()
        if not p.is_file() or p.suffix.lower() != ".gguf":
            raise ValueError("不是 GGUF 文件")
        meta = gguf_meta(p)
        item = {
            "id": hashlib.sha1(str(p).encode("utf-8")).hexdigest()[:16],
            "path": str(p),
            "name": p.stem,
            "file": p.name,
            "size": p.stat().st_size,
            "mtime": int(p.stat().st_mtime),
            **meta,
        }
        models = [m for m in self.config.get("models", []) if m.get("path") != str(p)]
        models.insert(0, item)
        self.config.update({"models": models})
        return item

    def get(self, model_id: str = "") -> dict[str, Any] | None:
        models = self.config.get("models", [])
        if model_id:
            for m in models:
                if m.get("id") == model_id or m.get("path") == model_id:
                    return m
            return None
        selected = str(self.config.get("selected_model", ""))
        for m in models:
            if m.get("id") == selected or m.get("path") == selected:
                return m
        return models[0] if models else None

    def select(self, model_id: str) -> dict[str, Any]:
        m = self.get(model_id)
        if not m:
            raise ValueError("模型不存在")
        self.config.update({"selected_model": m["id"]})
        return m

    def register_file(self, path: Path, arch: str = "") -> dict[str, Any]:
        item = self.add_path(str(path))
        if arch and not item.get("arch"):
            item["arch"] = arch
        self.select(item["id"])
        return item
