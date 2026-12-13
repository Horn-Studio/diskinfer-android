from __future__ import annotations

import json
import os
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.request
from collections import deque
from pathlib import Path
from typing import Any, Iterator

from .config import Config, LOG_DIR


def free_port(start: int, host: str = "127.0.0.1") -> int:
    for port in range(start, start + 200):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                s.bind((host, port))
                return port
            except OSError:
                continue
    raise RuntimeError("没有可用端口")


class EngineManager:
    def __init__(self, config: Config) -> None:
        self.config = config
        self.proc: subprocess.Popen | None = None
        self.port = 0
        self.model: dict[str, Any] | None = None
        self.cluster_args: list[str] = []
        self.lock = threading.RLock()
        self.logs: deque[dict[str, Any]] = deque(maxlen=4000)
        self._log_seq = 0
        self._reader: threading.Thread | None = None
        self.last_error = ""
        self.loaded_at = 0.0

    def _log(self, line: str, stream: str = "engine") -> None:
        line = line.rstrip("\r\n")
        if not line:
            return
        with self.lock:
            self._log_seq += 1
            self.logs.append({"id": self._log_seq, "t": time.time(), "stream": stream, "text": line})

    def logs_since(self, seq: int) -> list[dict[str, Any]]:
        with self.lock:
            return [x for x in self.logs if x["id"] > seq]

    def _read_pipe(self, pipe) -> None:
        try:
            for raw in iter(pipe.readline, b""):
                self._log(raw.decode("utf-8", "replace"))
        except Exception:
            pass

    def running(self) -> bool:
        return self.proc is not None and self.proc.poll() is None

    def state(self) -> dict[str, Any]:
        with self.lock:
            return {
                "running": self.running(),
                "port": self.port,
                "model": self.model,
                "cluster_args": self.cluster_args,
                "last_error": self.last_error,
                "loaded_at": self.loaded_at,
            }

    def _wait_health(self, timeout: float = 120.0) -> bool:
        deadline = time.time() + timeout
        url = f"http://127.0.0.1:{self.port}/health"
        while time.time() < deadline:
            if not self.running():
                return False
            try:
                with urllib.request.urlopen(url, timeout=1.0) as r:
                    if 200 <= r.status < 300:
                        return True
            except Exception:
                pass
            time.sleep(0.35)
        return False

    def start(
        self,
        model: dict[str, Any],
        *,
        cluster_args: list[str] | None = None,
        port: int | None = None,
        extra_env: dict[str, str] | None = None,
    ) -> dict[str, Any]:
        with self.lock:
            self.stop()
            engine = Path(str(self.config.get("engine_path", "")))
            if not engine.is_file():
                raise RuntimeError(f"找不到引擎: {engine}")
            path = Path(model.get("path", ""))
            if not path.is_file():
                raise RuntimeError(f"找不到模型: {path}")
            self.port = port or free_port(int(self.config.get("engine_api_port", 18080)))
            ctx = max(64, int(self.config.get("context", 2048)))
            ub = max(1, int(self.config.get("ubatch", 128)))
            threads = max(1, int(self.config.get("threads", os.cpu_count() or 4)))
            args = [
                str(engine), "--api-only",
                "-m", str(path),
                "-c", str(ctx),
                "-ub", str(ub),
                "-t", str(threads),
                "--host", "127.0.0.1",
                "--port", str(self.port),
            ]
            args.extend(cluster_args or [])
            env = os.environ.copy()
            arena = int(self.config.get("arena_mb", 0) or 0)
            if arena > 0:
                env["LLAMA_DISK_STREAM_MB"] = str(arena)
            if extra_env:
                env.update({str(k): str(v) for k, v in extra_env.items()})
            log_path = LOG_DIR / f"engine-{int(time.time())}.log"
            log_path.parent.mkdir(parents=True, exist_ok=True)
            self._log("$ " + subprocess.list2cmdline(args), "launcher")
            for key in sorted(env):
                if key.startswith("LLAMA_DISK_PLE_") or key in ("LLAMA_DISK_EXTRA_SHARDS", "LLAMA_MODEL_EXPLICIT_SPLITS"):
                    self._log(f"[env] {key}={env[key]}", "launcher")
            creation = 0
            if os.name == "nt":
                creation = subprocess.CREATE_NEW_PROCESS_GROUP  # type: ignore[attr-defined]
            self.proc = subprocess.Popen(
                args,
                cwd=str(engine.parent),
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                env=env,
                creationflags=creation,
                bufsize=0,
            )
            self.model = model
            self.cluster_args = list(cluster_args or [])
            self.last_error = ""
            self._reader = threading.Thread(target=self._read_pipe, args=(self.proc.stdout,), daemon=True)
            self._reader.start()
            # mirror logs to disk for the terminal window
            def mirror() -> None:
                pos = 0
                while self.running():
                    rows = self.logs_since(pos)
                    if rows:
                        with log_path.open("a", encoding="utf-8") as f:
                            for row in rows:
                                f.write(f"[{row['stream']}] {row['text']}\n")
                                pos = row["id"]
                    time.sleep(0.5)
            threading.Thread(target=mirror, daemon=True).start()
            if not self._wait_health(180 if cluster_args else 120):
                tail = "\n".join(x["text"] for x in self.logs_since(max(0, self._log_seq - 25)))
                self.last_error = "引擎启动失败或超时"
                self._log(tail, "error")
                self.stop()
                raise RuntimeError(self.last_error + (": " + tail[-800:] if tail else ""))
            self.loaded_at = time.time()
            self._log(f"引擎就绪: http://127.0.0.1:{self.port}", "launcher")
            return self.state()

    def stop(self) -> dict[str, Any]:
        with self.lock:
            p = self.proc
            self.proc = None
            self.port = 0
            self.model = None
            self.cluster_args = []
            self.loaded_at = 0.0
            if p is not None and p.poll() is None:
                try:
                    p.terminate()
                    p.wait(timeout=8)
                except Exception:
                    try:
                        p.kill()
                    except Exception:
                        pass
                self._log("引擎已停止", "launcher")
            return self.state()

    def _request(self, payload: dict[str, Any], stream: bool) -> urllib.request.Request:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        return urllib.request.Request(
            f"http://127.0.0.1:{self.port}/v1/chat/completions",
            data=body,
            headers={"Content-Type": "application/json"},
            method="POST",
        )

    def _payload(self, messages: list[dict[str, Any]], overrides: dict[str, Any] | None = None) -> dict[str, Any]:
        o = overrides or {}
        system = str(self.config.get("system_prompt", "") or "").strip()
        msgs = list(messages)
        if system and not any(m.get("role") == "system" for m in msgs):
            msgs.insert(0, {"role": "system", "content": system})
        return {
            "model": "local",
            "messages": msgs,
            "max_tokens": int(o.get("max_tokens", self.config.get("max_tokens", 512))),
            "temperature": float(o.get("temperature", self.config.get("temperature", 0.7))),
            "top_k": int(o.get("top_k", self.config.get("top_k", 40))),
            "top_p": float(o.get("top_p", self.config.get("top_p", 0.95))),
            "stream": True,
        }

    def chat_stream(self, messages: list[dict[str, Any]], overrides: dict[str, Any] | None = None) -> Iterator[dict[str, Any]]:
        if not self.running():
            raise RuntimeError("引擎未启动")
        req = self._request(self._payload(messages, overrides), True)
        try:
            with urllib.request.urlopen(req, timeout=600) as resp:
                for raw in resp:
                    line = raw.decode("utf-8", "replace").strip()
                    if not line.startswith("data:"):
                        continue
                    data = line[5:].strip()
                    if data == "[DONE]":
                        break
                    try:
                        obj = json.loads(data)
                    except Exception:
                        continue
                    choice = (obj.get("choices") or [{}])[0]
                    delta = choice.get("delta") or {}
                    text = delta.get("content") or ""
                    reasoning = delta.get("reasoning_content") or delta.get("reasoning") or ""
                    if text or reasoning:
                        yield {"type": "delta", "text": text, "reasoning": reasoning}
                    if choice.get("finish_reason"):
                        yield {"type": "finish", "reason": choice.get("finish_reason")}
                yield {"type": "done"}
        except urllib.error.HTTPError as e:
            try:
                detail = e.read().decode("utf-8", "replace")
            except Exception:
                detail = str(e)
            raise RuntimeError(f"引擎 HTTP {e.code}: {detail[:500]}") from e
