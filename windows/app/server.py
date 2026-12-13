from __future__ import annotations

import json
import os
import queue
import subprocess
import threading
import time
import urllib.parse
import uuid
import webbrowser
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

from .cluster import ClusterManager
from .config import ROOT, Config, LOG_DIR
from .engine import EngineManager
from .models import ModelStore
from .system import windows_theme
from .market import Downloads, search_hf, search_modelscope, modelscope_files
from .gateway import GatewayManager
from .remote import RemoteError, RemoteManager, qr_svg, stream_shard

WEB = ROOT / "web"


def _qr_png_bytes(data: str, scale: int = 8, border: int = 2) -> bytes:
    """Render a QR code as a small grayscale PNG (stdlib only)."""
    from .qrcodegen import QrCode

    qr = QrCode.encode_text(data, QrCode.Ecc.MEDIUM)
    n = qr.get_size()
    dim = (n + border * 2) * scale
    rows: list[bytes] = []
    for y in range(dim):
        row = bytearray()
        gy = y // scale - border
        for x in range(dim):
            gx = x // scale - border
            dark = 0 <= gx < n and 0 <= gy < n and qr.get_module(gx, gy)
            row.append(0 if dark else 255)
        rows.append(bytes(row))
    raw = b"".join(b"\x00" + r for r in rows)
    import zlib as _zlib
    compressed = _zlib.compress(raw, 9)

    def chunk(tag: bytes, payload: bytes) -> bytes:
        import binascii as _binascii
        import struct as _struct
        body = tag + payload
        return _struct.pack(">I", len(payload)) + body + _struct.pack(">I", _binascii.crc32(body) & 0xFFFFFFFF)

    import struct as _struct
    ihdr = _struct.pack(">IIBBBBB", dim, dim, 8, 0, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", compressed) + chunk(b"IEND", b"")


class WorkerProcess:
    def __init__(self, config: Config) -> None:
        self.config = config
        self.proc: subprocess.Popen | None = None
        self.lock = threading.RLock()
        self.logs: list[str] = []
        self.start_layer = 0
        self.end_layer = 0
        self.error = ""

    def running(self) -> bool:
        return self.proc is not None and self.proc.poll() is None

    def start(self, model: dict[str, Any], port: int, start: int, end: int, next_host: str, next_port: int,
              extra_env: dict[str, str] | None = None) -> None:
        with self.lock:
            self.stop()
            engine = Path(str(self.config.get("engine_path", "")))
            if not engine.is_file():
                raise RuntimeError("找不到 Windows 引擎")
            args = [
                str(engine), "--api-only", "-m", str(model.get("path", "")),
                "-c", str(max(64, int(self.config.get("context", 2048)))),
                "-ub", str(max(1, int(self.config.get("ubatch", 128)))),
                "-t", str(max(1, int(self.config.get("threads", 4)))),
                "--cluster-worker", str(port),
                "--cluster-start", str(start),
                "--cluster-end", str(end),
            ]
            if next_host and next_port:
                args += ["--cluster-next", f"{next_host}:{next_port}"]
            env = os.environ.copy()
            arena = int(self.config.get("arena_mb", 0) or 0)
            if arena > 0:
                env["LLAMA_DISK_STREAM_MB"] = str(arena)
            if extra_env:
                env.update({str(k): str(v) for k, v in extra_env.items()})
                for key in sorted(extra_env):
                    if key.startswith("LLAMA_DISK_PLE_") or key in ("LLAMA_DISK_EXTRA_SHARDS", "LLAMA_MODEL_EXPLICIT_SPLITS"):
                        self.logs.append(f"[env] {key}={extra_env[key]}")
            creation = subprocess.CREATE_NEW_PROCESS_GROUP if os.name == "nt" else 0  # type: ignore[attr-defined]
            self.start_layer, self.end_layer = start, end
            self.error = ""
            self.proc = subprocess.Popen(
                args, cwd=str(engine.parent), stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                env=env, creationflags=creation,
            )
            threading.Thread(target=self._reader, args=(self.proc,), daemon=True).start()

    def _reader(self, proc: subprocess.Popen) -> None:
        try:
            for raw in iter(proc.stdout.readline, b""):
                line = raw.decode("utf-8", "replace").rstrip()
                if line:
                    self.logs.append(line)
                    del self.logs[:-300]
        except Exception:
            pass

    def stop(self) -> None:
        with self.lock:
            p, self.proc = self.proc, None
            if p and p.poll() is None:
                try:
                    p.terminate()
                    p.wait(timeout=6)
                except Exception:
                    try:
                        p.kill()
                    except Exception:
                        pass

    def state(self) -> dict[str, Any]:
        return {
            "running": self.running(),
            "start": self.start_layer,
            "end": self.end_layer,
            "error": self.error,
            "logs": self.logs[-30:],
        }


class App:
    def __init__(self) -> None:
        self.config = Config()
        self.models = ModelStore(self.config)
        self.engine = EngineManager(self.config)
        self.worker = WorkerProcess(self.config)
        self.cluster = ClusterManager(
            self.config,
            start_master_engine=self.start_master_engine,
            stop_master_engine=self.stop_master_engine,
            start_worker_engine=self.start_worker_engine,
            stop_worker_engine=self.stop_worker_engine,
            on_model_received=self.on_model_received,
        )
        self.lock = threading.RLock()
        self._api_log = []
        self.started_at = time.time()

    def backend_info(self) -> dict[str, Any]:
        import platform
        import sys

        return {
            "pid": os.getpid(),
            "python": sys.version.split()[0],
            "executable": sys.executable,
            "platform": platform.platform(),
            "cwd": str(ROOT),
            "config_path": str(self.config.path),
            "logs_dir": str(LOG_DIR),
            "engine_path": str(self.config.get("engine_path", "")),
            "web_port": int(self.config.get("web_port", 8765)),
            "started_at": float(self.started_at),
            "state_path": str(LOG_DIR.parent / "config.json"),
            "engine_running": self.engine.running(),
            "worker_running": self.worker.running(),
        }

    # callbacks ---------------------------------------------------------------
    def selected_model(self) -> dict[str, Any]:
        m = self.models.get()
        if not m:
            raise RuntimeError("请先选择模型")
        return m

    def start_master_engine(self, host: str, port: int, split: int,
                            extra_env: dict[str, str] | None = None) -> None:
        def run() -> None:
            try:
                time.sleep(2.0)
                m = self.selected_model()
                args = ["--cluster-master", f"{host}:{port}", "--cluster-split", str(split)]
                self.engine.start(m, cluster_args=args, extra_env=extra_env)
                self.cluster._set(message=f"主设备引擎已启动，分界 {split}，连接 {host}:{port}")
                self.cluster._set(monitor=True)
            except Exception as e:
                self.cluster._set(message=f"主设备引擎失败: {e}")
        threading.Thread(target=run, daemon=True).start()

    def stop_master_engine(self) -> None:
        self.engine.stop()

    def start_worker_engine(self, port: int, start: int, end: int, next_host: str, next_port: int,
                            extra_env: dict[str, str] | None = None) -> None:
        def run() -> None:
            try:
                m = self.selected_model()
                self.worker.start(m, port, start, end, next_host, next_port, extra_env)
                self.cluster._set(monitor=True, message=f"Windows worker 已启动层 {start}..{end}")
            except Exception as e:
                self.cluster._set(message=f"Windows worker 启动失败: {e}")
        threading.Thread(target=run, daemon=True).start()

    def stop_worker_engine(self) -> None:
        self.worker.stop()

    def on_model_received(self, path: Path, arch: str) -> None:
        try:
            item = self.models.register_file(path, arch)
            self.cluster._set(message=f"收到模型并已选中: {item['file']}")
        except Exception as e:
            self.cluster._set(message=f"收到模型但登记失败: {e}")

    # state ------------------------------------------------------------------
    def state(self) -> dict[str, Any]:
        models = self.models.scan()
        return {
            "config": self.config.public(),
            "engine": self.engine.state(),
            "worker": self.worker.state(),
            "cluster": self.cluster.snapshot(),
            "models": models,
            "selected": self.models.get(),
            "system": windows_theme(),
            "gateway": GATEWAY.snapshot(),
            "remote": REMOTE.snapshot(),
            "server_time": time.time(),
        }


APP = App()
MARKET_DOWNLOADS = Downloads(lambda: APP.config.get("model_dir", "F:/Diskinfer/models"))
GATEWAY = GatewayManager(APP.config)
REMOTE = RemoteManager(APP.config)


class Handler(BaseHTTPRequestHandler):
    server_version = "HornStudio/1.0"

    def log_message(self, fmt, *args) -> None:
        pass

    def _json(self, obj: Any, status: int = 200) -> None:
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def _body(self) -> dict[str, Any]:
        n = int(self.headers.get("Content-Length", "0") or 0)
        if n <= 0:
            return {}
        try:
            return json.loads(self.rfile.read(n).decode("utf-8"))
        except Exception:
            return {}

    def _error(self, exc: Exception, status: int = 500) -> None:
        if isinstance(exc, RemoteError):
            status = exc.status
        self._json({"ok": False, "error": str(exc)}, status)

    def _remote_stream(self, send_body: bool) -> None:
        """Serve GET/HEAD /api/remote/model/<id>/<shardIndex> on the UI port."""
        parsed = urllib.parse.urlparse(self.path)
        rest = parsed.path[len("/api/remote/model/"):]
        parts = rest.split("/")
        if len(parts) != 2:
            raise RemoteError("分片地址格式应为 /api/remote/model/<id>/<index>", 404)
        model_id = urllib.parse.unquote(parts[0])
        try:
            index = int(parts[1])
        except ValueError:
            raise RemoteError("分片索引必须是整数", 404)
        query = urllib.parse.parse_qs(parsed.query)
        REMOTE.require_token(self.headers, query, model_id=model_id)
        shard = REMOTE.shard(model_id, index)
        stream_shard(self, shard, send_body=send_body)

    def do_HEAD(self) -> None:
        path = urllib.parse.urlparse(self.path).path
        try:
            if path.startswith("/api/remote/model/"):
                self._remote_stream(False)
                return
            if path in ("/health", "/api/remote/models"):
                self._json({"ok": True, "time": time.time()})
                return
            self._json({"ok": False, "error": "not found"}, 404)
        except Exception as e:
            self._error(e)

    def _gateway_proxy(self, method: str, body: bytes = b"") -> None:
        import http.client
        target = GATEWAY._base() + self.path
        headers = {k: v for k, v in self.headers.items()
                   if k.lower() in ("content-type", "authorization", "anthropic-version", "x-api-key", "accept")}
        req = urllib.request.Request(target, data=body if method != "GET" else None, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=300) as r:
                self.send_response(r.status)
                for k, v in r.headers.items():
                    if k.lower() in ("transfer-encoding", "connection", "content-length", "content-encoding"):
                        continue
                    self.send_header(k, v)
                self.send_header("Connection", "close")
                self.end_headers()
                while True:
                    chunk = r.read(65536)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    self.wfile.flush()
        except urllib.error.HTTPError as e:
            payload = e.read()
            self.send_response(e.code)
            self.send_header("Content-Type", e.headers.get("Content-Type", "application/json"))
            self.send_header("Content-Length", str(len(payload)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(payload)
        except Exception as e:
            self._json({"ok": False, "error": f"New API 网关不可用: {e}"}, 502)
        finally:
            self.close_connection = True

    def do_GET(self) -> None:
        path = urllib.parse.urlparse(self.path).path
        try:
            if path.startswith("/v1/") and GATEWAY.enabled() and GATEWAY.running():
                self._gateway_proxy("GET")
                return
            if path == "/api/state":
                self._json({"ok": True, **APP.state()})
            elif path == "/health":
                self._json({"ok": True, "engine": APP.engine.running(), "time": time.time()})
            elif path == "/api/system":
                self._json({"ok": True, "system": windows_theme()})
            elif path == "/api/backend/info":
                self._json({"ok": True, "backend": APP.backend_info()})
            elif path == "/api/gateway/status":
                self._json({"ok": True, "gateway": GATEWAY.snapshot()})
            elif path == "/api/gateway/channels":
                try:
                    self._json({"ok": True, "channels": GATEWAY.channels()})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)}, 502)
            elif path == "/api/gateway/tokens":
                try:
                    self._json({"ok": True, "tokens": GATEWAY.tokens()})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)}, 502)
            elif path == "/api/gateway/token-key":
                try:
                    qs = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
                    self._json({"ok": True, "key": GATEWAY.token_key(int((qs.get("id") or ["0"])[0]))})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)}, 502)
            elif path == "/v1/models":
                self._v1_models()
            elif path == "/api/models":
                self._json({"ok": True, "models": APP.models.scan(), "selected": APP.models.get()})
            elif path == "/api/cluster":
                self._json({"ok": True, "cluster": APP.cluster.snapshot()})
            elif path == "/api/logs":
                seq = int(urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query).get("since", ["0"])[0])
                self._json({"ok": True, "logs": APP.engine.logs_since(seq)})
            elif path == "/api/worker/logs":
                self._json({"ok": True, "worker": APP.worker.state()})
            elif path == "/api/market/search":
                qs = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
                q = (qs.get("q") or [""])[0].strip()
                source = (qs.get("source") or ["modelscope"])[0]
                quant = (qs.get("quant") or [""])[0].upper()
                sort = (qs.get("sort") or ["downloads"])[0]
                if not q:
                    self._json({"ok": True, "results": []})
                    return
                if source == "hf":
                    results = search_hf(q, False)
                elif source == "hf-mirror":
                    results = search_hf(q, True)
                else:
                    results = search_modelscope(q)
                if quant:
                    results = [x for x in results if quant in " ".join(x.get("tags", [])).upper() or quant in str(x.get("name", "")).upper()]
                if sort == "size":
                    results.sort(key=lambda x: -(x.get("size") or 0))
                elif sort == "name":
                    results.sort(key=lambda x: str(x.get("name") or "").lower())
                else:
                    results.sort(key=lambda x: -(x.get("downloads") or 0))
                self._json({"ok": True, "results": results})
            elif path == "/api/market/downloads":
                self._json({"ok": True, "downloads": MARKET_DOWNLOADS.snapshot()})
            elif path == "/api/market/files":
                qs = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
                repo = (qs.get("repo") or [""])[0]
                source = (qs.get("source") or ["modelscope"])[0]
                if source == "modelscope":
                    files = modelscope_files(repo)
                else:
                    files = []
                self._json({"ok": True, "files": files})
            elif path == "/api/market/download":
                item = dict(body or {})
                if not item.get("download_url"):
                    name = item.get("filename") or ""
                    files = item.get("files") or []
                    if not name and files:
                        name = files[0].get("filename", "")
                    if name:
                        repo = item.get("repo") or item.get("id") or ""
                        src = item.get("source", "hf")
                        if src in ("hf", "hf-mirror"):
                            base = "https://hf-mirror.com" if src == "hf-mirror" else "https://huggingface.co"
                            item["download_url"] = f"{base}/{repo}/resolve/main/{name}"
                        elif src == "modelscope":
                            mf = modelscope_files(repo)
                            chosen = None
                            if name:
                                chosen = next((f for f in mf if f["filename"] == name), None)
                            if not chosen and mf:
                                chosen = mf[0]
                                name = chosen["filename"]
                            if chosen:
                                item["download_url"] = chosen["url"]
                                item["filename"] = name
                                item["size"] = chosen.get("size", 0)
                            else:
                                raise RuntimeError("没有找到可下载的 GGUF 文件")
                        item["filename"] = name
                self._json({"ok": True, "downloads": [MARKET_DOWNLOADS.add(item)] + MARKET_DOWNLOADS.snapshot()})
            elif path == "/api/market/cancel":
                tid = str((body or {}).get("id", ""))
                MARKET_DOWNLOADS.cancel(tid)
                self._json({"ok": True, "downloads": MARKET_DOWNLOADS.snapshot()})
            elif path == "/api/remote/models":
                self._json({"ok": True, "models": REMOTE.public_models()})
            elif path == "/api/remote/qr.png":
                qs = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
                data = (qs.get("data") or [""])[0]
                try:
                    scale = max(2, min(20, int((qs.get("scale") or ["8"])[0] or 8)))
                    border = max(0, min(8, int((qs.get("border") or ["2"])[0] or 2)))
                except ValueError:
                    raise RemoteError("二维码参数不合法", 400)
                png = _qr_png_bytes(data, scale, border)
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "image/png")
                self.send_header("Content-Length", str(len(png)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                if self.command != "HEAD":
                    self.wfile.write(png)
            elif path == "/api/remote/qr":
                qs = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
                data = (qs.get("data") or [""])[0]
                try:
                    scale = int((qs.get("scale") or ["6"])[0] or 6)
                    border = int((qs.get("border") or ["2"])[0] or 2)
                except ValueError:
                    raise RemoteError("二维码参数不合法", 400)
                svg = qr_svg(data, scale, border).encode("utf-8")
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "image/svg+xml; charset=utf-8")
                self.send_header("Content-Length", str(len(svg)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                if self.command != "HEAD":
                    self.wfile.write(svg)
            elif path.startswith("/api/remote/status/"):
                model_id = urllib.parse.unquote(path[len("/api/remote/status/"):])
                self._json({"ok": True, "status": REMOTE.status(model_id)})
            elif path.startswith("/api/remote/manifest/"):
                model_id = urllib.parse.unquote(path[len("/api/remote/manifest/"):])
                qs = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
                REMOTE.require_token(self.headers, qs)
                self._json(REMOTE.manifest(model_id))
            elif path.startswith("/api/remote/model/"):
                self._remote_stream(True)
            elif path == "/api/chat/stream":
                self._json({"ok": False, "error": "请用 POST"}, 405)
            else:
                self._static(path)
        except Exception as e:
            self._error(e)

    def _static(self, path: str) -> None:
        if path in ("", "/"):
            path = "/index.html"
        target = (WEB / path.lstrip("/")).resolve()
        if not str(target).startswith(str(WEB.resolve())) or not target.is_file():
            self.send_error(404)
            return
        ctype = {
            ".html": "text/html; charset=utf-8", ".css": "text/css; charset=utf-8",
            ".js": "application/javascript; charset=utf-8", ".svg": "image/svg+xml",
            ".png": "image/png", ".woff2": "font/woff2", ".json": "application/json",
        }.get(target.suffix.lower(), "application/octet-stream")
        data = target.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self) -> None:
        path = urllib.parse.urlparse(self.path).path
        try:
            body = b""
            if path.startswith("/v1/") and GATEWAY.enabled() and GATEWAY.running():
                n = int(self.headers.get("Content-Length", "0") or 0)
                body = self.rfile.read(n) if n > 0 else b""
                self._gateway_proxy("POST", body)
                return
            body = self._body()
            if path == "/api/gateway/start":
                try:
                    g = GATEWAY.start()
                    m = APP.selected_model() or {}
                    if APP.engine.running() and m:
                        try:
                            GATEWAY.sync_local_channel(int(APP.config.get("engine_api_port", 18080)),
                                                       [str(m.get("name") or m.get("file") or "horn-local")])
                        except Exception:
                            pass
                    self._json({"ok": True, "gateway": g})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)}, 500)
            elif path == "/api/gateway/stop":
                self._json({"ok": True, "gateway": GATEWAY.stop()})
            elif path == "/api/gateway/setup":
                try:
                    self._json({"ok": True, "admin": GATEWAY.ensure_admin(), "gateway": GATEWAY.snapshot()})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)}, 500)
            elif path == "/api/gateway/channel":
                try:
                    if body.get("delete"):
                        r = GATEWAY.delete_channel(int(body["id"]))
                    else:
                        r = GATEWAY.add_channel(str(body.get("name") or "channel"),
                                                str(body.get("base_url") or ""),
                                                str(body.get("key") or ""),
                                                [x.strip() for x in str(body.get("models") or "").split(",") if x.strip()],
                                                int(body.get("type") or 1),
                                                str(body.get("group") or "default"),
                                                int(body.get("priority") or 0))
                    self._json({"ok": True, "result": r})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)}, 500)
            elif path == "/api/gateway/token":
                try:
                    if body.get("delete"):
                        r = GATEWAY.delete_token(int(body["id"]))
                    else:
                        r = GATEWAY.add_token(str(body.get("name") or "token"),
                                              int(body.get("remain_quota") or 0),
                                              bool(body.get("unlimited", True)),
                                              int(body.get("expired_time") or -1),
                                              [x.strip() for x in str(body.get("model_limits") or "").split(",") if x.strip()],
                                              str(body.get("group") or "default"),
                                              str(body.get("allow_ips") or ""))
                    self._json({"ok": True, "result": r})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)}, 500)
            elif path == "/api/gateway/self-use":
                try:
                    r = GATEWAY.set_self_use(bool(body.get("enabled", True)))
                    self._json({"ok": True, "result": r})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)}, 500)
            elif path == "/api/gateway/sync-local":
                try:
                    m = APP.selected_model() or {}
                    models = [str(m.get("name") or m.get("file") or "horn-local")]
                    r = GATEWAY.sync_local_channel(int(APP.config.get("engine_api_port", 18080)), models)
                    self._json({"ok": True, "result": r})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)}, 500)
            elif path == "/v1/chat/completions":
                self._v1_chat(body)
            elif path == "/api/models/open-dir":
                try:
                    os.startfile(str(APP.config.get("model_dir", "")))
                    self._json({"ok": True})
                except Exception as e:
                    self._json({"ok": False, "error": str(e)}, 500)
            elif path == "/api/models/scan":
                self._json({"ok": True, "models": APP.models.scan()})
            elif path == "/api/models/import":
                item = APP.models.add_path(str(body.get("path", "")))
                self._json({"ok": True, "model": item})
            elif path == "/api/models/select":
                item = APP.models.select(str(body.get("id", "")))
                self._json({"ok": True, "model": item})
            elif path == "/api/models/remove":
                path_ = str(body.get("path", ""))
                models = [m for m in APP.config.get("models", []) if m.get("path") != path_]
                APP.config.update({"models": models})
                self._json({"ok": True, "models": models})
            elif path == "/api/config":
                APP.config.update(body or {})
                self._json({"ok": True, "config": APP.config.public()})
            elif path == "/api/engine/load":
                m = APP.models.get(str(body.get("id", "")))
                if not m:
                    raise RuntimeError("请先选择模型")
                APP.engine.start(m)
                try:
                    if GATEWAY.running():
                        GATEWAY.sync_local_channel(int(APP.config.get("engine_api_port", 18080)),
                                                   [str(m.get("name") or m.get("file") or "horn-local")])
                except Exception:
                    pass
                self._json({"ok": True, "engine": APP.engine.state()})
            elif path == "/api/engine/unload":
                self._json({"ok": True, "engine": APP.engine.stop()})
            elif path == "/api/cluster/discover":
                self._json({"ok": True, "found": APP.cluster.discover()})
            elif path == "/api/cluster/master":
                self._json({"ok": True, "cluster": APP.cluster.start_master(
                    str(body.get("group", "")), int(body.get("port", 0) or 3249))})
            elif path == "/api/cluster/worker":
                self._json({"ok": True, "cluster": APP.cluster.join_master(
                    str(body.get("host", "")), int(body.get("port", 3249) or 3249),
                    str(body.get("code", "")))})
            elif path == "/api/cluster/stop":
                role = APP.cluster.state.get("role")
                if role == "master":
                    self._json({"ok": True, "cluster": APP.cluster.stop_master()})
                elif role == "worker":
                    self._json({"ok": True, "cluster": APP.cluster.stop_worker()})
                else:
                    self._json({"ok": True, "cluster": APP.cluster.stop()})
            elif path == "/api/cluster/start":
                if APP.cluster.state.get("role") != "master":
                    raise RuntimeError("当前不是主设备")
                ple = bool(body.get("ple", False))
                model = APP.selected_model() if ple else None
                self._json({"ok": True, "cluster": APP.cluster.start_inference(
                    int(body.get("total_layers", 24) or 24), ple_model=model)})
            elif path == "/api/cluster/stop-inference":
                self._json({"ok": True, "cluster": APP.cluster.stop_inference()})
            elif path == "/api/cluster/distribute":
                m = APP.selected_model()
                self._json({"ok": True, "cluster": APP.cluster.distribute(
                    Path(m["path"]), str(m.get("arch", "")))})
            elif path == "/api/cluster/distribute-shard":
                m = APP.selected_model()
                split = int(body.get("split", 0) or 0) or None
                self._json({"ok": True, "cluster": APP.cluster.distribute_shard(
                    Path(m["path"]), split, str(m.get("arch", "")))})
            elif path == "/api/chat/stream":
                self._chat_stream(body)
            elif path == "/api/remote/add":
                paths: list[str] = []
                raw_paths = body.get("paths")
                if isinstance(raw_paths, list):
                    paths.extend(str(x) for x in raw_paths if str(x or "").strip())
                single_path = str(body.get("path") or "").strip()
                if single_path:
                    if single_path not in paths:
                        paths.append(single_path)
                if not paths:
                    raise RemoteError("请提供 path（单个文件）或 paths（批量）", 400)
                display = str(body.get("display_name") or "").strip()
                models, errors = REMOTE.add_paths(paths, display_name=display if len(paths) == 1 else "")
                if len(paths) == 1:
                    self._json({"ok": True, "id": models[0]["id"], "model": models[0], "errors": errors})
                else:
                    self._json({
                        "ok": True,
                        "ids": [m["id"] for m in models],
                        "models": models,
                        "added": len(models),
                        "errors": errors,
                    })
            elif path == "/api/remote/remove":
                data = REMOTE.remove(str(body.get("id") or ""))
                self._json({"ok": True, **data})
            elif path == "/api/remote/split":
                try:
                    shard_mb = int(float(body.get("shard_mb") or 2048))
                except (TypeError, ValueError):
                    raise RemoteError("shard_mb 必须是数字", 400)
                result = REMOTE.split(str(body.get("id") or ""), shard_mb, str(body.get("out_dir") or ""))
                self._json({"ok": True, **result})
            elif path == "/api/remote/start":
                try:
                    port = int(body.get("port") or 0)
                except (TypeError, ValueError):
                    raise RemoteError("port 必须是数字", 400)
                self._json(REMOTE.start(str(body.get("id") or ""), port, str(body.get("token") or "")))
            elif path == "/api/remote/stop":
                self._json(REMOTE.stop(str(body.get("id") or "")))
            elif path == "/api/remote/pick-file":
                self._json(REMOTE.pick_files())
            else:
                self._json({"ok": False, "error": "未知接口"}, 404)
        except Exception as e:
            self._error(e)

    def _api_check(self) -> bool:
        cfg = APP.config
        if not cfg.get("api_enabled", False):
            self._json({"ok": False, "error": "API 未启用"}, 503)
            return False
        key = str(cfg.get("api_key", "") or "")
        if key:
            auth = str(self.headers.get("Authorization", "") or "")
            if auth != "Bearer " + key:
                self._json({"ok": False, "error": "未授权"}, 401)
                return False
        return True

    def _v1_models(self) -> None:
        if not self._api_check():
            return
        items = []
        for m in APP.models.scan():
            items.append({"id": m.get("id"), "object": "model", "owned_by": "horn-studio",
                          "name": m.get("name"), "path": m.get("path"), "arch": m.get("arch")})
        self._json({"object": "list", "data": items})

    def _v1_chat(self, body: dict[str, Any]) -> None:
        if not self._api_check():
            return
        engine = APP.engine
        if not engine.running():
            self._json({"ok": False, "error": "引擎未启动"}, 503)
            return
        messages = body.get("messages") or []
        if not isinstance(messages, list):
            self._json({"ok": False, "error": "messages 必须是数组"}, 400)
            return
        opts = {
            "max_tokens": body.get("max_tokens", body.get("max_completion_tokens", 512)),
            "temperature": body.get("temperature", 0.7),
            "top_k": body.get("top_k", 40),
            "top_p": body.get("top_p", 0.95),
        }
        model_name = body.get("model") or "horn-studio"
        cid = "chatcmpl-" + uuid.uuid4().hex[:20]
        created = int(time.time())
        if not body.get("stream", False):
            try:
                text = ""
                reasoning = ""
                for ev in engine.chat_stream(messages, opts):
                    if ev.get("type") == "delta":
                        text += ev.get("text") or ""
                        reasoning += ev.get("reasoning") or ""
                msg = {"role": "assistant", "content": text}
                if reasoning:
                    msg["reasoning_content"] = reasoning
                self._json({
                    "id": cid, "object": "chat.completion", "created": created, "model": model_name,
                    "choices": [{"index": 0, "message": msg, "finish_reason": "stop"}],
                    "usage": {"prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0},
                })
            except Exception as e:
                self._json({"ok": False, "error": str(e)}, 500)
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.close_connection = True
        self.end_headers()
        try:
            for ev in engine.chat_stream(messages, opts):
                if ev.get("type") == "delta":
                    delta = {}
                    if ev.get("content") or ev.get("text"):
                        delta["content"] = ev.get("text") or ev.get("content")
                    if ev.get("reasoning"):
                        delta["reasoning_content"] = ev.get("reasoning")
                    if not delta:
                        continue
                    chunk = {"id": cid, "object": "chat.completion.chunk", "created": created,
                             "model": model_name,
                             "choices": [{"index": 0, "delta": delta, "finish_reason": None}]}
                    self.wfile.write(("data: " + json.dumps(chunk, ensure_ascii=False) + "\n\n").encode("utf-8"))
                    self.wfile.flush()
            final = {"id": cid, "object": "chat.completion.chunk", "created": created, "model": model_name,
                     "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]}
            self.wfile.write(("data: " + json.dumps(final, ensure_ascii=False) + "\n\ndata: [DONE]\n\n").encode("utf-8"))
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            return
        finally:
            try:
                self.connection.shutdown(2); self.connection.close()
            except Exception:
                pass

    def _chat_stream(self, body: dict[str, Any]) -> None:
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.send_header("X-Accel-Buffering", "no")
        self.close_connection = True
        self.end_headers()

        def write(obj: dict[str, Any]) -> None:
            self.wfile.write(("data: " + json.dumps(obj, ensure_ascii=False) + "\n\n").encode("utf-8"))
            self.wfile.flush()

        try:
            messages = body.get("messages") or []
            for event in APP.engine.chat_stream(messages, body.get("settings") or {}):
                write(event)
        except (BrokenPipeError, ConnectionResetError):
            return
        except Exception as e:
            try:
                write({"type": "error", "error": str(e)})
            except Exception:
                pass
        finally:
            try:
                self.wfile.flush()
                self.connection.shutdown(2)
            except Exception:
                pass
            try:
                self.connection.close()
            except Exception:
                pass


def main() -> None:
    cfg = APP.config
    port = int(cfg.get("web_port", 8765))
    host = "0.0.0.0" if cfg.get("api_lan") else "127.0.0.1"
    srv = ThreadingHTTPServer((host, port), Handler)
    srv.daemon_threads = True
    print(f"Horn AI.Studio Windows web UI: http://127.0.0.1:{port}", flush=True)
    print("终端窗口保持打开可查看请求日志；关闭窗口即退出。", flush=True)
    threading.Timer(0.8, lambda: webbrowser.open(f"http://127.0.0.1:{port}")).start()
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()
        REMOTE.stop_all()
        APP.engine.stop()
        APP.worker.stop()
        APP.cluster.stop()
