#!/usr/bin/env python3
"""Serve a manifest + shard folder with HTTP Range reconstruction.

  python serve_shards.py F:\\work\\gh\\qwen_remote --port 19081
Endpoints:
  GET /manifest.json
  GET /model       (Range: bytes=start-end)
  GET /chunks/<name>
"""
import argparse, base64, json, os, re
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = None
MANIFEST = None
AUTH = None
CHUNKS = []
SIZE = 0

def load(root):
    global ROOT, MANIFEST, CHUNKS, SIZE
    ROOT = Path(root)
    MANIFEST = json.loads((ROOT / 'manifest.json').read_text())
    CHUNKS = MANIFEST['chunks']
    SIZE = int(MANIFEST['size'])

def chunk_for(off):
    # currently shards are contiguous; binary search works for that layout
    lo, hi = 0, len(CHUNKS) - 1
    while lo <= hi:
        mid = (lo + hi) // 2
        c = CHUNKS[mid]
        if off < c['offset']: hi = mid - 1
        elif off >= c['offset'] + c['length']: lo = mid + 1
        else: return c
    return None

class H(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    def log_message(self, fmt, *args):
        if args and str(args[0]).startswith('GET /model'):
            print(fmt % args, flush=True)
    def check_auth(self):
        if AUTH is None: return True
        if self.headers.get('Authorization', '') == AUTH: return True
        self.send_response(401)
        self.send_header('WWW-Authenticate', 'Basic realm="horn-shards"')
        self.end_headers()
        return False

    def do_HEAD(self):
        if not self.check_auth(): return
        if self.path.split('?')[0] == '/manifest.json':
            b = json.dumps(MANIFEST).encode()
            self.send_response(200); self.send_header('Content-Length', str(len(b))); self.end_headers(); return
        if self.path.split('?')[0] != '/model':
            self.send_response(404); self.end_headers(); return
        self.send_response(200); self.send_header('Content-Length', str(SIZE)); self.send_header('Accept-Ranges','bytes'); self.end_headers()
    def do_GET(self):
        if not self.check_auth(): return
        path = self.path.split('?')[0]
        if path == '/manifest.json':
            b = json.dumps(MANIFEST).encode()
            self.send_response(200); self.send_header('Content-Type','application/json'); self.send_header('Content-Length', str(len(b))); self.end_headers(); self.wfile.write(b); return
        if path.startswith('/chunks/'):
            f = (ROOT / path.lstrip('/')).resolve()
            if not str(f).startswith(str(ROOT.resolve())) or not f.is_file():
                self.send_response(404); self.end_headers(); return
            data = f.read_bytes(); self.send_response(200); self.send_header('Content-Length', str(len(data))); self.end_headers(); self.wfile.write(data); return
        if path != '/model':
            self.send_response(404); self.end_headers(); return
        start, end = 0, SIZE - 1
        rng = self.headers.get('Range')
        if rng:
            m = re.match(r'bytes=(\d+)-(\d*)', rng)
            if m:
                start = int(m.group(1)); end = int(m.group(2)) if m.group(2) else SIZE - 1
        if start >= SIZE:
            self.send_response(416); self.send_header('Content-Range', f'bytes */{SIZE}'); self.end_headers(); return
        end = min(end, SIZE - 1); length = end - start + 1
        self.send_response(206 if rng else 200)
        self.send_header('Content-Type','application/octet-stream')
        self.send_header('Content-Length', str(length))
        if rng: self.send_header('Content-Range', f'bytes {start}-{end}/{SIZE}')
        self.send_header('Accept-Ranges','bytes')
        self.end_headers()
        off = start
        while off <= end:
            c = chunk_for(off)
            if c is None: break
            rel = off - c['offset']
            want = min(end - off + 1, c['length'] - rel)
            f = (ROOT / c['path']).resolve()
            if not str(f).startswith(str(ROOT.resolve())) or not f.is_file():
                break
            with open(f, 'rb') as fh:
                fh.seek(rel)
                while want > 0:
                    b = fh.read(min(1024 * 1024, want))
                    if not b: break
                    try: self.wfile.write(b)
                    except (BrokenPipeError, ConnectionResetError): return
                    want -= len(b); off += len(b)

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('root')
    ap.add_argument('--port', type=int, default=19081)
    ap.add_argument('--auth', default='', help='user:password for HTTP Basic auth')
    a = ap.parse_args()
    global AUTH
    if a.auth:
        AUTH = 'Basic ' + base64.b64encode(a.auth.encode()).decode()
    load(a.root)
    print(f'serving {a.root}: {SIZE/1024/1024:.1f} MiB in {len(CHUNKS)} shards on :{a.port}', flush=True)
    ThreadingHTTPServer(('0.0.0.0', a.port), H).serve_forever()

if __name__ == '__main__':
    main()
