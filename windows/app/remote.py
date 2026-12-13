"""Remote connection: stream shared GGUF models over LAN HTTP Range.

The Windows desktop app exposes a small, separate HTTP listener bound to
``0.0.0.0`` so an Android client on the same Wi-Fi can:

  * discover the desktop (public ``/health``),
  * read the model list (``GET /api/remote/models``),
  * fetch a manifest (``GET /api/remote/manifest/<id>``),
  * stream every GGUF shard with correct HTTP Range semantics
    (``GET|HEAD /api/remote/model/<id>/<shardIndex>``, 200/206/416).

The main Web UI (bound to 127.0.0.1) exposes the control plane:
``/api/remote/add``, ``/api/remote/split``, ``/api/remote/start``,
``/api/remote/stop``, ``/api/remote/status/<id>``, ``/api/remote/models`` and
``/api/remote/qr``.  The same ``/api/remote/manifest`` and
``/api/remote/model`` routes are also served by the main UI listener so the
protocol can be curled locally.

Everything is dependency free (Python standard library only), the file
streamer uses pread (or lseek+read on Windows) with a constant 1 MiB buffer and
one file descriptor per request, so concurrent clients never share a file
pointer.
"""

from __future__ import annotations

import json
import os
import re
import secrets
import shutil
import socket
import threading
import time
import urllib.parse
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

from .config import Config
from .gguf_split import GgufError, split_gguf
from .models import gguf_meta

REMOTE_HEADER_BYTES = 32 * 1024 * 1024
REMOTE_SHARD_BYTES = 32 * 1024 * 1024
DEFAULT_PORT = 8765
STREAM_CHUNK = 1024 * 1024
MAX_TOKEN_LEN = 256
MAX_QR_DATA = 512

_SHARD_RE = re.compile(r"^(?P<base>.+)-(?P<idx>\d{5})-of-(?P<count>\d{5})\.gguf$", re.IGNORECASE)
_QUANT_RE = re.compile(
    r"^(?:UD|IQ\d+[A-Z0-9_]*|Q\d+[A-Z0-9_]*|TQ\d+[A-Z0-9_]*|MXFP4|BF16|F16|F32|FP16)$",
    re.IGNORECASE,
)
_VERSIONED_SHARD_RE = re.compile(r"^(.+?)-\d{5}-of-\d{5}$", re.IGNORECASE)


class RemoteError(RuntimeError):
    def __init__(self, message: str, status: int = 400) -> None:
        super().__init__(message)
        self.status = int(status)


# --------------------------------------------------------------------- helpers
if hasattr(os, "pread"):
    def _pread(fd: int, size: int, offset: int) -> bytes:
        return os.pread(fd, size, offset)
else:  # Windows: each request owns its descriptor, so lseek+read is safe.
    def _pread(fd: int, size: int, offset: int) -> bytes:
        os.lseek(fd, offset, os.SEEK_SET)
        return os.read(fd, size)


def _is_private_lan(ip: str) -> bool:
    if ip.startswith(("10.", "192.168.", "169.254.")):
        return not ip.startswith("169.254.")
    if ip.startswith("172."):
        try:
            return 16 <= int(ip.split(".")[1]) <= 31
        except (IndexError, ValueError):
            return False
    return False


def lan_ips() -> list[str]:
    """Return the LAN addresses of this machine, primary/default-route first."""
    found: list[str] = []
    primary: str | None = None

    def add(ip: str | None) -> None:
        if not ip:
            return
        ip = str(ip).strip()
        if not ip or ip.startswith(("127.", "0.", "169.254.")):
            return
        if ip not in found:
            found.append(ip)

    # The UDP connect trick only asks the routing table, it sends no packet.
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.settimeout(0.2)
            s.connect(("8.8.8.8", 80))
            candidate = s.getsockname()[0]
            if candidate and not candidate.startswith(("127.", "169.254.")):
                primary = str(candidate)
                add(primary)
    except OSError:
        pass
    try:
        host = socket.gethostname()
        for info in socket.getaddrinfo(host, None, socket.AF_INET, socket.SOCK_STREAM):
            add(info[4][0])
        for ip in socket.gethostbyname_ex(host)[2]:
            add(ip)
    except OSError:
        pass

    def rank(ip: str) -> tuple:
        if ip == primary:
            return (0,)
        if ip.startswith("192.168."):
            return (1,)
        if ip.startswith("10."):
            return (2,)
        if _is_private_lan(ip):
            return (3,)
        return (4,)

    found.sort(key=lambda ip: (rank(ip), ip))
    return found or ["127.0.0.1"]


def display_name_from(stem: str) -> str:
    """Best-effort human display name, e.g. Qwen4-35B-A3B-UD-Q2_K_XL -> Qwen4-35B-A3B."""
    base = str(stem or "").strip()
    m = _VERSIONED_SHARD_RE.match(base)
    if m:
        base = m.group(1)
    parts = base.split("-")
    while len(parts) > 1 and _QUANT_RE.match(parts[-1]):
        parts.pop()
    return "-".join(parts) or base or "GGUF 模型"


