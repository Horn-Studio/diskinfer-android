from __future__ import annotations

import json
import os
import re
import threading
import time
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any


HF_API = "https://huggingface.co/api/models"
HF_MIRROR = "https://hf-mirror.com"
MODELSCOPE_API = "https://modelscope.cn/openapi/v1/models"
MODELSCOPE_FILES = "https://modelscope.cn/api/v1/models/{repo}/repo/files?Revision=master&Root="
MODELSCOPE_FILE = "https://modelscope.cn/api/v1/models/{repo}/repo?Revision=master&FilePath={path}"
_HEADERS = {"User-Agent": "HornAI-Studio/1.0"}


def _get_json(url: str, timeout: int = 20) -> Any:
    req = urllib.request.Request(url, headers=_HEADERS)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8", "replace"))


def _quant_tags(name: str, tags: list[str]) -> list[str]:
    out = []
    for t in tags:
        m = re.search(r"(IQ\d|Q\d(?:_[A-Z0-9]+)*|F16|BF16|F32)", str(t), re.I)
        if m:
            out.append(m.group(1).upper())
    for m in re.finditer(r"(IQ\d|Q\d(?:_[A-Z0-9]+)*|F16|BF16|F32)", name, re.I):
        out.append(m.group(1).upper())
    seen, uniq = set(), []
    for x in out:
        if x not in seen:
            seen.add(x)
            uniq.append(x)
    return uniq[:8]


def search_hf(q: str, mirror: bool = False) -> list[dict[str, Any]]:
    base = HF_MIRROR if mirror else HF_API
    params = urllib.parse.urlencode({"search": q, "limit": 30, "sort": "downloads", "direction": "-1", "full": "true"})
    data = _get_json(f"{base}?{params}")
    if not isinstance(data, list):
        return []
    out = []
    for item in data:
        mid = str(item.get("id") or item.get("modelId") or "")
        if not mid:
            continue
        tags = [str(t) for t in (item.get("tags") or [])]
        gguf = bool(item.get("gguf")) or "gguf" in tags or "GGUF" in tags
        files = []
        for sib in item.get("siblings") or []:
            fn = str(sib.get("rfilename") or "")
            if fn.lower().endswith(".gguf"):
                size = 0
                lfs = sib.get("lfs") or {}
                if isinstance(lfs, dict):
                    size = int(lfs.get("size") or 0)
                if not size:
                    size = int(sib.get("size") or 0)
                files.append({"filename": fn, "size": size})
        files.sort(key=lambda x: (0 if re.search(r"Q4_K_M|Q5_K_M", x["filename"], re.I) else 1, x["filename"]))
        out.append({
            "id": mid,
            "name": mid.split("/")[-1],
            "repo": mid,
            "source": "hf",
            "tags": (["GGUF"] if gguf else []) + [t for t in tags if t in ("text-generation", "conversational", "vision", "audio")][:3] + _quant_tags(mid, tags),
            "description": (item.get("cardData") or {}).get("model_name") or item.get("pipeline_tag") or mid,
            "downloads": int(item.get("downloads") or 0),
            "likes": int(item.get("likes") or 0),
            "files": files,
            "download_url": "",
        })
    return out


def search_modelscope(q: str) -> list[dict[str, Any]]:
    try:
        data = _get_json(MODELSCOPE_API + "?" + urllib.parse.urlencode({
            "search": q, "page_number": 1, "page_size": 30,
        }))
    except Exception:
        return []
    items = ((data.get("data") or {}).get("models") or [])
    out = []
    for item in items:
        repo = str(item.get("id") or "")
        if not repo:
            continue
        tags = [str(t) for t in (item.get("tags") or [])]
        gguf = "library:gguf" in tags or "gguf" in repo.lower()
        out.append({
            "id": repo,
            "name": item.get("display_name") or repo.split("/")[-1],
            "repo": repo,
            "source": "modelscope",
            "tags": (["GGUF"] if gguf else []) + _quant_tags(repo, tags),
            "description": str(item.get("description") or item.get("display_name") or repo)[:240],
            "downloads": int(item.get("downloads") or 0),
            "likes": int(item.get("likes") or 0),
            "size": int(item.get("file_size") or 0),
            "params": int(item.get("params") or 0),
            "files": [],
            "download_url": "",
        })
    return out


