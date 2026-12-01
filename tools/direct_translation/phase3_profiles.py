"""Host-only ONNX Runtime profiles; no Android compatibility claims."""
from dataclasses import asdict, dataclass, replace
import ctypes
import gc
import platform


@dataclass(frozen=True)
class Profile:
    threads: int = 2
    arena: bool = False
    pattern: bool = False
    graph: str = "basic"
    prepacking: bool = True
    trim: bool = False
    merged: bool = False


BASE = Profile()
PROFILES = {
    "baseline": BASE,
    "trim": replace(BASE, trim=True),
    "trim-no-prepack": replace(BASE, trim=True, prepacking=False),
    "trim-no-graph": replace(BASE, trim=True, graph="disabled"),
    "trim-extended": replace(BASE, trim=True, graph="extended"),
    "trim-all": replace(BASE, trim=True, graph="all"),
    "trim-one-thread": replace(BASE, trim=True, threads=1),
    "trim-arena": replace(BASE, trim=True, arena=True),
    "trim-arena-pattern": replace(BASE, trim=True, arena=True, pattern=True),
    "merged-trim": replace(BASE, trim=True, merged=True),
    "merged-trim-no-prepack": replace(BASE, trim=True, merged=True, prepacking=False),
}


def session_options(ort, profile):
    options = ort.SessionOptions()
    options.intra_op_num_threads = profile.threads
    options.inter_op_num_threads = 1
    options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
    options.enable_cpu_mem_arena = profile.arena
    options.enable_mem_pattern = profile.pattern
    levels = {"disabled": "ORT_DISABLE_ALL", "basic": "ORT_ENABLE_BASIC",
              "extended": "ORT_ENABLE_EXTENDED", "all": "ORT_ENABLE_ALL"}
    options.graph_optimization_level = getattr(ort.GraphOptimizationLevel, levels[profile.graph])
    if not profile.prepacking:
        options.add_session_config_entry("session.disable_prepacking", "1")
    return options


def release_memory(profile):
    gc.collect()
    if not profile.trim:
        return
    # glibc experiment only. Android's bionic allocator is different.
    if platform.system() != "Linux" or platform.libc_ver()[0] != "glibc":
        raise RuntimeError("malloc_trim profile requires Linux glibc")
    trim = ctypes.CDLL(None).malloc_trim
    trim.argtypes = [ctypes.c_size_t]
    trim.restype = ctypes.c_int
    trim(0)  # zero return is not an error: no pages could be returned.


def profile_metadata(name, profile):
    return {"name": name, **asdict(profile)}