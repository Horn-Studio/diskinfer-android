#!/usr/bin/env python3
"""Verify a diskinfer universal APK and its engine packs."""
from __future__ import annotations

import argparse
import json
import zipfile
from pathlib import Path

ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64")
MACHINES = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86_64": (2, 62)}
ENGINES = ("libdiskinfer-engine.so", "libllamacpp-engine.so")


def check_elf(data: bytes, abi: str, kind: str) -> None:
    cls, machine = MACHINES[abi]
    assert data[:4] == b"\x7fELF", f"not ELF: {abi}/{kind}"
    assert data[4] == cls, f"wrong ELF class: {abi}/{kind}"
    assert int.from_bytes(data[18:20], "little") == machine, f"wrong ELF machine: {abi}/{kind}"
    if kind == "diskinfer":
        assert b"cluster" in data and b"worker" in data, f"missing cluster runtime: {abi}"
    else:
        assert b"LLAMA_DISK_STREAM_MB" not in data, f"stock engine contains fork knob: {abi}"
        assert b"--cluster-worker" not in data, f"stock engine contains cluster code: {abi}"
        assert b"--port" in data and b"--mmproj" in data, f"stock API flags missing: {abi}"


def verify_apk(path: Path, allow_external_modules: bool = False) -> None:
    with zipfile.ZipFile(path) as z:
        bad = z.testzip()
        assert bad is None, f"APK CRC failure: {bad}"
        names = set(z.namelist())
        found_abis = {n.split("/")[1] for n in names if n.startswith("lib/") and len(n.split("/")) > 2}
        assert found_abis == set(ABIS), f"APK ABIs: {found_abis}"
        for abi in ABIS:
            for engine in ENGINES:
                name = f"lib/{abi}/{engine}"
                assert name in names, f"missing {name}"
                check_elf(z.read(name), abi, "diskinfer" if engine.startswith("libdiskinfer") else "llamacpp")
        if allow_external_modules:
            assert "assets/creation/NOTICE.txt" in names, "full release missing creation notice"
            assert "assets/finetune/qvac-arm64-v1.0.zip" in names, "full release missing fine-tune backend"
            assert "lib/arm64-v8a/libcreation_core.so" in names, "full release missing creation core"
        else:
            assert not any(n.startswith("assets/creation/") for n in names), "creation assets still packaged"
            assert not any(n.startswith("assets/finetune/") for n in names), "finetune assets still packaged"
        engine_meta = {n for n in names if n.startswith("assets/engines/") and n.endswith("engine.json")}
        assert engine_meta == {"assets/engines/diskinfer/engine.json", "assets/engines/llamacpp/engine.json"}, engine_meta
        for lang in ("en.json", "zh-CN.json", "zh-TW.json"):
            assert f"assets/lang/{lang}" in names, f"missing language pack {lang}"
    print(f"APK OK: {path}")


def verify_pack(path: Path) -> None:
    with zipfile.ZipFile(path) as z:
        bad = z.testzip()
        assert bad is None, f"pack CRC failure: {bad}: {bad}"
        meta = json.loads(z.read("engine.json"))
        for abi in ABIS:
            name = f"bin/{abi}/engine"
            if name in z.namelist():
                data = z.read(name)
                engine_id = meta.get("id", "")
                if engine_id.startswith("llamacpp-") and engine_id not in {"llamacpp-vulkan", "llamacpp-npu"}:
                    check_elf(data, abi, "llamacpp")
                else:
                    cls, machine = MACHINES[abi]
                    assert data[:4] == b"\x7fELF" and data[4] == cls
                    assert int.from_bytes(data[18:20], "little") == machine
    print(f"pack OK: {path}")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("apk", type=Path)
    ap.add_argument("packs", type=Path, nargs="*")
    ap.add_argument("--allow-external-modules", action="store_true")
    args = ap.parse_args()
    verify_apk(args.apk, args.allow_external_modules)
    for pack in args.packs:
        verify_pack(pack)


if __name__ == "__main__":
    main()
