"""C1 실험의 런타임 전제를 확인한다. fixture/helper/공유 제한 실험은 실행하지 않는다."""
import argparse
import ctypes
from ctypes import wintypes
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def free_memory():
    # OS 메타데이터만 읽는다. 메모리 할당 실험이나 권한 변경을 하지 않는다.
    class MemoryStatus(ctypes.Structure):
        _fields_ = [('length', wintypes.DWORD), ('load', wintypes.DWORD)] + [
            (name, ctypes.c_ulonglong) for name in ('total', 'available', 'pageTotal',
                'pageAvailable', 'virtualTotal', 'virtualAvailable', 'extended')]
    status = MemoryStatus()
    status.length = ctypes.sizeof(status)
    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel.GlobalMemoryStatusEx.argtypes = [ctypes.POINTER(MemoryStatus)]
    kernel.GlobalMemoryStatusEx.restype = wintypes.BOOL
    if not kernel.GlobalMemoryStatusEx(ctypes.byref(status)):
        raise OSError('Windows 가용 메모리를 확인하지 못했습니다.')
    return status.available


def filesystem(path):
    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel.GetVolumeInformationW.argtypes = [wintypes.LPCWSTR, wintypes.LPWSTR,
        wintypes.DWORD, ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p,
        wintypes.LPWSTR, wintypes.DWORD]
    kernel.GetVolumeInformationW.restype = wintypes.BOOL
    name = ctypes.create_unicode_buffer(64)
    if not kernel.GetVolumeInformationW(path.anchor, None, 0, None, None, None, name, len(name)):
        raise OSError('로컬 파일시스템 종류를 확인하지 못했습니다.')
    return name.value


def jdk_release(home):
    properties = {}
    for line in (home / 'release').read_text(encoding='utf-8').splitlines():
        key, separator, value = line.partition('=')
        if separator and key in ('IMPLEMENTOR', 'JAVA_VERSION', 'JAVA_RUNTIME_VERSION', 'OS_ARCH'):
            properties[key] = value.strip('"')
    return properties


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--parent', type=Path, required=True)
    parser.add_argument('--run-id', required=True)
    parser.add_argument('--java-home', type=Path, required=True)
    parser.add_argument('--expected-vendor', required=True)
    parser.add_argument('--expected-runtime-version', required=True)
    args = parser.parse_args()
    run_id = uuid.UUID(hex=args.run_id).hex
    if run_id != args.run_id or os.name != 'nt':
        raise ValueError('Windows와 새 UUID 실행 식별자가 필요합니다.')
    parent = args.parent.resolve(strict=True)
    if args.parent != parent or args.parent.is_symlink():
        raise ValueError('실행 부모 경로를 명시적으로 확인해야 합니다.')
    source = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    if subprocess.check_output(['git', 'status', '--porcelain'], cwd=ROOT, text=True).strip():
        raise ValueError('실행 소스가 clean이 아닙니다.')
    home = args.java_home.resolve(strict=True)
    if not (home / 'bin/java.exe').is_file():
        raise ValueError('명시한 JDK에 java.exe가 없습니다.')
    properties = jdk_release(home)
    # 배포판 일치만 확인한다. 이 결과를 NOSHARE 지원이나 실험 승인으로 승격하지 않는다.
    matches = (properties.get('IMPLEMENTOR') == args.expected_vendor and
               properties.get('JAVA_RUNTIME_VERSION') == args.expected_runtime_version and
               properties.get('JAVA_VERSION', '').startswith('21.') and
               properties.get('OS_ARCH') == 'x86_64')
    started = time.monotonic()
    root = parent / ('c1-preflight-' + run_id)
    root.mkdir(exist_ok=False)
    (root / '.c1-preflight-owned').write_text(run_id, encoding='ascii')
    evidence = {
        'schemaVersion': 1, 'runId': run_id, 'sourceCommit': source,
        'toolSha256': sha256(Path(__file__)), 'observedAtEpochSeconds': time.time(),
        'status': 'BLOCKED' if not matches else 'NOT_TESTED',
        'reason': 'SELECTED_JDK_DOES_NOT_MATCH_EXPLICIT_EXPECTATION' if not matches else 'RUNTIME_FEATURE_PROBE_REQUIRED',
        'environment': {'os': platform.system(), 'osVersion': platform.version(),
            'filesystem': filesystem(parent), 'jdkRelease': properties,
            'runtimeProvider': None, 'providerStatus': 'NOT_PROBED',
            'freeMemoryBytes': free_memory(), 'freeDiskBytes': shutil.disk_usage(parent).free},
        'feature': {'NOSHARE_WRITE': 'NOT_TESTED', 'NOSHARE_DELETE': 'NOT_TESTED'},
        'budget': {'hostNewBytes': 16 * 1024**2, 'payloadLogicalReadBytes': 16 * 1024**2,
            'proposedJvmHeapBytesEach': 128 * 1024**2, 'proposedJobBytes': 512 * 1024**2,
            'proposedCpuCount': 1, 'proposedSeconds': 120, 'proposedHandshakeSeconds': 5},
        'counts': {'suiteRuns': 0, 'featureProbes': 0, 'fixturesCreated': 0,
            'helperJvms': 0, 'experimentJvms': 0, 'servicesStarted': 0, 'payloadReadBytes': 0},
        'cleanup': {'experimentResourcesCreated': False, 'experimentResourcesToReclaim': 0,
            'privatePreflightLedgerRetained': True},
    }
    evidence['preflightElapsedSeconds'] = time.monotonic() - started
    target = root / 'preflight-evidence.json'
    target.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(json.dumps({'runId': run_id, 'status': evidence['status'],
        'reason': evidence['reason'], 'rawSha256': sha256(target)}))


if __name__ == '__main__':
    main()
