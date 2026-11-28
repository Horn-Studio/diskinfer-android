#!/usr/bin/env python3
"""Package diskinfer and stock llama.cpp engines as universal or per-ABI zips."""
from __future__ import annotations

import argparse
import hashlib
import json
import zipfile
from pathlib import Path

ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64")
VERSION = "1.1.0"


def zip_add(z: zipfile.ZipFile, name: str, data: bytes) -> None:
    info = zipfile.ZipInfo(name)
    info.date_time = (2026, 11, 28, 22, 0, 0)
    info.compress_type = zipfile.ZIP_DEFLATED
    info.external_attr = 0o100755 << 16
    z.writestr(info, data)


ELF_MACHINES = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86_64": (2, 62)}


def validate_engine(path: Path, abi: str, kind: str) -> None:
    data = path.read_bytes()
    if len(data) < 20 or data[:4] != b"\x7fELF":
        raise ValueError(f"not an ELF executable: {path}")
    elf_class, machine = ELF_MACHINES[abi]
    if data[4] != elf_class or int.from_bytes(data[18:20], "little") != machine:
        raise ValueError(f"ELF ABI mismatch for {abi}: {path}")
    if kind == "diskinfer":
        # AArch64 clang may lower short string comparisons to immediates, so the
        # literal --cluster-* bytes are not guaranteed to survive linking.
        required = (b"cluster", b"worker")
        missing = [flag.decode() for flag in required if flag not in data]
        if missing:
            raise ValueError(f"diskinfer engine lacks cluster runtime strings {missing}: {path}")
    else:
        required = (b"--no-webui", b"--port", b"--mmproj")
        missing = [flag.decode() for flag in required if flag not in data]
        if missing:
            raise ValueError(f"stock llama.cpp engine lacks API flags {missing}: {path}")
        if b"LLAMA_DISK_STREAM_MB" in data or b"--cluster-worker" in data:
            raise ValueError(f"stock llama.cpp engine contains diskinfer fork code: {path}")


def make_engine_zip(path: Path, meta: dict, binaries: Path, abis=ABIS) -> None:
    with zipfile.ZipFile(path, "w", allowZip64=True) as z:
        zip_add(z, "engine.json", json.dumps(meta, ensure_ascii=False, indent=2).encode())
        for abi in abis:
            binary = binaries / abi / meta["sourceBinary"]
            if not binary.is_file():
                raise FileNotFoundError(binary)
            validate_engine(binary, abi, meta["apiFlavor"])
            zip_add(z, f"bin/{abi}/engine", binary.read_bytes())


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def engine_meta(kind: str, abi: str | None = None) -> dict:
    if kind == "diskinfer":
        meta = {
            "id": "diskinfer-cpu",
            "displayName": "diskinfer [CPU]",
            "version": VERSION,
            "apiFlavor": "diskinfer",
            "binary": "engine",
            "sourceBinary": "libdiskinfer-engine.so",
            "capabilities": {"arena": True, "moe": True, "layerProgress": True, "chatTemplateToggle": True},
        }
    else:
        meta = {
            "id": "llamacpp-cpu",
            "displayName": "llama.cpp [CPU]",
            "version": VERSION,
            "apiFlavor": "llamacpp",
            "binary": "engine",
            "sourceBinary": "libllamacpp-engine.so",
            "capabilities": {"arena": False, "moe": False, "layerProgress": False, "chatTemplateToggle": True},
        }
    if abi:
        meta["id"] = f"{meta['id']}-{abi}"
        meta["displayName"] = f"{meta['displayName']} · {abi}"
    return meta


def make_bundle(path: Path, packs: list[Path], readme: bytes) -> None:
    with zipfile.ZipFile(path, "w", allowZip64=True) as z:
        for pack in packs:
            zip_add(z, pack.name, pack.read_bytes())
        zip_add(z, "README.txt", readme)
        zip_add(z, "SHA256SUMS.txt", "".join(
            f"{sha256(p)}  {p.name}\n" for p in packs
        ).encode())


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--binaries", type=Path, required=True)
    ap.add_argument("--output", type=Path, required=True)
    ap.add_argument("--split-abi", action="store_true", help="also create one importable zip per engine and ABI")
    args = ap.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)

    diskinfer = args.output / "diskinfer-engine.zip"
    llamacpp = args.output / "llamacpp-engine.zip"
    bundle = args.output / "diskinfer-llamacpp-engines.zip"
    make_engine_zip(diskinfer, engine_meta("diskinfer"), args.binaries)
    make_engine_zip(llamacpp, engine_meta("llamacpp"), args.binaries)
    universal_readme = b"""diskinfer + stock llama.cpp Android engines\n\nThis bundle contains two importable engine packs:\n- diskinfer-engine.zip\n- llamacpp-engine.zip\n\nEach inner zip supports arm64-v8a, armeabi-v7a and x86_64. Import an inner zip\nfrom Settings -> Engine pack. The ids are diskinfer-cpu and llamacpp-cpu so they\ndo not collide with the two engines already built into the APK.\n"""
    make_bundle(bundle, [diskinfer, llamacpp], universal_readme)
    outputs = [diskinfer, llamacpp, bundle]

    if args.split_abi:
        split_dir = args.output / "by-abi"
        split_dir.mkdir(parents=True, exist_ok=True)
        split_packs = []
        for kind, stem in (("diskinfer", "diskinfer"), ("llamacpp", "llamacpp")):
            for abi in ABIS:
                pack = split_dir / f"{stem}-{abi}.zip"
                make_engine_zip(pack, engine_meta(kind, abi), args.binaries, (abi,))
                split_packs.append(pack)
                outputs.append(pack)
        split_bundle = split_dir / "diskinfer-llamacpp-engines-by-abi.zip"
        split_readme = b"""diskinfer + stock llama.cpp engines split by ABI\n\nSix importable packs are included: diskinfer and llama.cpp for each of\narm64-v8a, armeabi-v7a and x86_64. Import only the pack matching the device.\nEach pack uses a unique id and does not collide with the built-in engines.\n"""
        make_bundle(split_bundle, split_packs, split_readme)
        outputs.append(split_bundle)

    for path in outputs:
        print(f"{path.relative_to(args.output)}\t{path.stat().st_size}\t{sha256(path)}")


if __name__ == "__main__":
    main()
