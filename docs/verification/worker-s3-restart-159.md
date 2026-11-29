# #159 실제 Worker 재시작과 S3 응답 유실 검증

main `f097df044de23707031b036453799de0d4245034` 기준. 제품 코드/설정/DB schema/업무 정책을 바꾸지 않고 검증 하네스만 추가했다. [허용 정보 raw JSON](worker-s3-restart-159-evidence.json)에 PID/시각/영수증/출력 snapshot과 자원 회수를 보존한다. 실제 OS 프로세스 종료는 새로 실행한 전용 Worker Process 객체만 대상으로 했다. 소스의 restart 테스트는 대역이 아닌 서로 다른 WorkerApplication JVM을 실행한다.

## 계획과 결과

정상 입력은 앞서 검증한 empty scene+명시 cube/camera/light, Cycles CPU PNG24×20/1 sample/1 thread다. 외부 경로0 assert와 TEST cap64KiB를 유지했다. Project/Job/PENDING Task 생성은 SQL fixture이며 Job 제출 UI/API 검증이 아니다. 최초 Worker의 register/claim/start/Blender 렌더/허가와 실제 S3 PUT/HEAD/확정 및 다음 Worker의 기동 복구는 제품 코드다. Docker와 새 schema/디렉터리/포트/버킷을 분리했다.

| 경우 | 실제 종료·유실 지점 | 첫 PID→재시작 PID | 최종 판정 |
|---|---|---|---|
| A | 허가 서버200 응답을 Worker에 보내기 전. Worker receipt는 없음, 실제 PUT 전 |35900→8164| 재허가 후 완료. PUT1/출력1, 진행 PASS |
| B | S3가 실제 PUT200/1511B를 수신한 뒤 응답을 Worker에 보내지 않음. receipt PUT_STARTED/version null |20776→200| 안전 PASS, 진행 BLOCKED. 재시작 후 HELD/원본 보존, PUT1/HEAD0/GET0/출력0 |
| C | UPLOADED/exact version 영수증을 읽은 뒤 verify 요청을 서버로 보내기 전 |36404→30452| 저장된 version으로 verify/완료. PUT1/출력1 |
| D | SERVER_VERIFIED 영수증을 읽은 뒤 finalize 요청을 서버로 보내기 전 |29792→32904| finalize 재개. PUT1/출력1 |
| E | finalize 서버200 본문을 proxy가 받은 뒤 Worker에는 응답하지 않음 |8664→27932| 인증 check로 완료를 확인. 출력1/ID·version·기록 시각·rowVersion 불변 |

A는 AUTHORIZED 영수증 이후가 아니라 **허가 응답 수신 전**이다. 따라서 Worker는 최초 transfer UUID를 아직 저장하지 못했다. 최종 DB transfer는1건이며 새 Attempt는 만들지 않았다. C/D는 실제 disk receipt를 관측한 다음 Java 프로세스를 destroyForcibly로 종료하고 같은 work dir로 새 JVM을 기동했다. 모든 경우 Attempt는1건이고 기존 Lease 만료 시각이 바뀌지 않았다는 JDBC assert를 통과했다. Lease를 복원하거나 렌더 권한을 새 프로세스에 넘긴 결과가 아니다.

B의 proxy는 서명에 포함된 Host와 요청 바이트를 그대로 전달했다. Storage200과 version을 테스트만 관측하고 Worker에는 전달하지 않았다. 이 version을 Worker나 제품 판단에 넣지 않았다. 최종 로컬 receipt는 PUT_STARTED/held=true/exactVersionId=null, 원본1511B/hash가 유지됐다. DB 전송은 ISSUED이며 결과를 확정하지 않았다. object PUT1/HEAD0/GET0은 실제 S3 proxy의 계수다. latest를 추측하지 않았다는 안전성과 자동 진행 불가를 분리한다. PUT 본문 **중간** 단절을 재현한 것은 아니다.

A/C/D/E는 완료 후 Reader의 원본200 및 SHA 일치를 확인했고 로컬 journal/receipt가 비었다. 재시작 전에 이미 PENDING 원본이 있었으며 새 Attempt가 없고 PUT1회를 유지했다. 재렌더 없이 제출하는 PENDING 코드 경로와 결과를 확인했지만, 재시작 JVM의 모든 자식 실행을 전수 추적한 것은 아니다.

E는 DB commit 결과 불명이 아니다. 실제 서버200을 proxy가 받은 뒤 Worker 쪽 응답만 차단했다. 재시작은 기존 check의 ACCEPTED를 처리하므로 finalize endpoint를 다시 호출한 사례로 설명하지 않는다. 실제 비교 필드는 output_id/storage_version_id/sha256/RenderOutput created_at/Task updated_at/Attempt finished_at/Job finished_at/ResultTransfer row_version이다. 전후 snapshot은 같고 transfer row_version은1이었다. Attempt 최종 상태 COMPLETED도 관측했다. 그 밖의 모든 테이블·Worker heartbeat 시각이 불변이라는 주장은 하지 않는다.

## 하네스 첫 실패와 안전 보정