def modelscope_files(repo: str) -> list[dict[str, Any]]:
    data = _get_json(MODELSCOPE_FILES.format(repo=urllib.parse.quote(repo, safe="/")))
    raw = ((data.get("Data") or {}).get("Files") or [])
    out = []
    for item in raw:
        path = str(item.get("Path") or "")
        if str(item.get("Type")) != "blob" or not path.lower().endswith(".gguf"):
            continue
        out.append({
            "filename": path,
            "size": int(item.get("Size") or 0),
            "sha256": str(item.get("Sha256") or ""),
            "url": MODELSCOPE_FILE.format(repo=urllib.parse.quote(repo, safe="/"), path=urllib.parse.quote(path, safe="")),
        })
    out.sort(key=lambda x: (0 if re.search(r"Q4_K_M|Q5_K_M|Q4_K_S", x["filename"], re.I) else 1, x["size"]))
    return out


class Downloads:
    def __init__(self, model_dir_getter):
        self._get_dir = model_dir_getter
        self._lock = threading.Lock()
        self._items: dict[str, dict[str, Any]] = {}
        self._cancel: set[str] = set()
        self._threads: dict[str, threading.Thread] = {}

    def snapshot(self) -> list[dict[str, Any]]:
        with self._lock:
            return [dict(x) for x in self._items.values()]

    def add(self, item: dict[str, Any]) -> dict[str, Any]:
        url = str(item.get("download_url") or "")
        filename = str(item.get("filename") or item.get("name") or "model.gguf")
        if not filename.lower().endswith(".gguf"):
            filename += ".gguf"
        if not url:
            raise ValueError("缺少下载地址，请先选择具体 GGUF 文件")
        dst_dir = Path(self._get_dir()) / "market"
        dst_dir.mkdir(parents=True, exist_ok=True)
        dst = dst_dir / filename
        tid = uuid.uuid4().hex[:12]
        task = {"id": tid, "name": item.get("name") or filename, "file": filename, "url": url,
                "dest": str(dst), "progress": 0.0, "status": "等待下载", "error": "", "size": 0,
                "received": 0, "created": time.time()}
        with self._lock:
            self._items[tid] = task
        t = threading.Thread(target=self._run, args=(tid, dst, url), daemon=True)
        self._threads[tid] = t
        t.start()
        return dict(task)

    def cancel(self, tid: str) -> bool:
        with self._lock:
            if tid not in self._items:
                return False
            self._cancel.add(tid)
            self._items[tid]["status"] = "已取消"
        return True

    def _set(self, tid: str, **kw) -> None:
        with self._lock:
            if tid in self._items:
                self._items[tid].update(kw)

    def _progress(self, tid: str, received: int, total: int) -> None:
        p = received / total if total else 0.0
        self._set(tid, received=received, size=total, progress=min(.999, p), status=f"下载中 {p*100:.0f}%")

    def _run(self, tid: str, dst: Path, url: str) -> None:
        part = dst.with_suffix(dst.suffix + ".part")
        exist = part.stat().st_size if part.exists() else 0
        headers = dict(_HEADERS)
        if exist:
            headers["Range"] = f"bytes={exist}-"
        try:
            req = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(req, timeout=30) as r:
                total = int(r.headers.get("Content-Length") or 0) + exist
                self._set(tid, size=total, status="下载中")
                mode = "ab" if exist and r.status == 206 else "wb"
                if mode == "wb":
                    exist = 0
                received = exist
                with part.open(mode) as f:
                    while True:
                        if tid in self._cancel:
                            self._set(tid, status="已取消")
                            return
                        chunk = r.read(1 << 20)
                        if not chunk:
                            break
                        f.write(chunk)
                        received += len(chunk)
                        self._progress(tid, received, total)
            os.replace(part, dst)
            self._set(tid, progress=1.0, status="完成", received=dst.stat().st_size, size=dst.stat().st_size)
        except Exception as e:
            self._set(tid, status="失败", error=str(e))
