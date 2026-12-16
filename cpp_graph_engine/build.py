"""Cross-platform C++17 build script for cpp_graph_engine (g++ -O3 -std=c++17)."""
from __future__ import annotations

from pathlib import Path
import platform
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent


def find_gpp() -> str | None:
    return shutil.which("g++")


def shared_lib_path() -> Path:
    ext = ".dll" if platform.system() == "Windows" else ".so"
    return HERE / f"libdualgraph{ext}"


def build_all() -> dict[str, object]:
    gpp = find_gpp()
    if not gpp:
        raise RuntimeError("g++ not found on PATH")

    lib = shared_lib_path()
    is_win = platform.system() == "Windows"
    exe_ext = ".exe" if is_win else ""
    test_bin = HERE / f"test_cpp_core{exe_ext}"
    bench_bin = HERE / f"bench_main{exe_ext}"

    shared_flags = ["-O3", "-std=c++17", "-shared"]
    if is_win:
        shared_flags.extend(["-static-libgcc", "-static-libstdc++"])
    else:
        shared_flags.append("-fPIC")

    subprocess.run([gpp, *shared_flags, str(HERE / "c_api.cpp"), "-o", str(lib)], check=True)
    exe_flags = ["-O3", "-std=c++17"]
    if is_win:
        exe_flags.extend(["-static-libgcc", "-static-libstdc++"])
    subprocess.run([gpp, *exe_flags, str(HERE / "test_cpp_core.cpp"), "-o", str(test_bin)], check=True)
    subprocess.run([gpp, *exe_flags, str(HERE / "bench_main.cpp"), "-o", str(bench_bin)], check=True)

    return {
        "compiler": gpp,
        "sharedLib": str(lib),
        "sharedLibBytes": lib.stat().st_size,
        "testBin": str(test_bin),
        "benchBin": str(bench_bin),
    }


if __name__ == "__main__":
    import json

    print(json.dumps(build_all(), indent=2))