첫 run `c6ff856794f14f7a8dd6481592731ca6`은51.797초에 A guard에서 FAIL, 나머지4건 SKIP했다. 실제 허가 경계에 도달했고 PENDING/정상 PNG와 DB ISSUED를 보존했지만 Worker의 모든 descendant가 없어야 한다는 가정이 실패했다. 의도한 restart는 수행하지 않았고 테스트 종료 회수만 했다. 남은 자식의 정체는 기록하지 못했으므로 UNKNOWN으로 유지한다.

BlenderExecution의 기존 physical-stop 계약은 저장한 렌더 processHandles 종료 확인 후 ready를 게시하는 것이다. 보정 gate는 저널 render PID+start의 종료, 실제 server execution_stopped_at, 살아 있는 소유 Worker 자식의 PID/start/image basename을 확인한다. conhost.exe/OpenConsole.exe만 허용하며 Blender/unknown/live render는 BLOCKED한다. 이를 단위 음성 테스트로 검사했다. 마지막 run에서 실제 살아 있던 자식은 모두 conhost.exe였고 종료 후 해당5 PID가 없음을 확인했다. 이 관측으로 첫 run의 UNKNOWN을 소급 변경하지 않는다. 제품 종료 정책을 완화하지 않았다.

## 테스트와 재현

- Java 단위40 PASS: 새 proxy1/guard2/부분쓰기1과 관련 기존36. 관련 기존은 evidence4/receipt9/Reader9/삭제 pending-stop1/HTTP recovery13이다. 전체 프로젝트 회귀를 반복한 것은 아니다.
- Python3 PASS: main runner 소유권·argv2와 S3 proxy1. 후자는 signed Host/본문/HEAD 길이 보존, socket 응답 drop, 단발 소비를 실제 작은 HTTP 대역으로 검사했다.
- 실제 마지막 run `6b87051279c449d0bf0f6ac6c2207e1d`: JUnit5 기대 판정 통과,80.219초. 기능 완료4건과 B의 안전 PASS/진행 보류1건이다. 초기1 FAIL/4 SKIP를 합쳐 모두 성공했다고 표현하지 않는다.
- 첫 proxy 단위 작성 중 변수 shadowing 컴파일 오류를 수정했다. 실제 제품 오류는 발견하지 않았고 제품 변경0이다.

```text
./gradlew :server:test --tests '*WorkerRestartProxyTest' --tests '*WorkerRestartSafetyTest' --tests '*WorkerS3EvidenceTest' :worker:test --tests '*S3TransferReceiptStoreTest' --no-daemon
python -m unittest scripts.test_worker_s3_fault_proxy scripts.test_verify_worker_s3
```

관련 기본 HTTP/Reader/삭제 guard는 추가로 선택 실행했다. 실제 실행 준비는 :worker:installDist 후 BLENDER_EXECUTABLE을 지정하고 WORKER_S3_RESTART_TEST=true로 `scripts/verify_worker_s3.py`를 사용한다. 이 보고서 이후 추가 실행은 하지 않았다. 지정하지 않으면 원래 정상 테스트를 선택하며 하네스의 기본 동작을 유지한다.

## 격리·비용·한계

두 run 합132.016초로 계획900초 내다. 각 run의 새 PG1CPU/512MiB/tmpfs192MiB, S31CPU/768MiB/tmpfs256+16MiB, 새 프로세스 트리 Windows Job3GiB/CPU affinity, JVM512/256MiB를 사용했다. 실행 전 C약22.98GB/E463.64GB와 RAM약38GiB 여유, running0을 확인했다. 마지막 run의 보존 파일 논리 합계는730376B이며 peak/물리 I/O 측정은 아니다. test-only API proxy는16MiB, S3 proxy는64KiB의 작은 본문만 버퍼링하므로 성능 비교 도구가 아니다.

새 컨테이너4개/자격2개/Windows Job2개를 소유 ID·라벨 확인 후 회수했다. 마지막 run의 검증된 Worker 종료·재시작은5회이며 첫 run의 종료는 정리 목적이다. 기존 DB/컨테이너/볼륨/원본/다른 worktree와 기존 FAIL 자료는 변경하지 않았다. 이미지 캐시는 유지한다. private 로그/.blend/보류된 B 원본과 저널은 각 ignored run 루트에 보존하며 raw secret/URL/journal 원문은 공개하지 않는다. 소스 해시는 실행 시작 시 고정했다.

실제 OS 전원 장애, fsync 중 강제 종료, S3 PUT 본문 중간 단절, Lease 만료/CANDIDATE 재할당, 실제 취소·삭제 경합, FINAL_ACK 저장 후 local discard 중간 crash, JDBC commit unknown은 미검증이다. 부분쓰기 temp와 손상 기록은 임시 디렉터리 fault 단위만 수행했다. HTTP opt-out fallback은 이번 실제 restart에서 바꾸지 않았고 선행 단위/소스 근거를 재사용한다. Reader exact version은 완료한4건에서 확인했고 삭제 pending-stop은 단위 guard만 확인했다.

Storage 권한/version DELETE 공격0, MP/GC0, 운영 활성화0이다. HTTP_DISK/PULL과 S3 비활성 기본값은 유지한다. 이 검증은 기존 기능의 좁은 NORMAL tiny PNG 경계에 한정되며 일반적 장애 복구 완성으로 확대하지 않는다.
