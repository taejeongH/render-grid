# Blender 메모리 격리와 OOM 복구 (#107)

## 지원 범위와 설정

Linux cgroup v2에서 Blender 프로세스 그룹만 별도로 제한한다. 기본값은 격리 비활성화(`NONE`)다. Windows 직접 실행과 기존 Compose의 권한은 변경하지 않는다. CPU 코어 수나 렌더 시간으로 메모리 예산을 추정하지 않는다.

| Worker 환경 변수 | 의미 |
|---|---|
| `WORKER_MEMORY_ISOLATION` | `NONE` 또는 `CGROUP_V2` |
| `WORKER_CGROUP_ROOT` | 운영자가 위임한 Worker 전용 cgroup의 절대 경로 |
| `BLENDER_MEMORY_LIMIT_BYTES` | Blender 프로세스 그룹의 명시적 상한. 1 이상, Long 최댓값 미만 |
| `WORKER_MEMORY_RESERVE_BYTES` | Java Worker와 제어 프로세스에 남길 명시적 예산. 양수 |

전용 부모 cgroup에는 유한한 메모리 상한이 있어야 한다. Blender 상한과 Worker 여유 메모리의 합이 부모 및 관측 가능한 상위 한도를 넘으면 기동을 거부한다. `worker-control` 그룹의 상한은 Worker 여유 메모리와 같아야 하며 Java 자신이 이 그룹에 속해야 한다. JVM의 힙과 네이티브 메모리도 이 한도 안에 들어가도록 운영자가 설정한다. 여유 메모리 설정이 Java의 모든 메모리 부족이나 호스트 전체 OOM을 방지하는 보장은 아니다.

메모리 격리를 켜기 전에 V11 마이그레이션과 메모리 관측 API를 지원하는 서버를 먼저 배포한다. 이전 Worker의 요청은 계속 허용하지만 예산 미보고 Worker에는 OOM 이후 제약된 Task를 배정하지 않는다.

## Linux 실행 준비

운영자는 단일 Worker에 전용 cgroup을 위임하고 자식 생성, 프로세스 이동, memory 컨트롤러 제어 권한을 준비한다. systemd를 사용하는 환경에서는 전용 서비스의 `Delegate`와 `MemoryMax` 설정 등을 검토한다. 공용 cgroup이나 호스트 최상위 cgroup을 Worker에 넘기지 않는다.

`scripts/start_memory_isolated_worker.sh`는 현재 셸을 전용 `worker-control`로 옮긴 다음 부모의 memory 컨트롤러를 활성화하고 Java를 `exec`한다. 부모에 다른 직접 프로세스가 남아 있으면 커널의 제약에 따라 실패한다. 사용 예시는 다음과 같다. 경로와 예산은 실행 환경에 맞춰 먼저 지정해야 한다.

```sh
export WORKER_MEMORY_ISOLATION=CGROUP_V2
export WORKER_CGROUP_ROOT=/운영자가/위임한/cgroup/절대경로
export BLENDER_MEMORY_LIMIT_BYTES=402653184
export WORKER_MEMORY_RESERVE_BYTES=402653184
sh scripts/start_memory_isolated_worker.sh java -Xmx192m -cp 'worker/build/install/worker/lib/*' io.rendergrid.worker.WorkerApplication
```

숫자는 소규모 검증 예시이며 일반적인 Blender 권장 메모리가 아니다. Docker Worker 이미지에는 같은 스크립트를 `/app/start-memory-worker.sh`로 포함한다. 기본 Docker cgroup 마운트는 읽기 전용이므로 환경 변수만 켜서는 사용할 수 없다. 운영자가 제한된 위임을 준비해야 한다. 기본 Compose에 `privileged`나 호스트 cgroup 마운트를 추가하지 않는다. 이번 실제 검증은 호스트 cgroup을 마운트하지 않은 **private cgroup TEST 컨테이너의 privileged 권한**으로 수행했다. 이는 운영 권한 구성의 검증을 대신하지 않는다.

## 실행 및 보고