def _shard_name(base: str, index: int, count: int) -> str:
    return f"{base}-{index:05d}-of-{count:05d}.gguf"


def inspect_model_path(path: str | Path, display_name: str = "") -> dict[str, Any]:
    """Validate a GGUF path and collect its shard set (auto-detect -000NN-of-000NN)."""
    raw = Path(str(path)).expanduser()
    try:
        raw = raw.resolve()
    except OSError:
        pass
    if not raw.is_file():
        raise RemoteError(f"文件不存在: {raw}", 400)
    if raw.suffix.lower() != ".gguf":
        raise RemoteError(f"不是 .gguf 文件: {raw.name}", 400)

    match = _SHARD_RE.match(raw.name)
    if match:
        base = match.group("base")
        try:
            index = int(match.group("idx"))
            count = int(match.group("count"))
        except ValueError:
            raise RemoteError(f"分片文件名无法解析: {raw.name}", 400)
        if index < 1 or count < 1:
            raise RemoteError(f"分片文件名无法解析: {raw.name}", 400)
        folder = raw.parent
        parts = [folder / _shard_name(base, i, count) for i in range(1, count + 1)]
        missing = [p for p in parts if not p.is_file()]
        if missing:
            raise RemoteError(f"分片不完整，缺少 {len(missing)} 个文件（例如 {missing[0].name}）", 400)
        first = parts[0]
    else:
        base = raw.stem
        count = 1
        parts = [raw]
        first = raw

    shards: list[dict[str, Any]] = []
    total = 0
    for i, part in enumerate(parts):
        try:
            st = part.stat()
        except OSError as exc:
            raise RemoteError(f"分片不可读 {part.name}: {exc}", 400)
        if st.st_size <= 0:
            raise RemoteError(f"分片为空: {part.name}", 400)
        try:
            with part.open("rb") as f:
                magic = f.read(4)
        except OSError as exc:
            raise RemoteError(f"分片不可读 {part.name}: {exc}", 400)
        if magic != b"GGUF":
            raise RemoteError(f"不是 GGUF 文件: {part.name}", 400)
        shards.append({
            "index": i,
            "name": part.name,
            "path": str(part),
            "size": st.st_size,
            "mtime_ns": st.st_mtime_ns,
        })
        total += st.st_size

    meta = gguf_meta(first)
    arch = str(meta.get("arch") or "").strip()
    if not arch:
        raise RemoteError(
            "GGUF 缺少 general.architecture 元数据（不是可用的模型文件）", 400
        )
    name = str(display_name or "").strip() or display_name_from(base)
    return {
        "path": str(first),
        "dir": str(first.parent),
        "name": first.name,
        "stem": base,
        "display_name": name[:120],
        "arch": arch,
        "size": shards[0]["size"],
        "total_size": total,
        "shard_count": count,
        "shards": shards,
        "tensors": int(meta.get("tensors") or 0),
        "layers": int(meta.get("layers") or 0),
    }


def _stat_signature(info: dict[str, Any]) -> tuple:
    sig = []
    for shard in info.get("shards", []):
        st = Path(shard["path"]).stat()
        sig.append((shard["path"], st.st_size, st.st_mtime_ns))
    return tuple(sig)


def parse_range_header(value: str, size: int) -> tuple[int, int] | str | None:
    """RFC 7233 single-range parser.

    Returns ``(start, end)`` inclusive, ``"unsatisfiable"`` for a well-formed
    but unsatisfiable range, or ``None`` when the header must be ignored.
    """
    if not value:
        return None
    m = re.match(r"^\s*bytes\s*=\s*(.+)$", value, re.IGNORECASE)
    if not m:
        return None
    specs = [s.strip() for s in m.group(1).split(",") if s.strip()]
    if not specs:
        return None
    if len(specs) > 1:
        return "unsatisfiable"  # multi-range is not supported: explicit 416
    spec = specs[0]
    if spec.startswith("-"):
        try:
            suffix = int(spec[1:])
        except ValueError:
            return None
        if suffix <= 0:
            return "unsatisfiable"
        if size <= 0:
            return "unsatisfiable"
        start = max(0, size - suffix)
        return start, size - 1
    parts = spec.split("-", 1)
    try:
        start = int(parts[0])
        end = int(parts[1]) if len(parts) > 1 and parts[1] != "" else size - 1
    except ValueError:
        return None
    if start < 0 or end < start or start >= size:
        return "unsatisfiable"
    return start, min(end, size - 1)


