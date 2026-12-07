"""G2만을 위한 고정 비Java helper다. import는 marker를 쓰거나 작업을 시작하지 않는다."""
import sys

sys.dont_write_bytecode = True
import argparse
import hashlib
import json
import os
from pathlib import Path
import time


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--run-id', required=True)
    parser.add_argument('--source-commit', required=True)
    parser.add_argument('--helper-sha256', required=True)
    parser.add_argument('--python-sha256', required=True)
    args = parser.parse_args()
    root = args.root
    owned = False
    try:
        if (not sys.flags.isolated or not sys.flags.no_site or not sys.flags.dont_write_bytecode or not sys.dont_write_bytecode
                or len(args.run_id) != 32 or len(args.source_commit) != 40
                or any(c not in '0123456789abcdef' for c in args.run_id+args.source_commit)):
            raise ValueError('고정 helper 실행 계약이 다릅니다.')
        if (not root.is_absolute() or root.resolve(strict=True) != root or root.is_symlink() or root.is_junction()
                or (root/'.g2-owned').read_text(encoding='ascii') != args.run_id):
            raise ValueError('helper 소유 root가 다릅니다.')
        owned = True
        if Path(__file__).stat().st_size > 4*1024**2 or Path(sys.executable).stat().st_size > 4*1024**2:
            raise ValueError('helper metadata hash 한도 초과입니다.')
        if hashlib.sha256(Path(__file__).read_bytes()).hexdigest() != args.helper_sha256:
            raise ValueError('helper 소스 결합이 다릅니다.')
        if hashlib.sha256(Path(sys.executable).read_bytes()).hexdigest() != args.python_sha256:
            raise ValueError('helper 실행 이미지 결합이 다릅니다.')
        binding = {'runId': args.run_id, 'sourceCommit': args.source_commit, 'pid': os.getpid(),
                   'helperSha256': args.helper_sha256, 'pythonSha256': args.python_sha256}
        def write(name, value):
            if (root.resolve(strict=True) != root or root.is_symlink() or root.is_junction()
                    or (root/'.g2-owned').read_text(encoding='ascii') != args.run_id):
                raise ValueError('helper marker가 변경됐습니다.')
            data = (json.dumps(value, indent=2)+'\n').encode('utf-8')
            if len(data) > 4096: raise ValueError('helper metadata 한도 초과입니다.')
            staged = root/(name+'.tmp')
            with staged.open('xb') as stream: stream.write(data)
            if (root/name).exists(): raise ValueError('helper 원장을 덮어쓰지 않습니다.')
            staged.replace(root/name)
        write('helper-ready.json', {**binding, 'phase': 'READY', 'atMonotonic': time.monotonic(),
                                    'pythonVersion':list(sys.version_info[:3]),
                                    'runtimeFlags':{'isolated':bool(sys.flags.isolated),'noSite':bool(sys.flags.no_site),
                                                    'noBytecode':bool(sys.flags.dont_write_bytecode)}})
        deadline = time.monotonic()+5
        release = root/'release.json'
        while not release.exists():
            if time.monotonic() >= deadline: raise TimeoutError('helper release 대기가 끝났습니다.')
            time.sleep(.01)
        if release.stat().st_size > 4096: raise ValueError('release metadata 한도 초과입니다.')
        message = json.loads(release.read_text(encoding='utf-8'))
        if any(message.get(key) != value for key, value in binding.items()):
            raise ValueError('release 결합이 다릅니다.')
        write('helper-result.json', {**binding, 'phase': 'RELEASED', 'atMonotonic': time.monotonic()})
        return 0
    except BaseException as failure:
        if owned:
            # 원인 원문/경로/stack 없이 자기 root에만 실패 유형을 한 번 남긴다.
            try:
                if (root.resolve(strict=True) != root or root.is_symlink() or root.is_junction()
                        or (root/'.g2-owned').read_text(encoding='ascii') != args.run_id): return 1
                with (root/'helper-failure.json').open('xb') as stream:
                    stream.write(json.dumps({'phase': 'HELPER', 'failureType': type(failure).__name__}).encode('utf-8'))
            except BaseException:
                return 71
        return 70


if __name__ == '__main__':
    raise SystemExit(main())
