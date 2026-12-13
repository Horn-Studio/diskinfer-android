from __future__ import annotations

import base64
import hashlib
import json
import os
import socket
import struct
import threading
import time
import uuid
from pathlib import Path
from typing import Any, Callable

from .config import Config
from .engine import free_port
from .shards import plan_prefix


def _read_exact(sock: socket.socket, n: int) -> bytes:
    out = bytearray()
    while len(out) < n:
        chunk = sock.recv(n - len(out))
        if not chunk:
            raise ConnectionError("连接断开")
        out.extend(chunk)
    return bytes(out)


def _read_utf(sock: socket.socket) -> str:
    n = struct.unpack(">H", _read_exact(sock, 2))[0]
    return _read_exact(sock, n).decode("utf-8", "replace")


def _write_utf(data: bytes, text: str) -> None:
    raw = text.encode("utf-8")
    data.extend(struct.pack(">H", len(raw)))
    data.extend(raw)


def _free_port(start: int) -> int:
    for port in range(start, start + 200):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                s.bind(("0.0.0.0", port))
                return port
            except OSError:
                continue
    raise RuntimeError("没有可用的文件接收端口")


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            b = f.read(1 << 20)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def _sha256_bytes(chunks: list[bytes]) -> str:
    h = hashlib.sha256()
    for b in chunks:
        h.update(b)
    return h.hexdigest()


from .ple_split import (
    PleLayout,
    create_slice,
    find_ple_file,
    local_ipv4,
    parse_ple,
    ple_env,
    slice_plan,
)


def _free_mem_mib() -> int:
    try:
        import ctypes

        class MEMORYSTATUSEX(ctypes.Structure):
            _fields_ = [
                ("dwLength", ctypes.c_ulong), ("dwMemoryLoad", ctypes.c_ulong),
                ("ullTotalPhys", ctypes.c_ulonglong), ("ullAvailPhys", ctypes.c_ulonglong),
                ("ullTotalPageFile", ctypes.c_ulonglong), ("ullAvailPageFile", ctypes.c_ulonglong),
                ("ullTotalVirtual", ctypes.c_ulonglong), ("ullAvailVirtual", ctypes.c_ulonglong),
                ("ullAvailExtendedVirtual", ctypes.c_ulonglong),
            ]

        stat = MEMORYSTATUSEX()
        stat.dwLength = ctypes.sizeof(MEMORYSTATUSEX)
        ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(stat))
        return int(stat.ullAvailPhys / (1024 * 1024))
    except Exception:
        return 0


