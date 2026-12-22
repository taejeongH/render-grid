"""Windows 전용. JAVA_HOME, BLENDER_EXECUTABLE을 지정하고 python -B scripts/measure_large_exr.py 8 실행.
512와 1024는 별도 승인한 경우에만 사용한다. 실행 폴더에 STOP을 만들면 협력 중단한다.
블로킹 I/O와 OS 호출은 즉시 멈추지 않을 수 있다. PID를 직접 종료하지 않고 서버 정리를 기다린다.
"""
import ctypes as c
import json
import os
from pathlib import Path
import shutil
import struct
import sys
import threading
import time
import uuid

if __package__:
    from . import verify_s3_reader as reader
else:
    import verify_s3_reader as reader

G = 1 << 30
kernel = c.WinDLL("kernel32")
kernel.OpenProcess.restype = c.c_void_p
psapi = c.WinDLL("psapi")


def available():
    status = (c.c_uint64 * 8)()
    status[0] = 64
    if not kernel.GlobalMemoryStatusEx(c.byref(status)):
        raise OSError("물리 메모리 확인 실패")
    return status[2]


def rss(pid):
    handle = kernel.OpenProcess(0x410, False, pid)
    if not handle:
        return 0
    try:
        counters = (c.c_uint64 * 10)()
        if not psapi.GetProcessMemoryInfo(c.c_void_p(handle), c.byref(counters), 80):
            return 0
        return counters[2]
    finally:
        kernel.CloseHandle(c.c_void_p(handle))


def fixture(path, mib, ownership):
    # OpenEXR 2 단일 파트 무압축 스캔라인. 행별 버퍼만 사용한다.
    width, height = {8: (1022, 512), 512: (8190, 4096), 1024: (8190, 8192)}[mib]
    def attr(name, kind, value):
        return name + b"\0" + kind + b"\0" + struct.pack("<I", len(value)) + value

    box = struct.pack("<4i", 0, 0, width-1, height-1)
    channels = b"".join(bytes([v, 0]) + struct.pack("<4i", 2, 0, 1, 1) for v in b"ABGR") + b"\0"
    head = (struct.pack("<II", 20000630, 2) + attr(b"channels", b"chlist", channels)
            + attr(b"compression", b"compression", b"\0") + attr(b"dataWindow", b"box2i", box)
            + attr(b"displayWindow", b"box2i", box) + attr(b"lineOrder", b"lineOrder", b"\0")
            + attr(b"pixelAspectRatio", b"float", struct.pack("<f", 1))
            + attr(b"screenWindowCenter", b"v2f", bytes(8))
            + attr(b"screenWindowWidth", b"float", struct.pack("<f", 1)))
    padding = (mib << 20) - height*(width*16+16) - len(head) - len(attr(b"comments", b"string", b"")) - 1
    head += attr(b"comments", b"string", b"X"*padding) + b"\0"
    ramp = b"".join(struct.pack("<f", i/width) for i in range(width))
    prefix = struct.pack("<f", 1)*width + ramp
    with path.open("xb") as f:
        ownership["source"] = os.fstat(f.fileno())
        f.write(head)
        for i in range(height):
            f.write(struct.pack("<Q", len(head)+height*8+i*(8+width*16)))
        for i in range(height):
            if (path.parent/"STOP").exists():
                raise RuntimeError("입력 생성 중단")
            f.write(struct.pack("<II", i, width*16))
            f.write(prefix)
            f.write(struct.pack("<f", i/height)*width)
            f.write(ramp)
    if path.stat().st_size != mib << 20:
        raise ValueError("EXR 길이 불일치")
    return dict(width=width, height=height, bytes=mib << 20, padding=padding, compression="NONE", channels="RGBA32F")


