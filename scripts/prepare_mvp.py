"""기존 .env와 개발 데이터를 건드리지 않는 #17 검증 설정을 생성한다."""

import argparse
from pathlib import Path
import secrets
import socket


# 전용 경로와 포트를 확인해 격리 설정을 만들며 기존 검증 설정과 비밀 값은 덮어쓰거나 출력하지 않는다.
def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=Path('data/issue17'))
    args = parser.parse_args()
    root = args.root.resolve()
    env_file = root / 'isolated.env'
    if env_file.exists():
        raise SystemExit('기존 검증 설정이 있습니다. 보존하거나 다른 --root를 선택하세요.')
    for port in (18087, 15187, 15487, 15488):
        with socket.socket() as connection:
            connection.bind(('127.0.0.1', port))
    values = {
        'DB_PASSWORD': secrets.token_hex(24), 'TEST_DB_PASSWORD': secrets.token_hex(24),
        'INTERNAL_API_TOKEN': secrets.token_hex(32), 'SERVER_PORT': '18087', 'WEB_PORT': '15187',
        'POSTGRES_PORT': '15487', 'POSTGRES_TEST_PORT': '15488',
        'WORKER_HEARTBEAT_INTERVAL_SECONDS': '2', 'WORKER_LEASE_DURATION': '15s',
    }
    for key, name in [('PROJECTS_DIRECTORY', 'projects'), ('OUTPUTS_DIRECTORY', 'outputs'),
                      ('ANALYSIS_DIRECTORY', 'analysis'), ('WORKER_1_WORK_DIRECTORY', 'worker-1'),
                      ('WORKER_2_WORK_DIRECTORY', 'worker-2')]:
        values[key] = (root / name).as_posix()
    root.mkdir(parents=True, exist_ok=True)
    env_file.write_text(''.join(f'{key}={value}\n' for key, value in values.items()), encoding='utf-8')
    print('격리 설정을 생성했습니다. 비밀 값은 출력하지 않습니다.')


if __name__ == '__main__':
    main()