1. 등록 전에 cgroup v2, 전체 예산, Worker 소속과 실제 자식 제어 파일 쓰기 권한을 검증한다. 실패하면 무제한 실행으로 돌아가지 않고 기동을 중단한다.
2. 등록할 때 물리 `memoryBytes`와 별도로 `renderMemoryLimitBytes`를 보고한다.
3. Attempt마다 새 cgroup을 생성한다. `memory.max`, `memory.swap.max=0`, `memory.oom.group=1`을 설정한다.
4. 실행 셸이 **Blender를 exec하기 전에** 자기 PID를 이동한다. PID는 유지되므로 기존 로컬 저널의 프로세스 식별을 사용한다. 실행 후 옮기는 방식의 초기 메모리 집계 누락을 피한다.
5. 종료 후 `cgroup.events`의 `populated=0`으로 하위 그룹을 포함한 전체 종료를 확인한다. 남은 프로세스는 그룹 단위로 종료하고 실제 종료를 기다린다. 확인하지 못하면 슬롯을 반환하지 않는다.
6. `memory.peak`와 `memory.events.local`을 읽어 로컬 보고와 서버 Attempt 이력에 보관한 뒤 그룹을 제거한다. peak는 파일 캐시 등을 포함하는 cgroup 최고 사용량이며 RSS가 아니다.

`oomCount > 0`과 `oomKillCount > 0`이 함께 확인되어야 `MEMORY_LIMIT_EXCEEDED`다. 종료 코드 137이나 `oom_kill`만으로는 해당 그룹의 한도 초과를 단정하지 않는다. 취소와 인터럽트는 기존 취소 경로를 유지한다. 실패 전이와 재배정 규칙은 [상태 모델](state-model.md#blender-메모리-부족-107), 공개 필드는 [API 명세](api-spec.md#blender-메모리-관측-107)를 따른다.

## 장애 경계와 남은 제한

- 그룹 종료를 확인하지 못하거나 cgroup.kill이 실패하면 슬롯과 미확정 실행 저널을 유지한다. 중단 확인이나 새 실행을 허용하지 않는다. 종료 상태 조회 실패와 관측값 조회 실패는 구분한다.
- 그룹 종료를 확인한 뒤 memory.events.local 또는 memory.peak 조회가 실패하면 관측값 없이 기존 실행 결과를 보고한다. OOM을 추정하지 않는다. 빈 그룹 삭제 실패도 결과 제출과 종료 확인을 막지 않는다. 오류는 원인 및 suppressed 예외로 보존하고, 삭제되지 않은 빈 그룹은 자동 정리하지 않는다.
- 실패 요청은 OOM 증거를 함께 보내므로 관측 보고가 실패해도 서버가 한 트랜잭션에서 증거와 실패를 저장할 수 있다.
- 관측 보고만 도착하고 실패 요청이 유실되면 Lease 만료 복구가 저장된 OOM 증거와 등록 예산을 확인해 같은 메모리 제약을 적용한다. 만료 Attempt를 FAILED로 바꾸거나 권한을 복원하지 않는다.
- 두 요청 모두 서버에 도착하지 않았다면 서버는 OOM을 알 수 없다. 이 경우 기존 Lease 복구를 사용하므로 같은 예산의 재실행이 발생할 수 있다. 실패 보고의 영속 재전송 기능은 추가하지 않았다. 로컬 `report.json`과 로그는 진단용으로 보존한다.
- 더 큰 Worker 존재 여부는 실패 수락 시점의 생존 정보 기준이다. 이후 그 Worker가 중단되면 제약을 유지한 PENDING Task가 기다릴 수 있다. 다른 Worker에 무조건 재배정하지 않는다.
- 프로세스 강제 종료 후 남은 cgroup을 자동 삭제하지 않는다. 기존 저널 복구로 미종료 실행을 확인한 뒤 운영자가 **비어 있는 해당 Worker 전용 그룹만** 정리한다. 활성 그룹을 재사용하거나 일괄 삭제하지 않는다.
- 초기 메모리 요구량 예측, GPU VRAM, 다중 렌더 슬롯, Windows Job Object, 호스트 전체 OOM 복구는 지원 범위가 아니다.

커널 동작 근거: [Linux cgroup v2 문서](https://docs.kernel.org/admin-guide/cgroup-v2.html), [Docker 메모리 제한 문서](https://docs.docker.com/engine/containers/resource_constraints/).
