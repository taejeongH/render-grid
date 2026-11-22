# #107 Blender 메모리 격리 검증

## 변경과 설계 판단

Blender의 메모리 부족이 Java Worker까지 종료시키지 않도록 Linux cgroup v2의 자식 그룹으로 분리했다. 격리 방식, 명시적인 Blender 상한과 Worker 여유 메모리, 대용량 Worker가 없을 때 FAILED 종료는 사용자 결정에 따른다. Windows 직접 실행과 격리 비활성화 경로는 유지한다.

Blender를 시작한 후 PID를 이동하면 초기에 할당한 메모리가 부모 그룹에 남을 수 있어, 셸이 자신의 PID를 먼저 이동하고 Blender로 exec한다. 기존 PID 기반 저널과 단일 슬롯, Heartbeat 실행 구조는 유지한다. 종료한 그룹의 peak와 로컬 OOM 카운터를 읽고 프로세스가 없음을 확인한 다음 정리한다.

서버는 물리 메모리 대신 등록된 Blender 예산을 사용한다. OOM 이후 `실패한 예산 + 1바이트`를 Task의 하한으로 저장하며 정확한 필요 메모리로 간주하지 않는다. 더 큰 예산의 생존 Worker가 있으면 기존 backoff와 최대 3회 재시도 예산을 사용하고, 없으면 FAILED다. 실패 요청만 도착해도 증거를 함께 저장한다. 관측 보고만 도착했으면 Lease 만료 복구에서 증거를 재사용한다. 수동 재실행에는 보완된 Worker가 필요하다.

기본 PULL, TEST 중앙 FIFO/Fastest, Job → Worker Lock 순서, 후보 확정 시 재검사, 취소 우선 처리, 기존 결과 복구 자격은 유지한다. 별도 우선순위 스케줄러는 추가하지 않았다. 설정과 지원 제한은 [실행 문서](../worker-memory-isolation.md)를 따른다.

## 자동 테스트

| 검증 | 결과 |
|---|---|
| 서버 단위 테스트 | 257개 중 254개 성공, 기존 Windows 심볼릭 링크 테스트 3개 제외 |
| Worker 단위 테스트 | 59개 성공 |
| 실제 PostgreSQL 통합 테스트 | 136개 성공 |
| 기존 실제 Blender 회귀 테스트 | 서버 8개, Worker 6개 성공 |
| Python 검증 도구 테스트 | 2개 성공 |

총 465개 성공, 3개 제외다. Gradle XML 결과를 기준으로 집계했다. 실행 명령은 `:server:test :worker:test`, `:server:integrationTest`, `:server:blenderTest :worker:blenderTest`, `python -m unittest discover -s scripts -p test_verify_memory_isolation.py`다. PostgreSQL과 Blender 경로는 환경 변수로 지정했다.

추가 검증은 OOM 증거의 정수 타입과 누락 호환성, 동일 보고의 멱등성 및 peak 변경 충돌, 같은 예산과 예산 미보고 Worker 제외, 더 큰 Worker 재배정, 대용량 Worker 부재와 수동 재실행, 일반 종료 코드 137의 기존 재시도, 등록 예산 위조 거부, 관측 보고 후 실패 요청 유실, 중앙 모드의 메모리 제약 및 FIFO 유지, 확정 시 예산 재검사를 포함한다. 기존 취소, Lease 경계, 동시 실패 및 재실행 회귀 테스트도 통과했다.

## 실제 Linux 프로세스 검증

실제 서버, PostgreSQL 18.6, Java Worker와 Blender 5.2.3을 연결했다. 성능 측정이 아니라 상태와 격리의 정확성 검증이다.

- PULL: `data/issue107-linux-20261122g/summary.json`의 완료된 PULL 사례.
- TEST 중앙 모드: `data/issue107-linux-20261122h/summary.json`의 완료된 CENTRAL_LONG_POLL 사례.
- 두 실행의 서버 및 Worker JAR SHA-256은 동일하다. [정규화한 증거](107-memory-isolation.evidence.json)에 해시와 상태를 보관했다.
- Linux는 Docker Desktop의 cgroup v2, 커널 `6.6.87.2-microsoft-standard-WSL2`다. Worker당 CPU 제한은 3코어, 전체 메모리는 2GiB다. Java 제어 그룹은 384MiB, Blender는 작은 Worker 384MiB와 큰 Worker 1.5GiB다.
- privileged 권한은 호스트 cgroup을 마운트하지 않은 private cgroup TEST Worker에만 사용했다. 기본 Compose 권한은 변경하지 않았다.
- 정상 입력은 32×24, 4 samples다. OOM 입력은 같은 기본 장면의 1024×1024, 1 sample이다. 일반 강제 종료와 취소에는 실행 시간을 확보한 기존 512×512 장면을 사용했다.