def qr_svg(data: str, scale: int = 6, border: int = 2) -> str:
    """Render ``data`` as an SVG QR code (pure Python, vendored Nayuki lib)."""
    from . import qrcodegen

    text = str(data or "")[:MAX_QR_DATA]
    if not text:
        raise RemoteError("二维码内容为空", 400)
    try:
        qr = qrcodegen.QrCode.encode_text(text, qrcodegen.QrCode.Ecc.MEDIUM)
    except Exception as exc:  # pragma: no cover - only pathological input
        raise RemoteError(f"二维码生成失败: {exc}", 400)
    scale = max(2, min(16, int(scale or 6)))
    border = max(0, min(8, int(border or 0)))
    n = qr.get_size()
    dim = n + border * 2
    commands: list[str] = []
    for y in range(n):
        for x in range(n):
            if qr.get_module(x, y):
                commands.append(f"M{x + border},{y + border}h1v1h-1z")
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{dim * scale}" height="{dim * scale}" '
        f'viewBox="0 0 {dim} {dim}" shape-rendering="crispEdges" role="img" aria-label="QR">'
        f'<rect width="{dim}" height="{dim}" fill="#FFFFFF"/>'
        f'<path d="{"".join(commands)}" fill="#000000"/></svg>'
    )


# --------------------------------------------------------------------- manager
class RemoteManager:
    """Owns the share list, the LAN Range listener and split jobs."""

    def __init__(self, config: Config) -> None:
        self.config = config
        self.lock = threading.RLock()
        self._entries: list[dict[str, Any]] = []
        self._info_cache: dict[str, dict[str, Any]] = {}
        self._session: dict[str, Any] | None = None
        self._split_lock = threading.Lock()
        self._split_state: dict[str, Any] | None = None
        self._load()

    # -- persistence -------------------------------------------------------
    def _load(self) -> None:
        raw = self.config.get("remote_share", [])
        entries: list[dict[str, Any]] = []
        if isinstance(raw, list):
            for item in raw:
                if not isinstance(item, dict):
                    continue
                path = str(item.get("path") or "").strip()
                if not path:
                    continue
                entries.append({
                    "id": str(item.get("id") or uuid.uuid4().hex),
                    "path": path,
                    "display_name": str(item.get("display_name") or ""),
                    "added_at": float(item.get("added_at") or time.time()),
                })
        with self.lock:
            self._entries = entries

    def _save(self) -> None:
        with self.lock:
            payload = [
                {
                    "id": e["id"],
                    "path": e["path"],
                    "display_name": e["display_name"],
                    "added_at": e["added_at"],
                }
                for e in self._entries
            ]
        self.config.update({"remote_share": payload})

    # -- lookup ------------------------------------------------------------
    def _entry(self, model_id: str) -> dict[str, Any]:
        wanted = str(model_id or "").strip()
        with self.lock:
            for entry in self._entries:
                if entry["id"] == wanted:
                    return dict(entry)
        raise RemoteError(f"模型不在远程共享列表中: {wanted or '(空 id)'}", 404)

    def _entry_info(self, entry: dict[str, Any], *, force: bool = False) -> dict[str, Any]:
        path = Path(str(entry["path"]))
        with self.lock:
            cached = self._info_cache.get(entry["id"])
        if cached and not force:
            try:
                if _stat_signature(cached["info"]) == cached["sig"]:
                    return cached["info"]
            except OSError:
                pass
        try:
            info = inspect_model_path(path, entry.get("display_name") or "")
        except RemoteError:
            raise
        except Exception as exc:
            raise RemoteError(f"模型文件不可用: {exc}", 410) from exc
        sig = _stat_signature(info)
        with self.lock:
            self._info_cache[entry["id"]] = {"sig": sig, "info": info}
        return info

    # -- public payloads ---------------------------------------------------
    def _session_for(self, model_id: str) -> dict[str, Any] | None:
        with self.lock:
            session = self._session
        if session and session.get("id") == model_id:
            return session
        return None

    def _public_entry(self, entry: dict[str, Any]) -> dict[str, Any]:
        model_id = entry["id"]
        session = self._session_for(model_id)
        state = "serving" if session else "idle"
        try:
            info = self._entry_info(entry)
        except RemoteError as exc:
            base = {
                "id": model_id,
                "name": Path(str(entry["path"])).name,
                "display_name": entry.get("display_name") or Path(str(entry["path"])).stem,
                "arch": "",
                "size": 0,
                "shard_count": 0,
                "shards": [],
                "state": state,
                "path": str(entry["path"]),
                "missing": True,
                "error": str(exc),
            }
            if session and session.get("token"):
                base["token"] = session["token"]
            return base
        item = {
            "id": model_id,
            "name": info["name"],
            "display_name": info["display_name"],
            "arch": info["arch"],
            "size": info["size"],
            "shard_count": info["shard_count"],
            "shards": [
                {"index": s["index"], "name": s["name"], "size": s["size"]}
                for s in info["shards"]
            ],
            "state": state,
            "path": info["path"],
            "total_size": info["total_size"],
        }
        if session and session.get("token"):
            item["token"] = session["token"]
        return item

    def public_models(self) -> list[dict[str, Any]]:
        with self.lock:
            entries = [dict(e) for e in self._entries]
        return [self._public_entry(e) for e in entries]

    def _active_payload(self) -> dict[str, Any] | None:
        with self.lock:
            session = self._session
        if not session:
            return None
        entry = self._entry(session["id"])
        try:
            info = self._entry_info(entry)
        except RemoteError:
            info = None
        base = session["base_url"]
        model_id = session["id"]
        quoted = urllib.parse.quote(model_id, safe="")
        shards: list[dict[str, Any]] = []
        if info:
            for shard in info["shards"]:
                url = f"{base}/api/remote/model/{quoted}/{shard['index']}"
                shards.append({
                    "index": shard["index"],
                    "name": shard["name"],
                    "size": shard["size"],
                    "url": url,
                    "range_url": url,
                })
        return {
            "id": model_id,
            "port": session["port"],
            "token": session["token"],
            "lan_ips": list(session["lan_ips"]),
            "base_url": base,
            "manifest_url": f"{base}/api/remote/manifest/{quoted}",
            "started_at": session["started_at"],
            "display_name": (info or {}).get("display_name") or entry.get("display_name") or "",
            "arch": (info or {}).get("arch", ""),
            "shard_count": (info or {}).get("shard_count", 0),
            "total_size": (info or {}).get("total_size", 0),
            "shards": shards,
        }

    def snapshot(self) -> dict[str, Any]:
        with self.lock:
            split = dict(self._split_state) if self._split_state else None
        return {
            "models": self.public_models(),
            "active": self._active_payload(),
            "default_port": int(self.config.get("remote_port", DEFAULT_PORT) or DEFAULT_PORT),
            "default_token": str(self.config.get("remote_token", "") or ""),
            "split": split,
        }

    def status(self, model_id: str) -> dict[str, Any]:
        entry = self._entry(model_id)
        item = self._public_entry(entry)
        session = self._session_for(entry["id"])
        if session:
            active = self._active_payload() or {}
            item.update({
                "port": session["port"],
                "token": session["token"],
                "lan_ips": list(session["lan_ips"]),
                "base_url": session["base_url"],
                "manifest_url": active.get("manifest_url", ""),
                "started_at": session["started_at"],
                "urls": active.get("shards", []),
            })
        return item

    # -- token -------------------------------------------------------------
    def _token_from_headers(self, headers: Any, query: dict[str, list[str]] | None) -> list[str]:
        candidates: list[str] = []
        auth = str(headers.get("Authorization", "") or "")
        if auth.lower().startswith("bearer "):
            candidates.append(auth[7:].strip())
        xtoken = str(headers.get("X-Auth-Token", "") or "")
        if xtoken:
            candidates.append(xtoken.strip())
        if query:
            for token in query.get("token") or []:
                if token:
                    candidates.append(str(token).strip())
        return candidates

    def require_token(self, headers: Any, query: dict[str, list[str]] | None = None,
                      model_id: str | None = None) -> None:
        with self.lock:
            session = self._session
        if not session:
            return
        if model_id and session.get("id") != model_id:
            return
        expected = str(session.get("token") or "")
        if not expected:
            return
        for candidate in self._token_from_headers(headers, query):
            if secrets.compare_digest(candidate, expected):
                return
        raise RemoteError(
            "未授权：请使用 Authorization: Bearer <token> 或 ?token=<token>", 401
        )

    # -- share list --------------------------------------------------------
    def add_paths(self, paths: list[str], display_name: str = "") -> tuple[list[dict[str, Any]], list[dict[str, str]]]:
        added: list[dict[str, Any]] = []
        errors: list[dict[str, str]] = []
        dirty = False
        for raw in paths:
            try:
                info = inspect_model_path(raw, display_name)
            except RemoteError as exc:
                errors.append({"path": str(raw), "error": str(exc)})
                continue
            except Exception as exc:
                errors.append({"path": str(raw), "error": str(exc)})
                continue
            with self.lock:
                existing = next((e for e in self._entries if e["path"] == info["path"]), None)
                if existing:
                    entry = dict(existing)
                else:
                    entry = {
                        "id": uuid.uuid4().hex,
                        "path": info["path"],
                        "display_name": info["display_name"],
                        "added_at": time.time(),
                    }
                    self._entries.insert(0, entry)
                    dirty = True
            with self.lock:
                self._info_cache[entry["id"]] = {"sig": _stat_signature(info), "info": info}
            added.append(self._public_entry(entry))
        if dirty:
            self._save()
        if not added:
            message = errors[0]["error"] if errors else "没有可添加的模型文件"
            raise RemoteError(message, 400)
        return added, errors

    def remove(self, model_id: str) -> dict[str, Any]:
        with self.lock:
            before = len(self._entries)
            self._entries = [e for e in self._entries if e["id"] != model_id]
            removed = before != len(self._entries)
            self._info_cache.pop(model_id, None)
        if not removed:
            raise RemoteError("模型不在远程共享列表中", 404)
        session = self._session_for(model_id)
        if session:
            self.stop(model_id)
        if removed:
            self._save()
        return self.snapshot()

    # -- split -------------------------------------------------------------
    def split(self, model_id: str, shard_mb: int, out_dir: str) -> dict[str, Any]:
        entry = self._entry(model_id)
        info = self._entry_info(entry)
        if info["shard_count"] > 1:
            raise RemoteError("该模型已经是多分片 GGUF，无需拆分", 400)
        target_mb = int(shard_mb)
        if target_mb < 1 or target_mb > 102400:
            raise RemoteError("shard_mb 必须在 1..102400 之间", 400)
        raw_out = str(out_dir or "").strip()
        if not raw_out:
            raise RemoteError("请提供输出目录 out_dir", 400)
        target = Path(raw_out).expanduser()
        src = Path(info["path"])
        if not target.is_absolute():
            target = src.parent / target
        # Fail fast before writing anything.
        probe = target
        while probe and not probe.exists() and probe.parent != probe:
            probe = probe.parent
        try:
            free = shutil.disk_usage(probe if probe.exists() else Path(src.anchor)).free
        except OSError:
            free = 0
        need = int(info["total_size"] * 1.05) + 64 * 1024 * 1024
        if free and free < need:
            raise RemoteError(
                f"输出磁盘可用空间不足：需要约 {need // (1024 * 1024)} MiB，可用 {free // (1024 * 1024)} MiB",
                400,
            )
        if not self._split_lock.acquire(blocking=False):
            raise RemoteError("已有拆分任务在进行，请等待完成", 409)
        try:
            with self.lock:
                self._split_state = {
                    "model_id": model_id,
                    "display_name": info["display_name"],
                    "progress": 0.0,
                    "message": "准备拆分…",
                    "started_at": time.time(),
                }

            def on_progress(done: int, total: int) -> None:
                with self.lock:
                    if self._split_state is not None:
                        self._split_state["progress"] = round(done / total, 4) if total else 0.0
                        self._split_state["message"] = (
                            f"正在写入分片 {min(100, int(done * 100 / total))}%"
                            if total else "正在拆分…"
                        )

            result = split_gguf(src, target_mb, target, progress=on_progress)
            with self.lock:
                if self._split_state is not None:
                    self._split_state.update({"progress": 1.0, "message": "拆分完成，正在登记分片…"})
            first = result["files"][0]
            display = (info["display_name"] + " (split)")[:120]
            try:
                added, errors = self.add_paths([first], display_name=display)
                model = added[0]
                result["model"] = model
                result["id"] = model["id"]
                if errors:
                    result["warnings"] = errors
            except RemoteError as exc:
                # The new split files are valid; only auto-registration failed.
                result["model"] = None
                result["id"] = None
                result["warnings"] = [{"path": first, "error": str(exc)}]
            return result
        except GgufError as exc:
            raise RemoteError(f"拆分失败（未保留任何输出文件）: {exc}", 400) from exc
        finally:
            with self.lock:
                self._split_state = None
            self._split_lock.release()

    # -- server ------------------------------------------------------------
    def __init_server(self, port: int) -> "_RemoteServer":
        srv = _RemoteServer(("0.0.0.0", int(port)), self)
        srv.daemon_threads = True
        srv.block_on_close = False
        return srv

    def _reserved_ports(self) -> set[int]:
        reserved: set[int] = set()
        for key in ("web_port", "engine_api_port"):
            try:
                reserved.add(int(self.config.get(key, 0) or 0))
            except (TypeError, ValueError):
                pass
        if self.config.get("gateway_enabled"):
            try:
                reserved.add(int(self.config.get("gateway_port", 0) or 0))
            except (TypeError, ValueError):
                pass
        reserved.discard(0)
        return reserved

    def _bind(self, requested: int) -> tuple["_RemoteServer", int]:
        base = int(requested or 0) or int(self.config.get("remote_port", DEFAULT_PORT) or DEFAULT_PORT)
        reserved = self._reserved_ports()
        last_error: Exception | None = None
        for candidate in range(base, base + 20):
            if candidate < 1 or candidate > 65535:
                continue
            if candidate in reserved:
                last_error = OSError(f"端口 {candidate} 已被桌面端 Web 服务占用")
                continue
            try:
                return self.__init_server(candidate), candidate
            except OSError as exc:
                last_error = exc
                continue
        raise RemoteError(f"端口 {base}..{base + 19} 均不可用: {last_error}", 500)

    def _self_check(self, port: int, attempts: int = 40) -> bool:
        url = f"http://127.0.0.1:{port}/health"
        for _ in range(attempts):
            try:
                with urllib.request.urlopen(url, timeout=1.5) as resp:
                    if not (200 <= resp.status < 300):
                        continue
                    payload = json.loads(resp.read().decode("utf-8", "replace"))
                    if payload.get("service") == "diskinfer-desktop-remote":
                        return True
            except Exception:
                time.sleep(0.1)
        return False

    def start(self, model_id: str, port: int = 0, token: str = "") -> dict[str, Any]:
        entry = self._entry(model_id)
        info = self._entry_info(entry)
        token = str(token or "").strip()
        if len(token) > MAX_TOKEN_LEN:
            raise RemoteError(f"token 过长（上限 {MAX_TOKEN_LEN} 字符）", 400)
        requested = int(port or 0)

        with self.lock:
            old = self._session
        if old:
            self.stop(old["id"])  # type: ignore[index]

        srv, actual_port = self._bind(requested)
        ips = lan_ips()
        base_url = f"http://{ips[0]}:{actual_port}"
        session = {
            "id": entry["id"],
            "port": actual_port,
            "token": token,
            "lan_ips": ips,
            "base_url": base_url,
            "started_at": time.time(),
            "requested_port": requested,
            "server": srv,
        }
        srv.session = session
        thread = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.2},
                                  name="remote-range-server", daemon=True)
        with self.lock:
            self._session = session
        thread.start()
        session["thread"] = thread
        if not self._self_check(actual_port):
            self.stop(entry["id"])
            raise RemoteError("远程 Range 服务启动自检失败", 500)
        self.config.update({"remote_port": actual_port, "remote_token": token})
        return {
            "ok": True,
            "port": actual_port,
            "requested_port": requested,
            "port_fallback": bool(requested and requested != actual_port),
            "token": token,
            "lan_ips": ips,
            "base_url": base_url,
            "model_id": entry["id"],
            "arch": info["arch"],
            "display_name": info["display_name"],
            "shard_count": info["shard_count"],
            "manifest_url": f"{base_url}/api/remote/manifest/{urllib.parse.quote(entry['id'], safe='')}",
        }

    def stop(self, model_id: str = "") -> dict[str, Any]:
        with self.lock:
            session = self._session
            if not session:
                return {"ok": True, "stopped": False, "id": None}
            if model_id and session.get("id") != model_id:
                return {"ok": True, "stopped": False, "id": None, "active": session.get("id")}
            self._session = None
        srv = session.get("server")
        if srv is not None:
            try:
                srv.shutdown()
            except Exception:
                pass
            try:
                srv.server_close()
            except Exception:
                pass
        thread = session.get("thread")
        if thread is not None:
            try:
                thread.join(timeout=2.0)
            except Exception:
                pass
        return {"ok": True, "stopped": True, "id": session.get("id")}

    def stop_all(self) -> None:
        try:
            self.stop()
        except Exception:
            pass

    @property
    def active_id(self) -> str:
        with self.lock:
            return str(self._session["id"]) if self._session else ""

    # -- manifest / shard resolution --------------------------------------
    def manifest(self, model_id: str, base_url: str | None = None,
                 session: dict[str, Any] | None = None) -> dict[str, Any]:
        entry = self._entry(model_id)
        if session is None:
            session = self._session_for(entry["id"])
        if not session:
            raise RemoteError("该模型尚未开始远程共享，请先调用 /api/remote/start", 409)
        info = self._entry_info(entry)
        base = (base_url or session["base_url"]).rstrip("/")
        quoted = urllib.parse.quote(entry["id"], safe="")
        shards = []
        for shard in info["shards"]:
            url = f"{base}/api/remote/model/{quoted}/{shard['index']}"
            shards.append({
                "index": shard["index"],
                "name": shard["name"],
                "size": shard["size"],
                "url": url,
                "range_url": url,
            })
        first = info["shards"][0]
        header_bytes = min(REMOTE_HEADER_BYTES, int(first["size"]) or REMOTE_HEADER_BYTES)
        return {
            "schema": 1,
            "id": entry["id"],
            "model": first["name"],
            "display_name": info["display_name"],
            "arch": info["arch"],
            "size": int(first["size"]),
            "total_size": int(info["total_size"]),
            "header_bytes": int(header_bytes),
            "shard_bytes": REMOTE_SHARD_BYTES,
            "shards": shards,
            "token_required": bool(session.get("token")),
        }

    def shard(self, model_id: str, index: int) -> dict[str, Any]:
        entry = self._entry(model_id)
        if not self._session_for(entry["id"]):
            raise RemoteError("该模型尚未开始远程共享，请先调用 /api/remote/start", 409)
        info = self._entry_info(entry)
        if index < 0 or index >= len(info["shards"]):
            raise RemoteError(f"分片索引 {index} 超出范围（0..{len(info['shards']) - 1}）", 404)
        shard = dict(info["shards"][index])
        try:
            st = Path(shard["path"]).stat()
        except OSError as exc:
            raise RemoteError(f"分片文件不可用: {exc}", 410) from exc
        shard["size"] = st.st_size
        shard["mtime_ns"] = st.st_mtime_ns
        return shard

    # -- native file picker ------------------------------------------------
    def pick_files(self) -> dict[str, Any]:
        """Open the Windows native file dialog from the server process."""
        result: dict[str, Any] = {}
        done = threading.Event()

        def run() -> None:
            try:
                import tkinter as tk
                from tkinter import filedialog

                root = tk.Tk()
                root.withdraw()
                try:
                    root.attributes("-topmost", True)
                    root.update()
                    paths = filedialog.askopenfilenames(
                        parent=root,
                        title="选择要远程共享的 GGUF（分片模型请选择第一分片）",
                        filetypes=[("GGUF 模型", "*.gguf"), ("所有文件", "*.*")],
                    )
                finally:
                    try:
                        root.destroy()
                    except Exception:
                        pass
                result["paths"] = [str(p) for p in (paths or []) if str(p)]
            except Exception as exc:  # tkinter missing / no desktop session
                result["error"] = f"{exc}"
            finally:
                done.set()

        threading.Thread(target=run, name="remote-file-picker", daemon=True).start()
        if not done.wait(600):
            raise RemoteError("文件选择框等待超时", 408)
        if "error" in result:
            raise RemoteError(
                "无法打开系统文件选择框（请改用手动输入路径）: " + str(result["error"]), 500
            )
        return {"ok": True, "paths": result.get("paths", [])}


