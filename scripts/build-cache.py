#!/usr/bin/env python3
"""
Build precompiled Processing.o and Processing_defaults.o
for the current platform into cache/<platform>/.

Run this on each target platform before creating a release.
The CI workflow (build-cache.yml) runs this on Linux, Windows, and macOS runners.

Flags used are conservative (no -march=native) so the .o files work on any
x86-64 machine, not just the build machine.
"""
import os, sys, subprocess, platform, shutil
from pathlib import Path

root    = Path(__file__).parent.parent
src     = root / "src"
procH   = src / "Processing.h"
procCpp = src / "Processing.cpp"
defCpp  = src / "Processing_defaults.cpp"

def platform_subdir():
    s = platform.system().lower()
    m = platform.machine().lower()
    if s == "windows":   return "windows-x64"
    if s == "darwin":
        return "macos-arm64" if ("arm" in m or "aarch64" in m) else "macos-x64"
    return "linux-x64"

def find_gpp():
    # Windows: check portable gcc first, then MSYS2
    if platform.system() == "Windows":
        appdata = os.environ.get("APPDATA", "")
        portable = Path(appdata) / "CppMode/gcc/mingw64/bin/g++.exe"
        if portable.exists(): return str(portable)
        for p in [r"C:\msys64\mingw64\bin\g++.exe",
                  r"C:\msys2\mingw64\bin\g++.exe"]:
            if Path(p).exists(): return p
    return "g++"

def run(cmd, desc):
    print(f"  {desc}...")
    r = subprocess.run(cmd, capture_output=True, text=True)
    if r.returncode != 0:
        print(f"  FAILED: {r.stderr[:500]}")
        sys.exit(1)
    print(f"  OK")

subdir   = platform_subdir()
cacheDir = root / "cache" / subdir
cacheDir.mkdir(parents=True, exist_ok=True)

gpp = find_gpp()
print(f"Platform: {subdir}")
print(f"Compiler: {gpp}")
print(f"Cache:    {cacheDir}")

isMac = platform.system() == "Darwin"
isWin = platform.system() == "Windows"

# the newest standard this g++ knows (c++2c needs g++ 14)
STD = next((f"-std={v}" for v in ("c++2c", "c++23", "c++20", "c++17")
            if subprocess.run([gpp, f"-std={v}", "-x", "c++", "-fsyntax-only", "-"],
                              input="", capture_output=True, text=True).returncode == 0), "-std=c++17")

includeFlags = ["-I", str(src)]
if isMac:
    for prefix in ["/opt/homebrew", "/usr/local"]:
        if Path(prefix + "/include").exists():
            includeFlags += ["-I", prefix + "/include"]
            break

import subprocess as _stub_sp, sys as _stub_sys, pathlib as _stub_pl
_stub_sp.run([_stub_sys.executable, str(_stub_pl.Path(__file__).with_name('stub-libprocessing.py'))], check=False)
defines = ["-DPROCESSING_HAS_STB_IMAGE", "-DPROCESSING_HAS_STB_TRUETYPE"]

# FreeType (optional, Linux): hinted glyphs for sharper text. Only Processing.o
# is built with it. The link flags go in a marker file so CppBuild adds them.
import shutil as _sh, subprocess as _sp, sys as _sys
ftFlags = []
ftMarker = cacheDir / "freetype.flags"
ftMarker.unlink(missing_ok=True)
if _sys.platform.startswith("linux") and _sh.which("pkg-config"):
    _c = _sp.run(["pkg-config", "--cflags", "freetype2"], capture_output=True, text=True)
    _l = _sp.run(["pkg-config", "--libs", "freetype2"], capture_output=True, text=True)
    if _c.returncode == 0 and _l.returncode == 0:
        ftFlags = _c.stdout.split() + ["-DPROCESSING_USE_FREETYPE"]
        ftMarker.write_text(_l.stdout.strip() + "\n")
        print("FreeType: enabled (" + _l.stdout.strip() + ")")
if not ftFlags:
    print("FreeType: not used (stb_truetype only)")

# 1. Build Processing.o
procO = cacheDir / "Processing.o"
print(f"\nBuilding Processing.o...")
run([gpp, STD, "-O2",
     *includeFlags, *defines, *ftFlags,
     "-c", str(procCpp), "-o", str(procO)],
    f"Processing.cpp → {procO.name}")

# 2. Build Processing_defaults.o
defO = cacheDir / "Processing_defaults.o"
if defCpp.exists():
    print(f"\nBuilding Processing_defaults.o...")
    run([gpp, STD, "-O2",
         *includeFlags, *defines,
         "-c", str(defCpp), "-o", str(defO)],
        f"Processing_defaults.cpp → {defO.name}")

# What it was built from, so the mode builds it again after the source changes
# (the same files in the same order as engineSource() in CppBuild.java)
import hashlib
sha = hashlib.sha1()
for n in ("LibProcessingBackend.h", "Processing.cpp", "Processing.h", "ProcessingBackend.h", "Processing_defaults.cpp"):
    if (src / n).exists(): sha.update((src / n).read_bytes())
(cacheDir / "source.txt").write_text(sha.hexdigest() + "\n")

print(f"\nDone. Cache files in {cacheDir}:")
for f in sorted(cacheDir.iterdir()):
    print(f"  {f.name}  ({f.stat().st_size // 1024} KB)")
