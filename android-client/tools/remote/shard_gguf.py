#!/usr/bin/env python3
"""Split one GGUF into fixed-size remote shards and emit manifest.json.

Usage:
  python shard_gguf.py model.gguf out_dir --shard-mb 32
The HTTP server in serve_shards.py reconstructs arbitrary byte ranges.
"""
import argparse, hashlib, json, os, sys
from pathlib import Path

def sha256(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        while True:
            b = f.read(4 * 1024 * 1024)
            if not b: break
            h.update(b)
    return h.hexdigest()

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('model')
    ap.add_argument('out')
    ap.add_argument('--shard-mb', type=int, default=32)
    args = ap.parse_args()
    model = Path(args.model)
    out = Path(args.out)
    size = model.stat().st_size
    shard = args.shard_mb * 1024 * 1024
    chunks_dir = out / 'chunks'
    chunks_dir.mkdir(parents=True, exist_ok=True)
    manifest = {
        'format': 'horn-remote-shards-v1',
        'model': model.name,
        'size': size,
        'shard_bytes': shard,
        'header_bytes': min(size, shard),
        'chunks': [],
    }
    with open(model, 'rb') as src:
        offset = 0
        idx = 0
        while offset < size:
            n = min(shard, size - offset)
            name = f'{idx:05d}.bin'
            dst = chunks_dir / name
            with open(dst, 'wb') as f:
                left = n
                while left > 0:
                    b = src.read(min(8 * 1024 * 1024, left))
                    if not b: raise SystemExit('unexpected EOF')
                    f.write(b)
                    left -= len(b)
            manifest['chunks'].append({
                'index': idx,
                'offset': offset,
                'length': n,
                'path': f'chunks/{name}',
                'sha256': sha256(dst),
            })
            print(f'chunk {idx}: {offset}..{offset+n-1} ({n/1024/1024:.1f} MiB)')
            offset += n
            idx += 1
    (out / 'manifest.json').write_text(json.dumps(manifest, indent=2))
    print(f'wrote {out}/manifest.json, {len(manifest["chunks"])} chunks, {size/1024/1024:.1f} MiB')

if __name__ == '__main__':
    main()