# ---------------------------------------------------------------- http server
class _RemoteServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    block_on_close = False

    def __init__(self, address, manager: RemoteManager) -> None:
        self.manager = manager
        self.session: dict[str, Any] | None = None
        super().__init__(address, RemoteHandler)

    def handle_error(self, request, client_address) -> None:  # noqa: D401
        pass


class RemoteHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    # idle keep-alive connections are closed by the server after this many seconds
    timeout = 180
    server_version = "DiskinferRemote/1.0"
    sys_version = ""
    server: _RemoteServer

    # -- plumbing ----------------------------------------------------------
    def log_message(self, fmt, *args) -> None:
        pass

    def log_error(self, fmt, *args) -> None:
        pass

    def _cors(self) -> None:
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Range, Authorization, X-Auth-Token, Content-Type")
        self.send_header("Access-Control-Expose-Headers",
                         "Content-Range, Content-Length, Accept-Ranges, ETag, Last-Modified")

    def _json(self, obj: Any, status: int = 200, extra_headers: list[tuple[str, str]] | None = None) -> None:
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        try:
            self.send_response(status)
            self._cors()
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            for key, value in extra_headers or []:
                self.send_header(key, value)
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(data)
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True

    def _error(self, exc: RemoteError) -> None:
        headers = None
        if exc.status == 401:
            headers = [("WWW-Authenticate", 'Bearer realm="diskinfer-remote"')]
        self._json({"ok": False, "error": str(exc)}, exc.status, headers)

    def _base_url(self, session: dict[str, Any] | None) -> str | None:
        session = session or self.server.session
        host = str(self.headers.get("Host", "") or "").strip()
        if host:
            if host.startswith("["):
                return f"http://{host}"
            if ":" in host:
                return f"http://{host}"
            if session:
                return f"http://{host}:{session['port']}"
        return session["base_url"] if session else None

    def _query(self) -> dict[str, list[str]]:
        parsed = urllib.parse.urlparse(self.path)
        return urllib.parse.parse_qs(parsed.query)

    # -- methods -----------------------------------------------------------
    def do_OPTIONS(self) -> None:  # noqa: N802
        try:
            self.send_response(204)
            self._cors()
            self.send_header("Content-Length", "0")
            self.end_headers()
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True

    def do_GET(self) -> None:  # noqa: N802
        self._dispatch("GET")

    def do_HEAD(self) -> None:  # noqa: N802
        self._dispatch("HEAD")

    def do_POST(self) -> None:  # noqa: N802
        parsed = urllib.parse.urlparse(self.path)
        self._json({"ok": False, "error": "远程只读服务不支持 POST", "path": parsed.path}, 405)

    def _dispatch(self, method: str) -> None:
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        query = urllib.parse.parse_qs(parsed.query)
        session = self.server.session
        try:
            if path in ("/health", "/healthz"):
                self._health(session)
                return
            if path in ("", "/", "/index.html"):
                self._root(session)
                return
            if path == "/api/remote/ping":
                self._json({
                    "ok": True,
                    "service": "diskinfer-desktop",
                    "version": 1,
                    "token_required": bool(session and session.get("token")),
                })
                return
            if not path.startswith("/api/remote/"):
                raise RemoteError("未知接口", 404)
            if not session:
                raise RemoteError("远程服务未启动", 503)
            self.server.manager.require_token(self.headers, query)
            rest = path[len("/api/remote/"):]
            if rest == "models":
                self._json({"ok": True, "models": self.server.manager.public_models()})
                return
            if rest.startswith("manifest/"):
                model_id = urllib.parse.unquote(rest[len("manifest/"):])
                payload = self.server.manager.manifest(
                    model_id, base_url=self._base_url(session), session=session)
                self._json(payload)
                return
            if rest.startswith("status/"):
                model_id = urllib.parse.unquote(rest[len("status/"):])
                self._json({"ok": True, "status": self.server.manager.status(model_id)})
                return
            if rest.startswith("model/"):
                tail = rest[len("model/"):].split("/")
                if len(tail) != 2:
                    raise RemoteError("分片地址格式应为 /api/remote/model/<id>/<index>", 404)
                model_id = urllib.parse.unquote(tail[0])
                try:
                    index = int(tail[1])
                except ValueError:
                    raise RemoteError("分片索引必须是整数", 404)
                shard = self.server.manager.shard(model_id, index)
                self.server.manager.require_token(self.headers, query, model_id=model_id)
                stream_shard(self, shard, send_body=(method == "GET"))
                return
            raise RemoteError("未知接口", 404)
        except RemoteError as exc:
            self._error(exc)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            self.close_connection = True
        except Exception as exc:  # keep the remote listener alive
            try:
                self._json({"ok": False, "error": f"服务器内部错误: {exc}"}, 500)
            except Exception:
                pass

    # -- handlers ----------------------------------------------------------
    def _health(self, session: dict[str, Any] | None) -> None:
        payload: dict[str, Any] = {
            "ok": True,
            "service": "diskinfer-desktop-remote",
            "version": 1,
            "http_range": True,
            "token_required": bool(session and session.get("token")),
            "time": time.time(),
        }
        if session:
            base = self._base_url(session) or session["base_url"]
            payload.update({
                "serving": True,
                "model_id": session["id"],
                "port": session["port"],
                "lan_ips": list(session["lan_ips"]),
                "base_url": base,
                "manifest_url": f"{base}/api/remote/manifest/"
                                f"{urllib.parse.quote(session['id'], safe='')}",
            })
            try:
                entry = self.server.manager._entry(session["id"])
                info = self.server.manager._entry_info(entry)
                payload.update({
                    "model": info["name"],
                    "display_name": info["display_name"],
                    "arch": info["arch"],
                    "shard_count": info["shard_count"],
                    "total_size": info["total_size"],
                })
            except Exception:
                pass
        else:
            payload["serving"] = False
        self._json(payload)

    def _root(self, session: dict[str, Any] | None) -> None:
        payload: dict[str, Any] = {
            "ok": True,
            "service": "diskinfer-desktop-remote",
            "version": 1,
            "endpoints": {
                "health": "/health",
                "models": "/api/remote/models",
                "manifest": "/api/remote/manifest/<id>",
                "shard": "/api/remote/model/<id>/<shardIndex>",
            },
            "token_required": bool(session and session.get("token")),
        }
        if session:
            base = self._base_url(session) or session["base_url"]
            payload["manifest_url"] = f"{base}/api/remote/manifest/{urllib.parse.quote(session['id'], safe='')}"
        self._json(payload)


