# PR #122 메모리 격리 실패 경계 추가 검증

## 재현 결과와 수정

기존 코드에 실패를 주입한 10개 테스트 중 6개가 실패했다. 프로세스 생성 이전 launcher 파일 생성 실패, ProcessBuilder.start 실패, 시작 직전 취소, 종료 미확인 그룹의 슬롯 보류는 정상 동작했다. 다음 두 문제만 수정했다.

1. `finish()`가 그룹 종료 확인과 메모리 관측값 조회를 함께 수행했다. 이미 종료됐어도 memory.events.local 또는 memory.peak 조회가 실패하면 `memoryScopeStopped`가 false로 남아 슬롯을 반환하지 못했다.
2. 빈 cgroup 삭제 예외가 실행 보고 전에 반환됐다. 슬롯 반환 여부와 별개로 실패 보고, 성공 결과 제출 및 저널 종료 확인이 생략됐다.

종료 확인은 `stopAndAwait()`, 메모리 관측은 `readMemoryUsage()`, 빈 그룹 삭제는 `close()`로 나눴다. 종료를 확인한 즉시 로컬 종료 상태를 기록한다. 그 뒤 관측·삭제 실패는 원인과 suppressed 예외로 남기되 기존 보고·제출·저널 종료 흐름을 계속한다. 메모리 증거를 읽지 못했다면 memoryUsage는 null이며 OOM을 추정하지 않는다. 성공 결과의 준비·로컬 보고 저장에서도 앞선 오류를 덮어쓰지 않는다.

직접 PID 목록만으로는 하위 cgroup의 실행을 놓칠 수 있으므로 `cgroup.events`의 재귀적인 `populated` 값으로 종료를 확인한다. 값이 없거나 읽을 수 없으면 종료로 간주하지 않는다. kill 실패 또는 기존 5초 확인 시간 안에 종료하지 않은 그룹은 슬롯을 보류하고, 그룹 삭제와 중단 확인을 수행하지 않는다. 이 경우 저널을 STOPPED로 바꾸지 않는다. 새로운 자동 복구나 자동 정리는 추가하지 않았다.

테스트에서 자원 생성 실패를 제어하기 위해 내부 클래스의 생성 경계를 package-private 메서드로 분리했다. 외부 인터페이스, 서버 코드와 설정은 변경하지 않았다.

## 경계별 확인

| 주입한 경계 | 종료 및 정리 | 슬롯·보고·저널 결과 |
|---|---|---|
| launcher 파일 쓰기 실패 | 빈 그룹 종료 확인 후 정리 | 슬롯 반환, BLENDER_START_FAILED, STOP_CONFIRMED |
| ProcessBuilder.start 실패 | 생성된 PID 없이 빈 그룹 정리 | 슬롯 반환, 실패 보고, PID 없는 launch 의도를 STOP_CONFIRMED로 종료 |
| 시작 직전 취소 | 프로세스를 생성하지 않고 정리 | 슬롯 반환, EXECUTION_INTERRUPTED 관측, fail 요청 없음 |
| launcher만 종료하고 정상 Blender 결과 없음 | 실제 프로세스 종료와 빈 그룹 확인 | RENDER_ERROR, 종료 코드 127, STOP_CONFIRMED |
| memory.events.local 누락 또는 memory.peak 누락·손상 | 종료 확인은 유지, 삭제도 시도 | 슬롯 반환, 관측값 없이 보고, 원인 예외 보존 |
| 빈 cgroup 삭제 실패 | 종료 확인은 유지, 빈 디렉터리 보존 | 슬롯 반환, 실패 보고 또는 성공 결과 제출 유지 |
| 관측과 삭제 모두 실패 | 두 오류를 함께 보존 | 기존 시작 실패의 suppressed 체인에서 두 오류 확인 |
| 하위 그룹에 프로세스 존재 | 직접 PID 목록이 비어도 그룹 전체 kill | populated=0 이후에만 종료 확정 |
| kill 이후 종료 미확인 | 그룹과 저널 유지 | 슬롯 0, 종료 보고·그룹 삭제 없음 |
| cgroup.kill 쓰기 실패 | 종료를 추정하지 않음 | 슬롯 0, 그룹 삭제 없음 |
| cgroup.events 조회 실패·populated 누락 | 종료를 추정하지 않음 | 슬롯 0, 그룹 삭제·중단 확인 없음 |

