from __future__ import annotations

import os
from typing import Any


def _reg_dword(root, path: str, name: str, default: int = 0) -> int:
    try:
        import winreg
        with winreg.OpenKey(root, path) as k:
            value, _ = winreg.QueryValueEx(k, name)
            return int(value)
    except Exception:
        return default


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
    return {"dark": dark, "accent": accent, "source": "windows" if os.name == "nt" else "fallback"}