def stream_shard(handler: Any, shard: dict[str, Any], *, send_body: bool) -> None:
    """Stream one shard file with HTTP Range semantics.

    Works with any ``BaseHTTPRequestHandler`` (the LAN listener and the local
    Web UI listener share this function).  Uses one private file descriptor per
    request and a constant 1 MiB buffer.
    """
    path = Path(shard["path"])
    try:
        st = path.stat()
    except OSError as exc:
        raise RemoteError(f"分片文件不可用: {exc}", 410) from exc
    size = int(st.st_size)
    if size <= 0:
        raise RemoteError("分片文件为空", 410)
    range_header = str(handler.headers.get("Range", "") or "")
    status = 200
    start, end = 0, size - 1
    if range_header:
        parsed = parse_range_header(range_header, size)
        if parsed == "unsatisfiable":
            body = b"416 Range Not Satisfiable\n"
            try:
                handler.send_response(416)
                handler.send_header("Content-Type", "text/plain; charset=utf-8")
                handler.send_header("Content-Range", f"bytes */{size}")
                handler.send_header("Content-Length", str(len(body)))
                handler.send_header("Accept-Ranges", "bytes")
                handler.send_header("Connection", "close")
                handler.end_headers()
                if send_body:
                    handler.wfile.write(body)
                    handler.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                pass
            finally:
                handler.close_connection = True
            return
        if isinstance(parsed, tuple):
            status = 206
            start, end = parsed
    length = end - start + 1 if size > 0 else 0
    etag = f'"{size:x}-{int(st.st_mtime_ns):x}"'
    raw_name = str(shard.get("name") or path.name)
    ascii_name = raw_name.encode("ascii", "replace").decode("ascii").replace('"', "'")
    disposition = f'attachment; filename="{ascii_name}"'
    try:
        quoted_name = urllib.parse.quote(raw_name, safe="")
        if quoted_name:
            disposition += f"; filename*=UTF-8''{quoted_name}"
    except Exception:
        pass
    try:
        handler.send_response(status)
        handler.send_header("Content-Type", "application/octet-stream")
        handler.send_header("Content-Length", str(length))
        handler.send_header("Accept-Ranges", "bytes")
        handler.send_header("Content-Disposition", disposition)
        handler.send_header("ETag", etag)
        handler.send_header("Last-Modified", handler.date_time_string(int(st.st_mtime)))
        handler.send_header("Cache-Control", "no-store")
        if status == 206:
            handler.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        if hasattr(handler, "_cors"):
            try:
                handler._cors()  # type: ignore[attr-defined]
            except Exception:
                pass
        handler.end_headers()
        if not send_body:
            return
        fd = os.open(path, os.O_RDONLY | getattr(os, "O_BINARY", 0))
        try:
            offset = start
            remaining = length
            while remaining > 0:
                chunk = _pread(fd, min(STREAM_CHUNK, remaining), offset)
                if not chunk:
                    break
                handler.wfile.write(chunk)
                offset += len(chunk)
                remaining -= len(chunk)
            handler.wfile.flush()
        finally:
            os.close(fd)
    except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, TimeoutError):
        try:
            handler.close_connection = True
        except Exception:
            pass
    except OSError:
        # Client vanished or disk hiccup mid-stream; headers are already sent.
        try:
            handler.close_connection = True
        except Exception:
            pass
