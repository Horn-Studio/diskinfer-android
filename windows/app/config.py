from __future__ import annotations

import json
import os
import sys
import threading
from pathlib import Path
from typing import Any


def _app_root() -> Path:
    if getattr(sys, "frozen", False):
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parent.parent


ROOT = _app_root()
CONFIG_PATH = Path(os.environ.get("HORN_STUDIO_CONFIG", ROOT / "config.json"))
LOG_DIR = ROOT / "logs"
DEFAULT_MODEL_DIR = Path("F:/Diskinfer/models") if Path("F:/Diskinfer/models").exists() else ROOT / "models"

DEFAULTS: dict[str, Any] = {
    "model_dir": str(DEFAULT_MODEL_DIR),
    "onboarding_done": False,
    "engine_path": str(ROOT / "engine" / "disktui.exe"),
    "web_port": 8765,
    "engine_api_port": 18080,
    "context": 2048,
    "ubatch": 128,
    "threads": 8,
    "arena_mb": 0,
    "selected_model": "",
    "models": [],
    "system_prompt": "",
    "use_chat_template": True,
    "max_tokens": 512,
    "temperature": 0.7,
    "top_k": 40,
    "top_p": 0.95,
    "api_enabled": False,
    "api_key": "",
    "api_lan": False,
    "gateway_enabled": False,
    "gateway_port": 3001,
    "remote_share": [],
    "remote_port": 8765,
    "remote_token": "",
    "cluster": {
        "control_port": 3249,
        "code": "",
        "group_name": "Horn Studio 集群",
    },
}


def _merge(base: dict[str, Any], value: dict[str, Any]) -> dict[str, Any]:
    out = dict(base)
    for key, val in (value or {}).items():
        if isinstance(val, dict) and isinstance(out.get(key), dict):
            out[key] = _merge(out[key], val)
        else:
            out[key] = val
    return out


class Config:
    def __init__(self, path: Path = CONFIG_PATH) -> None:
        self.path = path
        self._lock = threading.RLock()
        self.data: dict[str, Any] = {}
        self.load()

    def load(self) -> dict[str, Any]:
        with self._lock:
            raw: dict[str, Any] = {}
            if self.path.exists():
                try:
                    raw = json.loads(self.path.read_text(encoding="utf-8"))
                except Exception:
                    raw = {}
            self.data = _merge(DEFAULTS, raw)
            self.data["model_dir"] = str(self.data.get("model_dir") or DEFAULTS["model_dir"])
            self._save_unlocked()
            return self.data

    def save(self) -> dict[str, Any]:
        with self._lock:
            self._save_unlocked()
            return self.data

    def _save_unlocked(self) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.data, ensure_ascii=False, indent=2), encoding="utf-8")
        tmp.replace(self.path)

    def get(self, key: str, default: Any = None) -> Any:
        with self._lock:
            return self.data.get(key, default)

    def update(self, patch: dict[str, Any]) -> dict[str, Any]:
        with self._lock:
            for key, val in (patch or {}).items():
                if key in {"models", "cluster"} and isinstance(val, dict):
                    self.data[key] = _merge(self.data.get(key, {}), val)
                else:
                    self.data[key] = val
            self._save_unlocked()
            return self.data

    def public(self) -> dict[str, Any]:
        with self._lock:
            out = json.loads(json.dumps(self.data, ensure_ascii=False))
            out.pop("api_key", None)
            out["config_path"] = str(self.path)
            return out
