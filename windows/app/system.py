from __future__ import annotations

import os
import platform
from typing import Any


def _reg_dword(root, path: str, name: str, default: int = 0) -> int:
    try:
        import winreg
        with winreg.OpenKey(root, path) as k:
            value, _ = winreg.QueryValueEx(k, name)
            return int(value)
    except Exception:
        return default


def _memory_info() -> tuple[int, int]:
    """Return (total_bytes, available_bytes) on Windows, best effort."""
    try:
        import ctypes

        class MEMORYSTATUSEX(ctypes.Structure):
            _fields_ = [
                ("dwLength", ctypes.c_ulong),
                ("dwMemoryLoad", ctypes.c_ulong),
                ("ullTotalPhys", ctypes.c_ulonglong),
                ("ullAvailPhys", ctypes.c_ulonglong),
                ("ullTotalPageFile", ctypes.c_ulonglong),
                ("ullAvailPageFile", ctypes.c_ulonglong),
                ("ullTotalVirtual", ctypes.c_ulonglong),
                ("ullAvailVirtual", ctypes.c_ulonglong),
                ("ullAvailExtendedVirtual", ctypes.c_ulonglong),
            ]

        status = MEMORYSTATUSEX()
        status.dwLength = ctypes.sizeof(MEMORYSTATUSEX)
        if ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(status)):
            return int(status.ullTotalPhys), int(status.ullAvailPhys)
    except Exception:
        pass
    return 0, 0


def system_info() -> dict[str, Any]:
    total, free = _memory_info()
    return {
        "cpu_count": os.cpu_count() or 0,
        "os": f"{platform.system()} {platform.release()}" if platform.system() else os.name,
        "mem_total": total,
        "mem_free": free,
    }


def windows_theme() -> dict[str, Any]:
    """Return the current Windows app theme and accent colour.

    ColorizationColor is stored as 0xAARRGGBB; the Windows accent is best-effort
    and falls back to the MD3 purple seed when unavailable.
    """
    dark = False
    accent = "#6750A4"
    try:
        apps_light = _reg_dword(
            __import__("winreg").HKEY_CURRENT_USER,
            r"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize",
            "AppsUseLightTheme",
            1,
        )
        dark = apps_light == 0
    except Exception:
        pass
    try:
        color = _reg_dword(
            __import__("winreg").HKEY_CURRENT_USER,
            r"Software\Microsoft\Windows\DWM",
            "ColorizationColor",
            0,
        )
        if color:
            rgb = color & 0x00FFFFFF
            accent = f"#{rgb:06X}"
    except Exception:
        pass
    result = {"dark": dark, "accent": accent, "source": "windows" if os.name == "nt" else "fallback"}
    result.update(system_info())
    return result