| 실제 관측 | PULL | TEST 중앙 |
|---|---:|---:|
| OOM peak | 402,653,184 B | 402,653,184 B |
| 로컬 oom / oom_kill | 1 / 2 | 3 / 2 |
| 대용량 Worker 부재 | Task 및 Job FAILED | Task 및 Job FAILED |
| 동일 작은 Worker의 후속 정상 렌더 peak | 178,724,864 B | 178,376,704 B |
| 후속 정상 렌더 | COMPLETED | COMPLETED |
| Java Worker 생존 및 Heartbeat 갱신 | 확인 | 확인 |
| 큰 Worker 추가 후 수동 재실행 | COMPLETED | COMPLETED |
| 복구 렌더 peak | 1,080,823,808 B | 1,081,204,736 B |
| 일반 SIGKILL | RENDER_ERROR, oom=0 | RENDER_ERROR, oom=0 |
| 사용자 취소 | CANCELLED, 메모리 하한 없음 | CANCELLED, 메모리 하한 없음 |
| 전체 예산을 넘는 설정의 기동 | 등록 전에 거부 | 등록 전에 거부 |

실제 대용량 Worker 복구는 FAILED 이후 Worker를 추가하고 수동 재실행한 경로다. **이미 등록된 큰 Worker로의 자동 재배정**은 PostgreSQL 통합 테스트에서 확인했으며 이 실제 Blender 경로와 구분한다. 취소 확정 후 로컬 저널 삭제는 기존 계약이므로 삭제된 report.json을 다시 요구하지 않는다. 취소는 서버 상태와 메모리 하한 부재로 확인했다.

## 검증 도구 수정과 제외한 실행

이전 원본 `data/issue107-linux-20261122a`부터 `f`까지의 진단 자료는 보존하며 최종 통과 표본으로 합치지 않았다. 4096 및 2048 해상도 장면은 복구 Worker의 1.5GiB도 초과해, 두 예산 사이에서 완료 가능한 1024 장면으로 조정했다. 이는 메모리 경계 검증용 입력 조정이며 정책이나 재시도 조건 변경이 아니다.

도구에서는 페이지 응답 필드(items), 이력 정렬, 모드별 출력 경로 분리, 취소 확정 후 저널 정리 계약을 반영했다. `g`에서 PULL은 끝까지 통과했으나 중앙 서버의 기동 중 readiness 503을 도구가 실패로 처리했다. 이 응답을 기동 완료까지 기다리도록 수정한 후 `h`에서는 중앙 모드만 실행했다. 저장소 분리와 readiness 대기에는 도구 단위 테스트를 추가했다. 실행별 도구 스냅샷과 SHA-256을 보존했다.

## 자원 및 보관

- 이슈 연결 이름: `rendergrid-issue-107`. 컨테이너에 `io.rendergrid.issue=107`, `com.docker.compose.project=rendergrid-issue-107` 라벨을 사용했다.
- 재사용 이미지: `rendergrid-claim3-20261109-worker`, ID `sha256:d6041d370c811afb8b5e17e07ffed68d4e3222915723758d796e1cb9e775292e`.
- 현재 JAR와 기동 스크립트를 읽기 전용으로 연결했다. Dockerfile에는 기동 스크립트 복사만 추가했으며 새 이미지는 빌드하지 않았다.
- 전용 DB: `rendergrid-issue-107-test-postgres`, localhost 15447. DB는 tmpfs이고 명명 볼륨을 추가하지 않았다. 종료 전 `data/issue107-final/database.sql`로 덤프를 검증해 보관하고 DB 컨테이너도 정지했다. 검증 서버는 localhost 15448만 공개했다.
- Docker 기본 주소 풀 소진으로 전용 `198.19.107.0/24`~`198.19.113.0/24` TEST 네트워크를 사용했다. 실행 도구에는 `--network-subnet`으로 주입하며 특정 PC의 주소를 기본값으로 넣지 않았다.
- 호스트 원본은 `data/issue107-*`에 남긴다. Git에는 상세 로그와 저널 자격을 올리지 않고 이 보고서와 작은 상태 요약만 포함한다. 열린 PR의 컨테이너는 정지하여 보존하고 이후 [정리 절차](../docker-lifecycle.md)를 따른다.

## 미검증 범위와 한계

운영자의 제한된 cgroup 위임과 systemd 서비스 구성, 호스트 전체 OOM, Windows 메모리 격리, GPU VRAM은 검증하지 않았다. 이번 Linux 검증은 private cgroup TEST 권한 조건에 한정된다. 성공적인 cgroup 격리만으로 모든 호스트 메모리 장애에서 Worker 생존을 보장하지 않는다.

보고와 실패 요청이 모두 서버에 도착하지 않은 네트워크 장애에서는 서버가 OOM을 모를 수 있다. 이 경우 기존 Lease 복구가 같은 예산의 재실행을 만들 수 있다. 실패 보고 영속 재전송, 비정상 종료 잔여 cgroup 자동 삭제, 메모리 크기 자동 추정은 이번에 추가하지 않았다. 운영 기본값 PULL과 격리 NONE을 유지했다.

## PR 리뷰 이후 추가 검증

프로세스 시작 전 실패와 cgroup 종료·관측·삭제 실패의 재현 및 수정 결과는 [실패 경계 추가 검증](107-memory-boundaries.md)을 따른다. 위의 최초 검증 이력은 유지한다.