class ClusterManager:
    def __init__(
        self,
        config: Config,
        *,
        start_master_engine: Callable[..., dict[str, Any]] | None = None,
        stop_master_engine: Callable[[], Any] | None = None,
        start_worker_engine: Callable[..., dict[str, Any]] | None = None,
        stop_worker_engine: Callable[[], Any] | None = None,
        on_model_received: Callable[[Path, str], Any] | None = None,
    ) -> None:
        self.config = config
        self.start_master_engine = start_master_engine
        self.stop_master_engine = stop_master_engine
        self.start_worker_engine = start_worker_engine
        self.stop_worker_engine = stop_worker_engine
        self.on_model_received = on_model_received
        self.id = uuid.uuid4().hex[:12]
        self.name = "Windows · " + socket.gethostname()
        self.lock = threading.RLock()
        self.state: dict[str, Any] = {
            "role": "none", "running": False, "group": "", "pairing_code": "",
            "port": int(config.get("cluster", {}).get("control_port", 3249)),
            "peers": [], "discovered": [], "message": "未组网",
            "monitor": False, "worker_start": 0, "worker_end": 0,
            "transfer_progress": 0.0, "transfer_message": "", "transfer_error": "",
            "master_split": 0, "total_layers": 24,
            # PLE vocabulary row sharding
            "ple_enabled": False, "ple_index": -1, "ple_count": 0,
            "ple_serve_port": 0, "ple_servers": [], "ple_message": "",
            "ple_error": "", "ple_local_start": 0, "ple_local_end": 0,
            "ple_local_slice": "", "ple_received_slice": "",
        }
        self._stop = threading.Event()
        self._server: socket.socket | None = None
        self._udp: socket.socket | None = None
        self._file_server: socket.socket | None = None
        self._worker_sock: socket.socket | None = None
        self._peers: dict[str, dict[str, Any]] = {}
        self._peer_lock = threading.RLock()
        self._threads: list[threading.Thread] = []
        self._file_thread: threading.Thread | None = None
        self.received_ple_path: Path | None = None

    # ------------------------------------------------------------------ state
    def snapshot(self) -> dict[str, Any]:
        with self.lock:
            out = json.loads(json.dumps(self.state, ensure_ascii=False))
            out["peers"] = [dict(p) for p in out.get("peers", [])]
            return out

    def _set(self, **kw) -> None:
        with self.lock:
            self.state.update(kw)

    def _log(self, msg: str) -> None:
        self._set(message=msg)

    # --------------------------------------------------------------- discovery
    def _discovery_loop(self, port: int) -> None:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        try:
            s.bind(("0.0.0.0", 3249))
        except OSError:
            self._log("UDP 3249 被占用，自动发现不可用")
            return
        s.settimeout(1.0)
        with self.lock:
            self._udp = s
        while not self._stop.is_set():
            try:
                data, addr = s.recvfrom(4096)
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                obj = json.loads(data.decode("utf-8", "replace"))
            except Exception:
                continue
            if obj.get("type") != "horn-discover" or obj.get("from") == self.id:
                continue
            offer = {
                "type": "horn-offer", "id": self.id, "name": self.name,
                "port": port, "role": self.state.get("role", "none"),
            }
            try:
                s.sendto(json.dumps(offer).encode(), addr)
            except OSError:
                pass

    def discover(self, timeout: float = 1.5) -> list[dict[str, Any]]:
        port = int(self.config.get("cluster", {}).get("control_port", 3249))
        found: dict[str, dict[str, Any]] = {}
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        s.settimeout(0.25)
        payload = json.dumps({
            "type": "horn-discover", "from": self.id, "role": self.state.get("role", "none"),
        }).encode()
        for host in ("255.255.255.255", "192.168.1.255", "127.0.0.1"):
            try:
                s.sendto(payload, (host, 3249))
            except OSError:
                pass
        end = time.time() + timeout
        while time.time() < end:
            try:
                data, addr = s.recvfrom(4096)
                obj = json.loads(data.decode("utf-8", "replace"))
            except Exception:
                continue
            if obj.get("type") != "horn-offer" or obj.get("id") == self.id:
                continue
            obj["address"] = addr[0]
            found[str(obj.get("id"))] = obj
        s.close()
        items = list(found.values())
        self._set(discovered=items)
        return items

    # ------------------------------------------------------------------ master
    def start_master(self, group: str = "", port: int | None = None) -> dict[str, Any]:
        self.stop()
        port = int(port or self.config.get("cluster", {}).get("control_port", 3249))
        group = group or str(self.config.get("cluster", {}).get("group_name", "Horn Studio 集群"))
        code = "".join(str(__import__("random").randint(0, 9)) for _ in range(6))
        self._stop.clear()
        self._set(role="master", running=True, group=group, pairing_code=code, port=port,
                 message=f"主设备监听 0.0.0.0:{port}，配对码 {code}")
        self._threads = [
            threading.Thread(target=self._discovery_loop, args=(port,), daemon=True),
            threading.Thread(target=self._master_accept_loop, args=(port,), daemon=True),
            threading.Thread(target=self._file_accept_loop, args=(port + 1,), daemon=True),
        ]
        for t in self._threads:
            t.start()
        return self.snapshot()

    def _master_accept_loop(self, port: int) -> None:
        try:
            srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            srv.bind(("0.0.0.0", port))
            srv.listen(8)
            with self.lock:
                self._server = srv
            while not self._stop.is_set():
                try:
                    conn, addr = srv.accept()
                    print(f"[cluster] master accept {addr}", flush=True)
                except OSError:
                    break
                threading.Thread(target=self._handle_join, args=(conn, addr), daemon=True).start()
        except OSError as e:
            self._log(f"主设备端口 {port} 监听失败: {e}")

    def _handle_join(self, conn: socket.socket, addr) -> None:
        peer: dict[str, Any] | None = None
        try:
            conn.settimeout(15)
            f = conn.makefile("rwb")
            line = f.readline()
            print(f"[cluster] join line={line[:200]!r}", flush=True)
            if not line:
                return
            obj = json.loads(line.decode("utf-8", "replace"))
            if obj.get("type") != "join":
                return
            code = str(obj.get("code") or "")
            no_code = bool(obj.get("noCode"))
            if code != self.state.get("pairing_code") and not (not code and no_code):
                f.write(b'{"type":"reject","reason":"\\u914d\\u5bf9\\u7801\\u9519\\u8bef"}\n')
                return
            peer = {
                "id": str(obj.get("id") or uuid.uuid4().hex[:12]),
                "name": str(obj.get("name") or "副设备"),
                "address": addr[0],
                "port": int(self.state.get("port", 3249)),
                "freeMem": int(obj.get("freeMem") or 0),
                "cores": int(obj.get("cores") or 0),
                "load": float(obj.get("load") or 0),
                "online": True,
                "filePort": int(obj.get("filePort") or (int(self.state.get("port", 3249)) + 1)),
                "enginePort": int(obj.get("enginePort") or int(self.state.get("port", 3249))),
                "socket": conn,
                "file": f,
            }
            with self._peer_lock:
                self._peers[peer["id"]] = peer
            welcome = {
                "type": "welcome", "group": self.state.get("group", ""),
                "port": self.state.get("port", 3249),
                "filePort": int(self.state.get("port", 3249)) + 1,
            }
            f.write((json.dumps(welcome, ensure_ascii=False) + "\n").encode())
            f.flush()
            conn.settimeout(None)
            self._publish_peers()
            while not self._stop.is_set():
                line = f.readline()
                if not line:
                    break
                try:
                    msg = json.loads(line.decode("utf-8", "replace"))
                except Exception:
                    continue
                if msg.get("type") == "heartbeat":
                    peer["name"] = msg.get("name", peer["name"])
                    peer["freeMem"] = int(msg.get("freeMem", peer["freeMem"]))
                    peer["cores"] = int(msg.get("cores", peer["cores"]))
                    peer["load"] = float(msg.get("load", peer["load"]))
                    self._publish_peers()
        except Exception as e:
            self._log(f"副设备连接异常: {e}")
        finally:
            if peer:
                with self._peer_lock:
                    cur = self._peers.get(peer["id"])
                    if cur is not None and cur.get("socket") is conn:
                        self._peers.pop(peer["id"], None)
                self._publish_peers()
            try:
                conn.close()
            except Exception:
                pass

    def _publish_peers(self) -> None:
        with self._peer_lock:
            peers = [{k: v for k, v in p.items() if k not in {"socket", "file"}}
                     for p in self._peers.values()]
        with self.lock:
            self.state["peers"] = peers
        # broadcast group update to Android peers
        msg = {"type": "group", "peers": [{"id": p["id"], "name": p["name"]} for p in peers]}
        data = (json.dumps(msg, ensure_ascii=False) + "\n").encode()
        for p in list(self._peers.values()):
            try:
                p["socket"].sendall(data)
            except Exception:
                pass

    def _send_command(self, action: str, port: int, split: int,
                      start: int = 0, end: int = 0, next_host: str = "", next_port: int = 0,
                      target_ids: set[str] | None = None,
                      ple: dict[str, Any] | None = None,
                      peer_ports: dict[str, int] | None = None) -> None:
        for pid, p in list(self._peers.items()):
            if target_ids is not None and pid not in target_ids:
                continue
            payload = {
                "type": "command", "action": action,
                "port": int((peer_ports or {}).get(pid, port)),
                "split": split,
                "start": start, "end": end, "nextHost": next_host, "nextPort": next_port,
            }
            if ple:
                payload["ple"] = ple
            data = (json.dumps(payload, ensure_ascii=False) + "\n").encode()
            try:
                p["socket"].sendall(data)
                print(f"[cluster] sent {action} to {p.get('name')} {p.get('address')}: {payload}", flush=True)
            except Exception as e:
                print(f"[cluster] send failed {p.get('name')}: {e}", flush=True)

    # ------------------------------------------------------------- PLE split
    def prepare_ple(self, model: dict[str, Any], total_layers: int = 24) -> dict[str, Any]:
        """Splits the model's PLE table by rows across this master + all workers.

        The master keeps its own slice locally and pushes each worker's slice
        over the existing HORNSHARD2 file channel. Returns everything needed to
        start the engines and to build the per-worker start commands.
        """
        with self._peer_lock:
            peers = [p for p in self._peers.values() if p.get("online")]
        if not peers:
            raise RuntimeError("PLE 拆分需要至少 1 台在线副设备")
        count = len(peers) + 1
        if count > 8:
            raise RuntimeError(f"PLE 拆分最多支持 8 台设备（当前 {count} 台）")
        ple_path = find_ple_file(model)
        if ple_path is None:
            raise RuntimeError("当前模型没有独立的 PLE 分片文件（需要 Qwen4 这类 -00002-of- 的 PLE GGUF）")
        layout = parse_ple(ple_path)
        if layout is None:
            raise RuntimeError(f"PLE 分片解析失败: {ple_path.name}")
        port = int(self.state.get("port", 3249))
        file_port = port + 1
        base = 39800
        self_ip = local_ipv4()
        servers = [f"0@{self_ip}:{base}"]
        for i, peer in enumerate(peers):
            servers.append(f"{i + 1}@{peer['address']}:{base + i + 1}")
        model_dir = Path(str(self.config.get("model_dir", "")))
        slice_dir = model_dir / "cluster-models" / "ple-slices"
        slice_dir.mkdir(parents=True, exist_ok=True)
        self._set(ple_enabled=False, ple_error="", ple_message="正在生成本机 PLE 分片…")
        start, end = layout.rows_for(0, count)
        local_slice = create_slice(
            ple_path, layout, slice_dir / f"ple-slice-0-of-{count}.gguf", start, end
        )
        arch = str(model.get("arch") or "")
        failures: list[str] = []
        for i, peer in enumerate(peers):
            idx = i + 1
            s_row, e_row = layout.rows_for(idx, count)
            self._set(ple_message=f"正在向 {peer.get('name', peer.get('address'))} 分发 PLE 分片 {idx}/{count}…")
            try:
                header, data_start, ranges = slice_plan(layout, s_row, e_row)
                from .shards import ShardPlan
                plan = ShardPlan(layout.total_size, header, data_start, ranges)
                peer_file_port = int(peer.get("filePort") or file_port)
                self._send_shard(
                    str(peer["address"]), peer_file_port, ple_path, plan, -1, arch,
                    name_override=f"ple-slice-{idx}-of-{count}.gguf",
                    label=f"分发 PLE 分片 {idx}/{count}",
                )
            except Exception as e:
                failures.append(f"{peer.get('name')}: {e}")
        if failures:
            self._set(ple_error="; ".join(failures), ple_message="PLE 分片分发失败")
            raise RuntimeError("; ".join(failures))
        plans: dict[str, dict[str, Any]] = {}
        for i, peer in enumerate(peers):
            idx = i + 1
            plans[str(peer["id"])] = {
                "index": idx,
                "count": count,
                "servePort": base + idx,
                "servers": servers,
                "slice": f"ple-slice-{idx}-of-{count}.gguf",
                "rows": layout.total_rows,
                "rowBytes": layout.row_bytes,
            }
        self._set(
            ple_enabled=True, ple_index=0, ple_count=count, ple_serve_port=base,
            ple_servers=servers, ple_local_start=start, ple_local_end=end - 1,
            ple_local_slice=str(local_slice),
            ple_message=f"PLE 词表已拆分为 {count} 片（本机行 {start}..{end - 1}）",
        )
        return {
            "layout": layout, "count": count, "servers": servers, "base": base,
            "local_slice": local_slice, "plans": plans,
        }

    # --------------------------------------------------------------- inference
    def plan(self, total_layers: int = 24) -> list[dict[str, Any]]:
        with self._peer_lock:
            peers = [p for p in self._peers.values() if p.get("online")]
        if not peers:
            raise RuntimeError("没有在线副设备")
        total = max(4, int(total_layers))
        reserve = 3
        available = max(len(peers), total - reserve)
        weights = []
        for p in peers:
            weights.append(max(1.0, (float(p.get("freeMem", 0)) + 256.0 * max(1, int(p.get("cores", 1)))) /
                               (1.0 + max(0.0, float(p.get("load", 0))))))
        counts = [1] * len(peers)
        left = available - len(peers)
        while left > 0:
            best = max(range(len(peers)), key=lambda i: weights[i] / (counts[i] + 1))
            counts[best] += 1
            left -= 1
        plans = []
        cur = 0
        for i, p in enumerate(peers):
            start = cur
            end = start + counts[i] - 1
            nxt = peers[i + 1] if i + 1 < len(peers) else None
            plans.append({
                "peer_id": p["id"], "address": p["address"], "start": start, "end": end,
                "enginePort": int(p.get("enginePort") or self.state.get("port", 3249)),
                "nextHost": nxt["address"] if nxt else "",
                "nextPort": int(nxt.get("enginePort") or self.state.get("port", 3249)) if nxt else 0,
            })
            cur = end + 1
        self._set(master_split=cur - 1, total_layers=total)
        return plans

    def start_inference(self, total_layers: int = 24, ple_model: dict[str, Any] | None = None) -> dict[str, Any]:
        plans = self.plan(total_layers)
        if not plans:
            raise RuntimeError("没有可用计划")
        port = int(self.state.get("port", 3249))
        ple: dict[str, Any] | None = None
        if ple_model is not None:
            ple = self.prepare_ple(ple_model, total_layers)
        peer_ports = {str(plan["peer_id"]): int(plan["enginePort"]) for plan in plans}
        for plan in plans:
            ple_cmd = ple["plans"].get(str(plan["peer_id"])) if ple else None
            self._send_command("start", port, plans[-1]["end"], plan["start"], plan["end"],
                               plan["nextHost"], plan["nextPort"], {plan["peer_id"]},
                               ple=ple_cmd, peer_ports=peer_ports)
        master_split = plans[-1]["end"]
        first = plans[0]["address"]
        first_port = int(plans[0]["enginePort"])
        extra_env: dict[str, str] | None = None
        if ple:
            extra_env = ple_env(0, int(ple["count"]), int(ple["base"]),
                                list(ple["servers"]), Path(ple["local_slice"]))
            self._set(monitor=True,
                      message=f"已下发 {len(plans)} 台计划，PLE 词表拆分为 {ple['count']} 片")
        else:
            self._set(monitor=True, message=f"已下发 {len(plans)} 台计划，主设备 {master_split + 1}..{total_layers - 1} 层")
        if self.start_master_engine:
            time.sleep(1.0)
            self.start_master_engine(first, first_port, master_split, extra_env)
        return self.snapshot()

    def stop_inference(self) -> dict[str, Any]:
        self._send_command("stop", int(self.state.get("port", 3249)), 0)
        if self.stop_master_engine:
            self.stop_master_engine()
        self._set(monitor=False, message="协同推理已停止")
        return self.snapshot()

    def stop_master(self) -> dict[str, Any]:
        try:
            self.stop_inference()
        except Exception:
            pass
        self.stop()
        return self.snapshot()

    # ------------------------------------------------------------------ worker
    def join_master(self, host: str, port: int = 3249, code: str = "") -> dict[str, Any]:
        self.stop()
        self._stop.clear()
        try:
            self_file_port = _free_port(int(port) + 100)
            # Give the worker engine its own listen port (the master backend keeps
            # the control port). This also makes two Windows instances on one host
            # (multi-process testing / same-PC cluster) possible.
            self_engine_port = _free_port(int(port) + 200)
            threading.Thread(target=self._file_accept_loop, args=(self_file_port,), daemon=True).start()
            s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            s.settimeout(10)
            s.connect((host, int(port)))
            join = {
                "type": "join", "code": code, "noCode": not bool(code),
                "id": self.id, "name": self.name,
                "freeMem": _free_mem_mib(), "cores": os.cpu_count() or 1, "load": 0.0,
                "filePort": self_file_port, "enginePort": self_engine_port,
            }
            s.sendall((json.dumps(join, ensure_ascii=False) + "\n").encode())
            f = s.makefile("rwb")
            s.settimeout(None)
            first = f.readline()
            if not first:
                raise RuntimeError("主设备无响应")
            welcome = json.loads(first.decode("utf-8", "replace"))
            if welcome.get("type") != "welcome":
                raise RuntimeError(welcome.get("reason", "加入失败"))
            file_port = int(welcome.get("filePort", int(port) + 1))
            with self.lock:
                self._worker_sock = s
            self._set(role="worker", running=True, group=welcome.get("group", "集群"),
                      port=int(port), message=f"已加入 {welcome.get('group', '集群')}，等待主设备调度",
                      monitor=False)
            threading.Thread(target=self._worker_reader, args=(f,), daemon=True).start()
            threading.Thread(target=self._worker_heartbeat, args=(s,), daemon=True).start()
            return self.snapshot()
        except Exception:
            self.stop()
            raise

    def _worker_reader(self, f) -> None:
        try:
            while not self._stop.is_set():
                line = f.readline()
                if not line:
                    break
                try:
                    obj = json.loads(line.decode("utf-8", "replace"))
                except Exception:
                    continue
                if obj.get("type") != "command":
                    continue
                action = obj.get("action")
                if action == "start":
                    start = int(obj.get("start", 0))
                    end = int(obj.get("end", obj.get("split", 10)))
                    nh = str(obj.get("nextHost") or "")
                    np = int(obj.get("nextPort") or 0)
                    ple = obj.get("ple") or None
                    extra_env: dict[str, str] | None = None
                    if isinstance(ple, dict):
                        name = str(ple.get("slice") or "")
                        model_dir = Path(str(self.config.get("model_dir", "")))
                        slice_path = model_dir / "cluster-models" / name
                        self._set(ple_message=f"等待 PLE 分片 {name}…")
                        deadline = time.time() + 300
                        while time.time() < deadline and not slice_path.is_file():
                            time.sleep(0.5)
                        if not slice_path.is_file():
                            self._set(ple_error=f"PLE 分片未收到: {name}", ple_message="PLE 分片缺失")
                            continue
                        self.received_ple_path = slice_path
                        idx = int(ple.get("index", 0))
                        cnt = int(ple.get("count", 1))
                        extra_env = ple_env(
                            idx, cnt, int(ple.get("servePort", 39800 + idx)),
                            list(ple.get("servers") or []), slice_path,
                        )
                        start_row, end_row = 0, 0
                        self._set(ple_enabled=True, ple_index=idx, ple_count=cnt,
                                  ple_serve_port=int(ple.get("servePort", 39800 + idx)),
                                  ple_servers=list(ple.get("servers") or []),
                                  ple_received_slice=str(slice_path),
                                  ple_message=f"PLE 分片已就绪：{name}")
                    self._set(monitor=True, worker_start=start, worker_end=end,
                              message=f"主设备分配层 {start}..{end}，正在启动 worker")
                    if self.start_worker_engine:
                        self.start_worker_engine(int(obj.get("port", 3249)), start, end, nh, np, extra_env)
                elif action == "stop":
                    if self.stop_worker_engine:
                        self.stop_worker_engine()
                    self._set(monitor=False, message="主设备已停止协同推理")
        except Exception as e:
            self._set(message=f"控制连接异常: {e}")
        finally:
            if self.stop_worker_engine:
                self.stop_worker_engine()
            self._set(monitor=False, message="主设备已断开")

    def _worker_heartbeat(self, s: socket.socket) -> None:
        while not self._stop.is_set():
            try:
                msg = {
                    "type": "heartbeat", "name": self.name, "freeMem": _free_mem_mib(),
                    "cores": os.cpu_count() or 1, "load": 0.0,
                }
                s.sendall((json.dumps(msg, ensure_ascii=False) + "\n").encode())
            except Exception:
                break
            time.sleep(2)

    def stop(self) -> dict[str, Any]:
        self._stop.set()
        for sock in (self._server, self._udp, self._file_server, self._worker_sock):
            try:
                if sock:
                    sock.close()
            except Exception:
                pass
        for t in self._threads:
            if t.is_alive():
                t.join(timeout=0.2)
        self._threads = []
        self._server = self._udp = self._file_server = self._worker_sock = None
        self._peers.clear()
        self._set(role="none", running=False, peers=[], discovered=[],
                  pairing_code="", monitor=False, message="未组网",
                  ple_enabled=False, ple_index=-1, ple_count=0, ple_serve_port=0,
                  ple_servers=[], ple_message="", ple_error="", ple_local_slice="",
                  ple_received_slice="", ple_local_start=0, ple_local_end=0)
        self.received_ple_path = None
        return self.snapshot()

    def stop_worker(self) -> dict[str, Any]:
        if self.stop_worker_engine:
            self.stop_worker_engine()
        return self.stop()

    # -------------------------------------------------------------- file transfer
    def _file_accept_loop(self, port: int) -> None:
        try:
            srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            srv.bind(("0.0.0.0", port))
            srv.listen(4)
            with self.lock:
                self._file_server = srv
            while not self._stop.is_set():
                try:
                    conn, addr = srv.accept()
                except OSError:
                    break
                threading.Thread(target=self._receive_file, args=(conn,), daemon=True).start()
        except OSError as e:
            self._set(message=f"文件接收端口 {port} 失败: {e}")

    def _receive_file(self, conn: socket.socket) -> None:
        target: Path | None = None
        try:
            conn.settimeout(30)
            magic = _read_utf(conn)
            dest_dir = Path(str(self.config.get("model_dir", ""))) / "cluster-models"
            dest_dir.mkdir(parents=True, exist_ok=True)
            if magic == "HORNFILE2":
                size = struct.unpack(">q", _read_exact(conn, 8))[0]
                name = base64.b64decode(_read_utf(conn)).decode("utf-8", "replace")
                arch = _read_utf(conn)
                safe = "".join(c if c.isalnum() or c in "._-" else "_" for c in name) or "cluster-model.gguf"
                target = dest_dir / safe
                h = hashlib.sha256()
                got = 0
                with target.open("wb") as f:
                    while got < size:
                        b = conn.recv(min(1 << 20, size - got))
                        if not b:
                            break
                        f.write(b)
                        h.update(b)
                        got += len(b)
                        self._set(transfer_progress=got / max(1, size),
                                  transfer_message=f"接收模型 {got * 100 // max(1, size)}%")
                expected = _read_utf(conn)
                if expected != h.hexdigest():
                    raise RuntimeError("模型 SHA256 校验失败")
                self._set(transfer_progress=1.0, transfer_message=f"模型接收完成: {target.name}")
                if self.on_model_received:
                    self.on_model_received(target, arch)
            elif magic == "HORNSHARD2":
                total_size = struct.unpack(">q", _read_exact(conn, 8))[0]
                name = base64.b64decode(_read_utf(conn)).decode("utf-8", "replace")
                arch = _read_utf(conn)
                header_len = struct.unpack(">i", _read_exact(conn, 4))[0]
                header = _read_exact(conn, header_len)
                n_ranges = struct.unpack(">i", _read_exact(conn, 4))[0]
                ranges = [struct.unpack(">qq", _read_exact(conn, 16)) for _ in range(n_ranges)]
                safe = "".join(c if c.isalnum() or c in "._-" else "_" for c in name) or "cluster-shard.gguf"
                target = dest_dir / safe
                h = hashlib.sha256(header)
                with target.open("wb") as f:
                    f.truncate(total_size)
                    f.seek(0)
                    f.write(header)
                with target.open("r+b") as f:
                    for off, length in ranges:
                        f.seek(header_len + off)
                        left = length
                        while left > 0:
                            b = conn.recv(min(1 << 20, left))
                            if not b:
                                break
                            f.write(b)
                            h.update(b)
                            left -= len(b)
                            self._set(transfer_progress=1.0 - left / max(1, length),
                                      transfer_message="接收按层分片…")
                expected = _read_utf(conn)
                if expected != h.hexdigest():
                    raise RuntimeError("分片 SHA256 校验失败")
                if target.name.startswith("ple-slice-"):
                    self.received_ple_path = target
                    self._set(transfer_progress=1.0,
                              ple_received_slice=str(target),
                              ple_message=f"PLE 分片接收完成: {target.name}")
                else:
                    self._set(transfer_progress=1.0, transfer_message=f"分片接收完成: {target.name}")
                    if self.on_model_received:
                        self.on_model_received(target, arch)
            conn.sendall(b"OK\n")
        except Exception as e:
            if target and target.exists():
                try:
                    target.unlink()
                except Exception:
                    pass
            self._set(transfer_error=str(e), transfer_message=f"接收失败: {e}")
        finally:
            try:
                conn.close()
            except Exception:
                pass

    def distribute(self, path: Path, arch: str = "") -> dict[str, Any]:
        with self._peer_lock:
            peers = [p for p in self._peers.values() if p.get("online")]
        if not peers:
            raise RuntimeError("没有在线副设备")
        path = path.resolve()
        self._set(transfer_error="", transfer_progress=0.0, transfer_message="准备分发模型…")
        failures = []
        for i, peer in enumerate(peers):
            try:
                self._send_file(peer["address"], int(peer.get("filePort") or int(self.state.get("port", 3249)) + 1), path, arch)
                self._set(transfer_progress=(i + 1) / len(peers),
                          transfer_message=f"已分发 {i + 1}/{len(peers)} 台: {peer.get('name', peer.get('address'))}")
            except Exception as e:
                failures.append(f"{peer.get('name')}: {e}")
        if failures:
            self._set(transfer_error="; ".join(failures), transfer_message="部分分发失败")
            raise RuntimeError("; ".join(failures))
        return self.snapshot()

    def distribute_shard(self, path: Path, split: int | None = None, arch: str = "") -> dict[str, Any]:
        with self._peer_lock:
            peers = [p for p in self._peers.values() if p.get("online")]
        if not peers:
            raise RuntimeError("没有在线副设备")
        path = path.resolve()
        split = int(split if split is not None else (self.state.get("master_split") or 20))
        plan = plan_prefix(path, split)
        self._set(transfer_error="", transfer_progress=0.0,
                  transfer_message=f"准备分发分片 0..{split}: {len(plan.ranges)} 个块")
        failures = []
        for i, peer in enumerate(peers):
            try:
                self._send_shard(peer["address"], int(peer.get("filePort") or int(self.state.get("port", 3249)) + 1),
                                 path, plan, split, arch)
                self._set(transfer_progress=(i + 1) / len(peers),
                          transfer_message=f"分片已分发 {i + 1}/{len(peers)} 台")
            except Exception as e:
                failures.append(f"{peer.get('name')}: {e}")
        if failures:
            self._set(transfer_error="; ".join(failures), transfer_message="部分分片分发失败")
            raise RuntimeError("; ".join(failures))
        return self.snapshot()

    def _send_shard(self, host: str, port: int, path: Path, plan, split: int, arch: str,
                    name_override: str | None = None, label: str = "") -> None:
        total = plan.total_size
        stem = name_override or f"{path.stem}-prefix-{split}.gguf"
        name = base64.b64encode(stem.encode("utf-8")).decode("ascii")
        h = hashlib.sha256(plan.header)
        header = bytearray()
        _write_utf(header, "HORNSHARD2")
        header.extend(struct.pack(">q", total))
        _write_utf(header, name)
        _write_utf(header, arch)
        header.extend(struct.pack(">i", len(plan.header)))
        header.extend(plan.header)
        header.extend(struct.pack(">i", len(plan.ranges)))
        for r in plan.ranges:
            header.extend(struct.pack(">qq", r.offset, r.length))
        sent = 0
        to_send = sum(r.length for r in plan.ranges)
        with socket.create_connection((host, port), timeout=15) as s:
            s.sendall(header)
            with path.open("rb") as f:
                for r in plan.ranges:
                    f.seek(plan.data_start + r.offset)
                    left = r.length
                    while left > 0:
                        b = f.read(min(1 << 20, left))
                        if not b:
                            break
                        h.update(b)
                        s.sendall(b)
                        left -= len(b)
                        sent += len(b)
                        self._set(transfer_progress=sent / max(1, to_send),
                                  transfer_message=(label or f"分发分片 0..{split}") +
                                  f": {sent * 100 // max(1, to_send)}%")
            sha = h.hexdigest().encode("utf-8")
            s.sendall(struct.pack(">H", len(sha)) + sha)
            s.settimeout(30)
            try:
                ack = s.recv(16)
            except socket.timeout:
                ack = b""
            if ack and not ack.startswith(b"OK"):
                raise RuntimeError(f"接收端未确认分片: {ack[:40]!r}")

    def _send_file(self, host: str, port: int, path: Path, arch: str) -> None:
        size = path.stat().st_size
        name = base64.b64encode(path.name.encode("utf-8")).decode("ascii")
        h = hashlib.sha256()
        with socket.create_connection((host, port), timeout=15) as s:
            header = bytearray()
            _write_utf(header, "HORNFILE2")
            header.extend(struct.pack(">q", size))
            _write_utf(header, name)
            _write_utf(header, arch)
            s.sendall(header)
            sent = 0
            with path.open("rb") as f:
                while True:
                    b = f.read(1 << 20)
                    if not b:
                        break
                    h.update(b)
                    s.sendall(b)
                    sent += len(b)
                    self._set(transfer_progress=sent / max(1, size),
                              transfer_message=f"分发 {path.name}: {sent * 100 // max(1, size)}%")
            sha = h.hexdigest().encode("utf-8")
            s.sendall(struct.pack(">H", len(sha)) + sha)
            s.settimeout(30)
            try:
                ack = s.recv(16)
            except socket.timeout:
                ack = b""
            # Android receivers close without an explicit ACK; an empty read
            # is normal there. Windows receivers send "OK".
            if ack and not ack.startswith(b"OK"):
                raise RuntimeError(f"接收端未确认: {ack[:40]!r}")
