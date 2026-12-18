"""Run from the repo root with the precompiled JVM probe and two host JNI libraries."""
import csv
import ctypes
import hashlib
import math
import os
from pathlib import Path
import subprocess
import threading
import time

ROOT = Path(".tools/nav-bench")
JAVA = ".tools/jdk17/bin/java.exe"
ORDER = ["best", "linear"]
PERIOD = 32_000_000


def probe(method, mode):
    cmd = [JAVA, f"-Djava.library.path={ROOT / method}", "NavProbe", mode]
    out = subprocess.check_output(cmd, text=True, timeout=40)
    return [line.split(",") for line in out.splitlines()]


def busy(stop):
    # A native hash on a large buffer releases the Python GIL.
    data = bytes(1024 * 1024)
    while not stop.is_set():
        hashlib.sha256(data).digest()


def cpu():
    idle, kernel, user = (ctypes.c_ulonglong() for _ in range(3))
    if not ctypes.windll.kernel32.GetSystemTimes(*map(ctypes.byref, (idle, kernel, user))):
        raise ctypes.WinError()
    return idle.value, kernel.value + user.value


def run(label, writer):
    stats = {}

    def record(method, stage, ns):
        writer.writerow((label, method, stage, ns))
        stats.setdefault((stage, method), []).append(int(ns))

    start = cpu()
    for i in range(20 if label == "idle" else 10):
        for method in ORDER[::1 if i % 2 == 0 else -1]:
            for mode in ("cold", "warm"):
                (init, first), = probe(method, mode)
                if mode == "warm":
                    record(method, "prewarm", init)
                record(method, mode, first)
    for mode in ("burst", "paced"):
        for method in ORDER if label == "idle" else reversed(ORDER):
            for part, cost, total in probe(method, mode):
                if mode == "paced":
                    record(method, "paced-call", cost)
                    record(method, "paced-total", total)
                else:
                    record(method, part, cost)
    end = cpu()
    usage = 1 - (end[0] - start[0]) / (end[1] - start[1])
    print(f"{label} system busy {100*usage:.1f}%, times in us, nearest rank")
    print("stage        method       n       p50       p95       p99        max   >32ms")
    for (stage, method), values in sorted(stats.items()):
        values.sort()
        n = len(values)
        times = [values[math.ceil(q * n) - 1] / 1000 for q in (0.5, 0.95, 0.99, 1)]
        print(f"{stage:12} {method:6} {n:7}", *(f"{t:10.1f}" for t in times),
              f"{sum(x > PERIOD for x in values):6}")


if __name__ == "__main__":
    with (ROOT / "timing.csv").open("w", newline="") as f:
        writer = csv.writer(f)
        writer.writerow(["load", "method", "stage", "ns"])
        run("idle", writer)
        stop = threading.Event()
        workers = min(10, max(1, (os.cpu_count() or 1) - 2))
        threads = [threading.Thread(target=busy, args=(stop,), daemon=True)
                   for _ in range(workers)]
        # Bound contention even if a subprocess stalls.
        timer = threading.Timer(120, stop.set)
        timer.start()
        try:
            for t in threads:
                t.start()
            print(f"Starting load with {len(threads)} hash workers", flush=True)
            time.sleep(1)
            run("loaded", writer)
            if stop.is_set():
                raise RuntimeError("load expired before the end of the run")
        finally:
            timer.cancel()
            stop.set()
            for t in threads:
                t.join()