메모리 관측·삭제 실패는 실패한 실행뿐 아니라 성공 파일이 만들어진 실행에서도 확인했다. OOM 증거가 확인된 경우에는 빈 그룹 삭제가 실패해도 MEMORY_LIMIT_EXCEEDED 보고와 메모리 예산 재배정 조건을 유지한다. 성공 결과를 제출하고 중복 실행 없이 슬롯을 반환한다. 기본 Pull 저널과 중앙 수신 확인(ACK_CONFIRMED) 저널 경로를 모두 포함했다. 취소 확정 후 로컬 파일 정리 정책, 수신 확인 및 복구 비밀값 계약은 바꾸지 않았다.

## 테스트와 실제 Linux 검증

- 실패 주입: 경계 테스트 18개와 그룹 확인 테스트 2개, 총 20개 성공.
- 전체 Worker 테스트: 기존 59개를 포함한 79개 성공.
- 기존 실제 Blender Worker 회귀: 6개 성공.
- 실행 명령: `:worker:test :worker:blenderTest :worker:installDist`.
- 서버와 API를 변경하지 않았으므로 서버 단위·PostgreSQL 전체 테스트는 불필요하게 반복하지 않았다. 최초 검증 결과는 [기존 보고서](107-memory-isolation.md)에 보존했다.

위의 실패 주입은 일반 파일로 cgroup 제어 파일을 모델링하고 HTTP 응답을 제어한 테스트다. 프로세스 기동·종료에는 실제 Java 자식 프로세스를 사용하지만 커널 OOM 자체를 재현하는 테스트와 구분한다. 파일 쓰기 실패, 누락, 손상과 삭제 실패를 결정적으로 주입했다.

실제 커널은 두 가지로 추가 확인했다.

1. 실제 Linux private cgroup에 `render/nested`를 만들고 sleep 프로세스를 nested 그룹에서 실행했다. render의 직접 PID 목록은 비어 있고 populated=1인 상태였다. 수정한 `stopAndAwait()`가 하위 프로세스를 종료하고 populated=0을 확인했다. 빈 nested 디렉터리로 인해 render 삭제가 실패하는 것까지 확인했다. 검증에서 만든 빈 그룹만 수동으로 정리했다. 결과는 `nestedStopped=true deleteFailureObserved=true oom=0`이었다.
2. 실제 서버·PostgreSQL·중앙 모드 Worker·Blender 5.2.3의 기존 작은 검증을 한 번 수행했다. OOM 이후 Worker 생존과 Heartbeat 갱신, 후속 정상 렌더, 큰 예산 Worker로 수동 복구, 일반 SIGKILL과 취소 구분, 잘못된 전체 예산 거부가 모두 통과했다. 변경한 코드는 Pull과 중앙 모드가 공유하며, 실제 PULL 전체 실행은 반복하지 않았다.

[정규화 증거](107-memory-boundaries.evidence.json)에 테스트 수와 실제 상태, Worker JAR 해시를 보관했다. 원본은 `data/issue107-review-boundaries/`의 수정 전·후 JUnit XML과 커널 probe 로그, `data/issue107-review-linux-20261122/`의 도구 스냅샷·로그·summary.json에 보존한다. TEST 권한 및 자원 제약은 이전 실제 Linux 검증과 같다. 전용 DB는 종료 전 별도 덤프를 보관한다.

## 유지한 제한

운영 기본값 PULL과 메모리 격리 NONE을 유지했다. 새 복구 정책, 종료 미확인 그룹의 자동 재검사, 잔여 cgroup 자동 삭제를 도입하지 않았다. 프로세스가 남았거나 종료 상태를 읽을 수 없는 경우의 슬롯 보류는 의도한 안전장치다. 운영 권한 위임 환경에서의 실제 파일 권한 오류와 호스트 전체 OOM은 별도로 검증하지 않았다.