def sample(root, done, report):
    pidfile = root/"jvm.pid"
    stage = None
    start = time.monotonic()
    previous = start
    while not done.is_set():
        now = time.monotonic()
        report["maxGapMs"] = max(report["maxGapMs"], round((now-previous)*1000))
        previous = now
        disk = shutil.disk_usage(root).free
        ram = available()
        report["diskMin"] = min(report["diskMin"], disk)
        report["ramMin"] = min(report["ramMin"], ram)
        if disk < 5*G or ram < 12*G:
            if not os.path.lexists(root/"STOP"):
                reader.exclusive(root/"STOP", "")
            report["stop"] = True
        try:
            if pidfile.exists():
                pid = int(pidfile.read_text())
                report["jvmPeak"] = max(report["jvmPeak"], rss(pid))
                if stage is None:
                    stage = next(root.glob("application-*/outputs/s3-preview-staging"), None)
            if stage:
                total = 0
                for path in stage.rglob("*"):
                    if path.is_file():
                        total += path.stat().st_size
                        if path.name == "blender.pids":
                            processes = {int(line.split()[0]) for line in path.read_text().splitlines()[1:]
                                         if line and line.split()[0].isdecimal()}
                            value = sum(rss(pid) for pid in processes)
                            if value:
                                report.setdefault("blenderFirst", round(now-start, 3))
                                report["blenderLast"] = round(now-start, 3)
                                report["blenderPeak"] = max(value, report["blenderPeak"])
                                report["maxProcesses"] = max(len(processes), report.get("maxProcesses", 0))
                                report["samples"] += 1
                report["stagePeak"] = max(report["stagePeak"], total)
        except (OSError, ValueError, IndexError):
            report["sampleRaces"] += 1
        done.wait(.1)


def cleanup_source(source, identity, report):
    if not report["monitorExited"]:
        raise RuntimeError("관측 종료 미확인으로 입력을 보존합니다.")
    if report["treeExited"]:
        reader.remove_owned(source, identity)


def main(mib):
    if mib not in (8, 512, 1024) or not (7*G <= shutil.disk_usage(reader.ROOT).free and available() >= 20*G):
        raise RuntimeError("크기 또는 시작 여유 기준 미충족")
    if reader.command("docker", "ps", "--filter", "label=io.rendergrid.disposable=true", "-q"):
        raise RuntimeError("다른 검증 실행 중")
    available_kib = int(reader.command("docker", "run", "--pull=never", "--rm", "--network", "none",
                                       "--read-only", "--memory", "64m", "--entrypoint", "sh",
                                       reader.IMAGE, "-c", "grep MemAvailable /proc/meminfo").split()[1])
    if available_kib < 14*1024*1024:
        raise RuntimeError("Docker 메모리 여유 부족")
    run = uuid.uuid4().hex
    root = reader.new_root(run)
    owner = uuid.uuid4().hex
    reader.exclusive(root/"owner", owner)
    ownership = {}
    print(root, flush=True)
    source = root/"input.exr"
    report = dict(dockerAvailableKiB=available_kib, diskMin=shutil.disk_usage(root).free, ramMin=available(), jvmPeak=0, blenderPeak=0,
                  stagePeak=0, samples=0, sampleRaces=0, maxGapMs=0, intervalMs=100)
    done = threading.Event()
    def observe():
        try:
            sample(root, done, report)
        except Exception as failure:
            report["monitorError"] = type(failure).__name__
            report["stop"] = True
            if not os.path.lexists(root/"STOP"):
                reader.exclusive(root/"STOP", "")

    monitor = threading.Thread(target=observe, daemon=True)
    evidence = {}
    monitor.start()
    try:
        report.update(fixture(source, mib, ownership))
        reader.main(mib, (run, root, owner, ownership["source"]), evidence=evidence)
        if report.get("stop") or not (report["blenderPeak"] > 64*(1 << 20) and report["samples"] and report["jvmPeak"] and report["stagePeak"]):
            raise RuntimeError("중단 또는 측정 누락")
        with (root/"result.png").open("rb") as f:
            header = f.read(24)
            if struct.unpack(">II", header[16:24]) != (report["width"], report["height"]):
                raise RuntimeError("PNG 해상도 불일치")
    finally:
        done.set()
        monitor.join(timeout=5)
        report["monitorExited"] = not monitor.is_alive()
        report["treeExited"] = evidence.get("treeExited", True)
        try:
            cleanup_source(source, ownership.get("source"), report)
        except Exception as failure:
            report["sourceCleanupFailure"] = type(failure).__name__
            raise
        finally:
            report["sourceRemoved"] = not os.path.lexists(source)
            report["remainingWork"] = len(list(root.rglob("work-*")))
            report["temporaryCopies"] = len(list(root.glob("upload-*.tmp")))
            reader.exclusive(root/"measurement.json", json.dumps(report, indent=2))
        print(report, flush=True)
    if report["remainingWork"] or report["temporaryCopies"] or report.get("stop"):
        raise RuntimeError("잔여 작업 또는 중단 신호 확인")


if __name__ == "__main__":
    main(int(sys.argv[1]))
