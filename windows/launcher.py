from __future__ import annotations

import argparse
import sys
import threading
import time
import webbrowser
from http.server import ThreadingHTTPServer

from app.config import Config
from app.server import APP, Handler, REMOTE


def main() -> int:
    parser = argparse.ArgumentParser(description="diskinfer Windows launcher")
    parser.add_argument("--browser", action="store_true", help="只打开浏览器，不创建桌面窗口")
    parser.add_argument("--no-window", action="store_true", help="不打开任何窗口，只启动服务")
    parser.add_argument("--port", type=int, default=0, help="覆盖 web 端口")
    args = parser.parse_args()

    cfg = APP.config
    if args.port:
        cfg.update({"web_port": args.port})
    port = int(cfg.get("web_port", 8765))
    url = f"http://127.0.0.1:{port}/"
    srv = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    srv.daemon_threads = True
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    print("=" * 64, flush=True)
    print("diskinfer · Windows Web UI", flush=True)
    print(f"界面地址: {url}", flush=True)
    print("这个终端窗口用于监控日志；关闭窗口会停止服务。", flush=True)
    print("=" * 64, flush=True)

    if args.no_window:
        try:
            while True:
                time.sleep(3600)
        except KeyboardInterrupt:
            pass
        finally:
            REMOTE.stop_all()
            srv.shutdown()
        return 0

    if not args.browser:
        try:
            from PySide6.QtCore import QUrl
            from PySide6.QtWidgets import QApplication
            from PySide6.QtWebEngineWidgets import QWebEngineView
            from PySide6.QtGui import QIcon

            app = QApplication(sys.argv[:1])
            app.setApplicationName("diskinfer")
            view = QWebEngineView()
            view.setWindowTitle("diskinfer · Windows")
            view.resize(1600, 1000)
            view.load(QUrl(url))
            view.show()
            code = app.exec()
            try:
                APP.engine.stop()
                APP.worker.stop()
                APP.cluster.stop()
                REMOTE.stop_all()
                from app.server import GATEWAY
                GATEWAY.stop()
            finally:
                srv.shutdown()
            return int(code)
        except Exception as e:
            print(f"桌面窗口启动失败，改用浏览器: {e}", flush=True)

    webbrowser.open(url)
    print("已打开浏览器。按 Ctrl+C 停止服务。", flush=True)
    try:
        while True:
            time.sleep(3600)
    except KeyboardInterrupt:
        pass
    finally:
        try:
            APP.engine.stop()
            APP.worker.stop()
            APP.cluster.stop()
            REMOTE.stop_all()
            from app.server import GATEWAY
            GATEWAY.stop()
        finally:
            srv.shutdown()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
