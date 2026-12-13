from __future__ import annotations

import json
import os
import secrets
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.cookiejar import CookieJar
from pathlib import Path
from typing import Any

from .config import ROOT


class GatewayError(RuntimeError):
    pass


class GatewayManager:
    """Runs the official New API Go gateway and talks to its management API.

    Our React-style web UI is the only management console; New API's embedded
    web console is never exposed.  The relay endpoint is reverse proxied through
    this app so OpenAI and Anthropic clients use one local port.
    """

    def __init__(self, config) -> None:
        self.config = config
        self.dir = ROOT / "gateway"
        self.data_dir = self.dir / "data"
        self.exe = self.dir / "new-api.exe"
        self.proc: subprocess.Popen | None = None
        self.lock = threading.RLock()
        self.admin: dict[str, Any] = {}
        self.access_token = ""
        self.user_id = 0
        self.cookies = CookieJar()
        self._opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cookies))
        self.error = ""
        self.logs: list[str] = []
        self._log_thread = None
        self._load_admin()

    # ---------------------------------------------------------------- state
    def _cred_path(self) -> Path:
        return self.dir / "admin.json"

    def _load_admin(self) -> None:
        try:
            self.admin = json.loads(self._cred_path().read_text(encoding="utf-8"))
        except Exception:
            self.admin = {}

    def _save_admin(self) -> None:
        self.dir.mkdir(parents=True, exist_ok=True)
        self._cred_path().write_text(json.dumps(self.admin, ensure_ascii=False, indent=2), encoding="utf-8")

    def port(self) -> int:
        return int(self.config.get("gateway_port", 3001))

    def enabled(self) -> bool:
        return bool(self.config.get("gateway_enabled", False))

    def running(self) -> bool:
        return bool(self.proc and self.proc.poll() is None)

    def _base(self) -> str:
        return f"http://127.0.0.1:{self.port()}"

    def _req(self, path: str, method: str = "GET", body: dict | None = None,
             token: str | None = None, timeout: float = 15, raw: bool = False):
        data = None
        headers = {"Accept": "application/json", "User-Agent": "HornAI/1.0"}
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if self.user_id:
            headers["New-Api-User"] = str(self.user_id)
        req = urllib.request.Request(self._base() + path, data=data, headers=headers, method=method)
        with self._opener.open(req, timeout=timeout) as r:
            payload = r.read()
            if raw:
                return r.status, dict(r.headers), payload
            try:
                return json.loads(payload.decode("utf-8", "replace"))
            except Exception:
                return {"success": False, "message": payload.decode("utf-8", "replace")[:500]}

    def _append_log(self, line: str) -> None:
        self.logs.append(line.rstrip())
        if len(self.logs) > 2000:
            self.logs = self.logs[-1200:]

    # ---------------------------------------------------------------- process
    def _pipe(self) -> None:
        if not self.proc or not self.proc.stdout:
            return
        for raw in iter(self.proc.stdout.readline, b""):
            self._append_log("[new-api] " + raw.decode("utf-8", "replace").strip())

    def start(self) -> dict[str, Any]:
        with self.lock:
            if self.running():
                return self.snapshot()
            if not self.exe.is_file():
                raise GatewayError(f"New API 二进制不存在: {self.exe}")
            self.data_dir.mkdir(parents=True, exist_ok=True)
            env = dict(os.environ)
            env.update({
                "PORT": str(self.port()),
                "GIN_MODE": "release",
                "TZ": "Asia/Shanghai",
                "SESSION_SECRET": env.get("HORN_SESSION_SECRET", "horn-studio-local"),
            })
            # New API keeps SQLite in ./data relative to its working directory.
            self.error = ""
            self.proc = subprocess.Popen(
                [str(self.exe)], cwd=str(self.data_dir), env=env,
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            self._log_thread = threading.Thread(target=self._pipe, daemon=True)
            self._log_thread.start()
            self._wait_ready(25)
            self.config.update({"gateway_enabled": True})
            return self.snapshot()

    def _wait_ready(self, timeout: float) -> None:
        deadline = time.time() + timeout
        while time.time() < deadline:
            if self.proc and self.proc.poll() is not None:
                raise GatewayError(f"New API 退出码 {self.proc.returncode}: {self.logs[-5:]}")
            try:
                with socket.create_connection(("127.0.0.1", self.port()), timeout=1):
                    pass
                r = self._req("/api/status", timeout=3)
                if isinstance(r, dict):
                    return
            except Exception:
                time.sleep(.4)
        raise GatewayError("New API 启动超时")

    def stop(self) -> dict[str, Any]:
        with self.lock:
            p = self.proc
            self.proc = None
            if p and p.poll() is None:
                try:
                    p.terminate()
                    p.wait(timeout=8)
                except Exception:
                    try:
                        p.kill()
                    except Exception:
                        pass
            self.config.update({"gateway_enabled": False})
            return self.snapshot()

    # ---------------------------------------------------------------- setup
    def setup_status(self) -> dict[str, Any]:
        return self._req("/api/setup", timeout=5)

    def ensure_admin(self) -> dict[str, Any]:
        """Create the root account on first boot and return a management token."""
        if self.access_token:
            return {"username": self.admin.get("username", "root"), "has_token": True}
        st = self.setup_status()
        data = st.get("data") or {}
        username = str(self.admin.get("username") or "root")
        password = str(self.admin.get("password") or "")
        if not data.get("status"):
            if not password:
                password = "Horn-" + secrets.token_urlsafe(12)
            if not data.get("root_init"):
                r = self._req("/api/setup", "POST", {
                    "username": username[:12], "password": password,
                    "confirmPassword": password,
                    "SelfUseModeEnabled": True, "DemoSiteEnabled": False,
                }, timeout=30)
                if not r.get("success"):
                    raise GatewayError("New API 初始化失败: " + str(r.get("message") or r))
            self.admin = {"username": username[:12], "password": password}
            self._save_admin()
        if not self.admin.get("password"):
            raise GatewayError("New API 已完成初始化，但没有本地管理员密码；请删除 gateway/admin.json 后重建，或手动设置")
        login = self._req("/api/user/login", "POST", {
            "username": self.admin["username"], "password": self.admin["password"],
        }, timeout=20)
        data = (login.get("data") or {}) if isinstance(login, dict) else {}
        token = data.get("access_token") or ""
        # v0.9.x logs in with a session cookie; newer builds return an access token.
        if not token and not list(self.cookies):
            raise GatewayError("New API 登录失败: " + str(login.get("message") if isinstance(login, dict) else login))
        self.access_token = token
        self.user_id = int(data.get("id") or 1)
        return {"username": self.admin["username"], "has_token": bool(token or list(self.cookies)), "user_id": self.user_id}

    # ---------------------------------------------------------------- proxy
    def proxy(self, method: str, path: str, headers: dict[str, str], body: bytes):
        req = urllib.request.Request(self._base() + path, data=body if method != "GET" else None,
                                     headers={k: v for k, v in headers.items()
                                              if k.lower() in ("content-type", "authorization", "anthropic-version", "x-api-key", "accept")},
                                     method=method)
        return urllib.request.urlopen(req, timeout=300)

    # ---------------------------------------------------------------- management
    def _admin(self, path: str, method: str = "GET", body: dict | None = None) -> Any:
        self.ensure_admin()
        r = self._req(path, method, body, token=self.access_token, timeout=30)
        if isinstance(r, dict) and r.get("success") is False:
            raise GatewayError(str(r.get("message") or r))
        return r

    def channels(self) -> list[dict[str, Any]]:
        r = self._admin("/api/channel/?p=1&page_size=200")
        return ((r.get("data") or {}).get("items") or []) if isinstance(r, dict) else []

    def add_channel(self, name: str, base_url: str, key: str, models: list[str],
                    type_id: int = 1, group: str = "default", priority: int = 0) -> Any:
        channel = {"name": name, "type": type_id, "key": key, "base_url": base_url,
                   "models": ",".join(models), "group": group, "priority": priority,
                   "weight": 1, "status": 1}
        # v0.9.x wraps the channel object; newer builds accept the same shape.
        return self._admin("/api/channel/", "POST", {"mode": "single", "channel": channel})

    def delete_channel(self, cid: int) -> Any:
        return self._admin(f"/api/channel/{cid}", "DELETE")

    def tokens(self) -> list[dict[str, Any]]:
        r = self._admin("/api/token/?p=1&page_size=200")
        return ((r.get("data") or {}).get("items") or []) if isinstance(r, dict) else []

    def add_token(self, name: str, remain_quota: int = 0, unlimited: bool = True,
                  expired_time: int = -1, model_limits: list[str] | None = None,
                  group: str = "default", allow_ips: str = "") -> Any:
        body = {"name": name, "remain_quota": int(remain_quota),
                "unlimited_quota": bool(unlimited), "expired_time": int(expired_time),
                "model_limits_enabled": bool(model_limits),
                "model_limits": ",".join(model_limits or []),
                "group": group, "allow_ips": allow_ips}
        return self._admin("/api/token/", "POST", body)

    def delete_token(self, tid: int) -> Any:
        return self._admin(f"/api/token/{tid}", "DELETE")

    def set_option(self, key: str, value) -> Any:
        return self._admin("/api/option/", "PUT", {"key": key, "value": value})

    def set_self_use(self, enabled: bool = True) -> Any:
        return self.set_option("SelfUseModeEnabled", "true" if enabled else "false")

    def token_key(self, tid: int) -> str:
        r = self._admin(f"/api/token/{tid}/key", "POST", {})
        return str(((r or {}).get("data") or {}).get("key") or "")

    def sync_local_channel(self, engine_port: int, models: list[str]) -> Any:
        """Expose the local diskinfer OpenAI server as a New API channel."""
        if not self.running() or not models:
            return None
        name = "horn-local"
        existing = next((c for c in self.channels() if c.get("name") == name), None)
        if existing:
            body = dict(existing)
            body.update({"base_url": f"http://127.0.0.1:{engine_port}", "key": "horn-local",
                         "models": ",".join(models), "status": 1, "group": "default"})
            return self._admin("/api/channel/", "PUT", body)
        return self.add_channel(name, f"http://127.0.0.1:{engine_port}", "horn-local", models)

    def snapshot(self) -> dict[str, Any]:
        return {
            "running": self.running(), "enabled": self.enabled(), "port": self.port(),
            "admin": {"username": (self.admin or {}).get("username", ""), "configured": bool(self.admin.get("password"))},
            "error": self.error, "logs": self.logs[-60:],
        }
