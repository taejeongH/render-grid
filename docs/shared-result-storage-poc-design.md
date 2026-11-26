# 공유 디스크 결과 전달 PoC 설계안 (#139)

상태: **검토용 제안**. 기준 main `13970ddcfd4f5e619bb953eabce3bea2f971417d`.
이 문서는 구현·운영 전환 승인이 아니다. 제품/하네스 코드, DB 스키마, API 계약, Lease/재시도/보관 정책은 바꾸지 않았다.
파일 생성·전송·DB/컨테이너·Blender 실행이나 성능 실험은 수행하지 않았다. 후속 이슈는 이 문서 안의 초안뿐이다.

## 1. 목적과 근거

현재 경로는 Worker 로컬 결과 → HTTP → 서버 staging → 서버 Attempt 원본 → DB 확정이다.
검토할 대안은 Worker 로컬 결과 → 공유 디스크의 Attempt별 임시/준비 파일 → 서버 검증/소유권 확정이다.
큰 본문을 HTTP로 중계하지 않는 것과 데이터 복사·서버 I/O가 없어지는 것은 다르다.
공유 디스크가 다른 호스트에 있고 서버가 SHA/형식을 검사하면 해당 읽기는 서버 네트워크·스토리지 비용이다.
공유 장치의 CPU/디스크로 비용을 옮긴 것을 시스템 전체 비용 절감으로 표현하지 않는다.

[#134 실제 HTTP 보고서](verification/result-transfer-134-http.md)는 최대16MiB급, 순차3회/동시2개 wave1회의
제한된 기준선이다. EXR 최초 PUT 중앙407.33ms, candidate PUT495.68ms, adopt42.83ms였으나
수백MiB~GiB, 다양한 EXR 패스, 원격 공유 장치, 실제 렌더 산출물에 일반화할 수 없다.
서버·클라이언트가 같은 JVM이고 DB fixture를 썼다는 한계와 원시 증거는 원래 보고서를 유지한다.

### 현재 구현에서 유지할 책임

경로는 저장소 루트 기준이며 아래 실제 파일/메서드를 읽었다. 표의 `server/...`는
`server/src/main/java/io/rendergrid/server/domain`, `worker/...`는 `worker/src/main/java/io/rendergrid/worker`다.
기존 명세는 이 문서보다 우선한다.

| 책임 | 실제 근거와 이번 설계의 제약 |
| --- | --- |
| 전송·설치 | `worker/.../WorkerApiClient.java#uploadOutput/uploadCandidate`: ofFile,5초 제한. `server/.../output/service/OutputService.java#upload`: 전/후 짧은 Job Lock, stage/첫 검증은 밖. `OutputStorage#stage/install`: 스트림 기록+force 후 atomic move, 중복은 mismatch. 전체 heap 적재·이중 전체 복사를 가정하지 않음 |
| 정상 확정 | `OutputService#complete/lockOwned`: Job Lock, Worker·currentAttemptId·상태·Lease 검사, inspect/형식 검사, RenderOutput·Task·Attempt·Job 원자 커밋, 마지막 Lease 재검사. 파일 존재만으로 완료하지 않음 |
| 복구·채택 | `ResultCandidateService#check/upload/adopt/decision/confirmStopped`, `RecoveryCredential#fingerprint`: 별도 secret·원래 입력·round·started/실제 중단·크기/SHA/형식·취소/기존 성공을 검증. 이전 권한은 복원하지 않고 같은 round의 결과 하나만 확정 |
| 실행 fencing | `TaskAssignmentService#claim/assignNext`, `AttemptExecutionService`, `TaskAttempt`: currentAttemptId·Worker·Lease·executionRound와 상태 검사가 권한 경계. 별도 새 fencing token으로 바꾸지 않음. 원래 배정의 Job→Worker Lock 순서 유지 |
| 로컬 보존 | `worker/.../ResultJournal.java#ready/verify/discard`, `SubmissionRecovery#submit/recover`: 로컬 결과+식별 기록을 내구 저장, 작은 check 뒤 정상/후보 제출. 인증된 최종 판정 전 파일 보존, 소진·서버 장애·일반404는 삭제 허가 아님 |
| 취소·중단 | `TaskCancellationService#cancel/confirm`, `ResultCandidateService#confirmStopped`: 논리 Lease 만료와 물리 중단을 구분, 중단 미확인 슬롯 재사용 금지. 공유 파일 닫힘/복사 완료를 Blender 중단 증명으로 대신하지 않음 |
| 삭제·정리 | `JobDeletionService#delete/cleanupFiles/deleteLockedJob`: Project→Job Lock, 종료·pending stop 재검사, DB 그래프+영속 정리 목록 커밋 후 파일 삭제. `ProjectDeletionService#progress`는 분석 사용·실행 종료를 기다리고 마지막에 Project 행 제거 |
| 파일 범위 | `JobDeletionStorage#delete`: 루트·부모 링크 방어와 없는 파일 멱등 처리. `OutputStorage#attemptCleanupPaths`는 Attempt 원본/캐시/로그를 열거하나 현재 공용 upload staging은 식별 불가라 제외. 새 경로를 자동 포함한다고 가정하지 않음 |
| 다운로드 | `OutputQueryService`, `OutputQueryController#download/downloadZip`, `OutputStorage#confirmedFile`: DB 확정 결과만 개별/ZIP 스트림. 사용자 파일명과 내부 Attempt 키를 구분. 서버 HTTP 다운로드는 그대로 남으므로 하향 전송 비용이 사라지지 않음 |

정책 근거: [상태 명세](state-model.md#결과-제출-복구와-이전-결과-채택-93), [아키텍처](architecture.md),
[요구사항](requirements.md)의 FR-032/040/041, [ERD](erd.md), [#133 소유권](file-ownership-diagnostics.md),
[#136 보존 우선 경계](verification/project-upload-compensation-136.md).
Project ZIP·압축 해제본·metadata workspace는 결과 공유 영역으로 옮기지 않는다.
읽기 대조한 회귀 근거는 `ResultCandidateServiceTest`의 `adoptsExpiredSourceWithoutRevivingItAndRequestsPhysicalStopOfReplacement`,
`confirmedNewResultWinsAndRepeatedOldCandidateCannotOverwriteIt`, `cancellationAndManualExecutionRoundChangeAreExplicitDispositions`,
`JobDeletionIntegrationTest`의 `fileFailurePersistsCleanupAcrossRestartAndRetry`와
`cleanupDatabaseFailureKeepsListAndRetryAcceptsAlreadyDeletedFiles`다. 이번에 실행한 테스트는 아니다.

## 2. 전달과 확정의 분리

### 논리 경로와 소유자 제안

아래 이름은 PoC의 예이며 확정 API/운영 경로가 아니다. 양쪽 mount 절대 경로가 달라도 논리 storage ID와
서버가 계산한 상대 key로 대응한다. Worker가 UNC/절대 경로·URL을 지정해 서버가 임의로 여는 방식은 제외한다.

| 영역 | 제안한 내용 | 작성·수정 권한 |
| --- | --- | --- |
| Worker 로컬 | 기존 result-recovery 내 결과/저널 | 원래 Worker. 서버 최종 판정 전 보존 |
| 공유 incoming | `attempt-results/{attemptId}/incoming/{transferId}.part` → 닫힌 ready 파일 | 해당 실행에 허용된 filesystem principal만. API Worker ID와 OS/SMB/NFS 신원이 같다고 가정하지 않음 |
| 공유 최종 | `attempt-results/{attemptId}/result` | 서버/신뢰된 storage publisher만. 기존 값 덮어쓰기 금지 |
| DB | RenderOutput의 storage path·생성 Attempt, Task의 currentAttemptId | 서버만 업무 검증 후 변경. 파일 생성/rename은 DB 권한을 만들지 않음 |

Attempt 부모와 최종 영역은 서버 소유, Worker는 incoming 하위만 쓰는 형태를 우선 검토한다.
최상위 전체 쓰기 권한이나 부모의 자식 삭제 권한을 주면 최종 파일 보호가 깨진다.
현재 상대 결과 키를 유지할 수 있는지부터 PoC에서 확인하고 새 StorageKind/엔티티를 먼저 만들지 않는다.
공유 incoming을 같은 Attempt 하위에 두어도 기존 정리 목록의 범위·소유권·진행 중 복사 보호는 별도 검증해야 한다.
현재 공용 staging처럼 식별 불가능한 곳에 저장하고 자동으로 정리된다고 설명하지 않는다.

```mermaid
flowchart LR
    L[Worker 로컬 결과와 저널] -->|실제 F bytes 복사| I[공유 incoming: Worker 쓰기]
    I -->|닫기와 동기화 후 ready| R[준비된 파일: 아직 DB 미확정]
    R -->|권한 격리 또는 보호 복사와 검증| P[서버 소유 최종 파일]
    P -->|Job Lock 아래 자격 재검사| D[RenderOutput와 Task 완료]
    D -->|인증된 최종 응답| L
    D --> Q[기존 서버 개별 및 ZIP 다운로드]
```

### 정상 및 만료 결과 sequence 제안

```mermaid
sequenceDiagram
    participant W as Worker
    participant S as 공유 디스크
    participant A as Server
    participant D as DB
    W->>W: 렌더 종료와 원본 저널 내구 저장
    W->>A: 기존 stopped 및 작은 check
    A-->>W: NORMAL 또는 후보 UPLOAD 판정
    W->>S: 고유 part에 실제 바이트 복사
    W->>S: 쓰기 채널 동기화 후 close, ready publish
    W->>A: Attempt, round, fingerprint, size, format, SHA, 논리 key 통지
    A->>D: 짧은 소속 및 자격 확인
    A->>S: 안전한 핸들 확보, 형식과 바이트 검증, 최종 publish
    A->>D: Job Lock, 현재 권한 또는 후보 자격 재검사
    A->>D: 단일 RenderOutput 및 상태 확정
    A-->>W: 기존 완료 또는 채택 최종 판정
    W->>W: 기존 저널 처분 계약에 따른 정리
```

check는 예약이 아니다. 복사 사이에 취소·Lease 만료·재할당·수동 재실행이 생길 수 있어 최종 업무 검사도 필요하다.
복사 내내 DB Lock을 유지하지 않는다. 반대로 오래 걸린 검증을 Lock 밖으로 옮겨 안전하다고 임의 확정하지 않는다.
보호된 불변 파일 확보와 검사 시점·마지막 Lease 재검사를 함께 설계하고 기존 정상/후보 확정 로직을 재사용한다.
기존 execution_stopped_at는 Blender 종료 관측이지 이후 shared copy의 쓰기 핸들 종료 증명이 아니다.
copy 취소/핸들 종료와 기존 cancelled 확인·슬롯 반환이 어떻게 연결되는지도 후속 PoC에서 검증해야 한다.
기존 pending stop 목록만으로 새 파일 writer까지 보호된다고 가정하지 않는다.
새 notify의 URL/응답 DTO·5초 제한 적용 방식은 후속 구현 이슈에서 결정한다. 이번에 제품 API를 추가하지 않는다.
로컬 원본의 SHA 등 기존 저널 정보로 재통지 key를 재구성할 수 있는지 우선 검토하며 새 영속 업로드 세션을 강제하지 않는다.

## 3. 보안·파일시스템 전제: 성능 전에 결정할 것

API 토큰/복구 비밀값과 공유 디스크 자격증명은 별개다. 기존 #93은 내부 Worker가 올바른 입력을 렌더한다고
신뢰하지만, HTTP Worker에게 서버 파일시스템 쓰기 권한을 주지는 않는다. 이 차이를 무시하면 보안 동등 비교가 아니다.

| 대안 | 이점 | 비용과 한계 |
| --- | --- | --- |
| T. 신뢰된 Worker가 close를 지키고 서버가 같은 파일을 최종 영역으로 rename | 추가 전체 복사를 줄일 가능성 | 기존 writable handle·ACL·다른 Worker 접근이 차단되는지 미확인. 악의적 Worker 방어와 동등하다고 주장 불가. 기능 PoC에만 한정 가능 |
| P. 서버/신뢰된 publisher가 새 inode/file object에 복사하고 그 보호 복사본을 검증·publish | Worker가 원래 파일을 계속 바꿔도 최종 영역 쓰기 권한을 분리하기 쉬움 | 추가 F bytes 읽기/쓰기, 원격 공유라면 서버 네트워크 재통과 가능. 목표 이득을 상쇄할 수 있음 |
| E. 공유 장치가 검증 가능한 불변 publish/권한 격리를 제공 | 보호와 복사 절감을 함께 얻을 가능성 | 현재 장치·설정·권한 근거 없음. NFS/SMB 일반 기능으로 보장한다고 가정하지 않음 |

**추천:** 첫 기능 PoC는 T의 신뢰 전제를 명시한 격리 실험으로 범위를 제한할 수 있다. 운영 보안 동등성까지
요구한다면 P를 비교 비용에 포함하거나 E의 실제 장치 보장을 먼저 입증해야 한다. 선택은 사용자 검토 사항이다.
rename/chmod/ACL 변경만으로 이미 열린 쓰기 핸들까지 안전해진다고 확정하지 않는다.
서버가 최종 파일을 완전히 검증한다면 공유 파일 읽기는 여전히 비용이다. Worker 제공 hash만 믿고 이 읽기를
생략하면 검증 계약 변경이므로 성능 개선으로 슬쩍 포함하지 않는다.

검증할 조건:

- 서버가 소속 Attempt·root·허용 key를 계산하고 path traversal, 링크, reparse/junction, 하드링크와 교체 경합을 거부한다.
  `normalize`/`realPath` 뒤 다른 파일로 바뀌는 TOCTOU가 있어 경로 검사만으로 충분하다고 주장하지 않는다.
- 공유 경로를 읽을 핸들·파일 identity와 보호 최종 파일의 identity를 연결한다. 열린 핸들의 권한과 변경 가능성은 플랫폼별 확인 대상이다.
- 같은 FileStore라 해도 atomic/no-replace/durability를 묶어 가정하지 않는다. atomic move 미지원은 조용한 비원자 복사로 대체하지 않고 미지원으로 기록한다.
- `ATOMIC_MOVE`는 기존 목적지를 무조건 보존하는 portable no-replace 옵션이 아니다. 서버 전용 최종 영역·목적지 고유성·직렬화와 실제 provider 동작을 검증한다.
- close/force 성공, 서버 재읽기 가시성, rename 원자성, 디렉터리/파일의 전원 장애 내구성은 다른 성질이다.
  NFS/SMB 캐시·mount 옵션·OS/JDK·서버/장치의 sync 계약을 기록하기 전에는 보장하지 않는다.

공식 근거: [Java21 Files.move](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/file/Files.html#move(java.nio.file.Path,java.nio.file.Path,java.nio.file.CopyOption...))는
atomic move의 기존 대상 처리와 다른 FileStore/provider의 한계를 명시한다.
[FileChannel.force](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/channels/FileChannel.html#force(boolean))는
로컬 장치와 비로컬 파일의 보장 차이 및 프로그램 간 캐시 가시성 한계를 설명한다.
[Windows 파일 보안](https://learn.microsoft.com/en-us/windows/win32/fileio/file-security-and-access-rights)은
생성 시 ACL과 rename/move를 구분한다. 이는 현재 NFS/SMB 환경에서 직접 검증한 결과가 아니다.

## 4. 파일 상태와 실패 처리

아래 파일 상태는 설명용이며 새 Task/Attempt DB 상태가 아니다.

```mermaid
stateDiagram-v2
    [*] --> LocalRetained: 기존 결과와 저널
    LocalRetained --> Copying: 새 part
    Copying --> Ready: close와 publish
    Ready --> Protected: 보호와 검증
    Protected --> DBConfirmed: 정상 완료 또는 후보 채택
    DBConfirmed --> LocalDisposition: 인증된 최종 판정
    Copying --> UnknownRetained: 중단 또는 식별 불충분
    Ready --> UnknownRetained: 통지 불명 또는 대상 삭제
    Protected --> UnknownRetained: DB 확정 불명
```

| 경계 | 남을 수 있는 상태 | 서버 판정·복구·보존 |
| --- | --- | --- |
| 부분 복사·Worker 종료 | 로컬 결과/저널과 part | part를 정상 결과로 취급하지 않음. 재시작은 기존 로컬 저널에서 다시 check. #133 UNKNOWN, 자동 삭제 없음 |
| close/force/ready rename 실패, 공유 공간 부족·단절 | part 또는 ready 존재 여부 불명 | 오류/cause 보존, DB 확정 금지, 로컬 보존. 다른 경로로 성공한 것처럼 fallback하지 않음 |
| ready 뒤 notify 유실 | 공유 ready와 로컬 결과, DB 미확정 가능 | 동일 Attempt/바이트 재통지. 이미 확정됐다면 멱등 최종 판정. 파일 존재를 완료 영수증으로 삼지 않음 |
| 검증/최종 publish 후 Server 재시작 또는 DB 결과 불명 | 보호 최종 파일과 미확정/확정 DB | DB와 원본을 재대조, 기존 complete/check/adopt로 재검사. 참조 가능 파일을 보상 삭제하지 않음(#136) |
| 복사 중 Lease 만료·새 Attempt 재할당 | 과거 ready와 새 실행 | 정상 complete는 권한 검사로 거부. 과거 결과는 secret/round/fingerprint/실제 중단을 갖춘 후보만 심사. 과거 Lease 복원 금지 |
| 새 Attempt가 먼저 성공 | 기존 확정 결과와 늦은 ready | ALREADY_COMPLETED 등 기존 판정, 기존 결과/바이트 유지. 늦은 파일을 덮어쓰지 않음 |
| 같은 Attempt 중복/서로 다른 바이트 | 여러 part/ready | 같은 바이트는 멱등, 충돌은 거부. 공유 최종 경로 선점/교체 방지 필요. 새 private 잔여는 자동 처분하지 않음 |
| Job 취소·수동 재실행 | 같은 파일이라도 취소/round 변경 | Job Lock 아래 CANCELLED/ROUND_CHANGED 등 기존 판정. copy 완료가 취소·새 round를 이기지 않음 |
| Job/Project 삭제와 지연 통지 | DB 그래프 없음, 잔여/진행 파일 가능 | 기존 pending stop·분석 사용 보호와 영속 목록 유지. 원래 대상 없음의 인증된 판정만 기존 보류 처리 근거. 경로/파일로 DB 행 재생성 금지 |
| 삭제 목록과 공유 incoming 경합 | 작업 중 part를 잘못 지울 위험 | 새 incoming의 소유 범위·복사 종료 보호가 정리 목록과 연결되기 전 자동 정리 금지. 기존 Worker 외 다른 principal을 강제 종료하지 않음 |
| DB 참조 없음·mtime 오래됨 | 정상 복구 대기 또는 orphan 모두 가능 | #133처럼 근거 부족은 UNKNOWN. 나이·확장자만으로 격리/삭제하지 않음 |

## 5. 단계별 PoC와 공정 비교

### A: 같은 PC의 격리 디렉터리 기능 검증

운영 코드 대신 TEST 하네스/adapter에서 시작한다. 새 DB·root·port·소유 프로세스만 쓰고 입력은 Blender에서
새로 만들거나 자기 입력 소유권/hash를 확인해 재사용한다. 큰 바이너리는 Git에 넣지 않는다.
기존 complete/candidate/정리 정책을 재구현하지 않고 위 표의 경계를 실제 서비스에 연결할 최소 지점을 검토한다.
현재 서비스는 고정 Attempt 파일과 HTTP stage를 전제로 하므로 notify에 경로만 넘기면 끝난다고 설명하지 않는다.
보호 복사 P는 기존 검증/설치 경로 재사용 가능성을 먼저 조사한다. T의 zero-extra-copy는 업무 검사 우회를 허용하지 않는다.

검증: 성공과 중복, 작은 부분 복사, notify 응답 유실, 실제 소유 프로세스 종료, 이전/다른 Attempt·round·취소,
링크/경로 교체, 잘못된 크기/SHA/형식, 삭제 목록 재시도와 복사 경합. 먼저 대역·임시 디렉터리, 실제 종료는
소유권을 입증한 뒤 별도 승인 범위다. 같은 PC rename/복사 결과는 NFS/SMB 성능 증거가 아니다.

### B: 실제 별도 공유 파일시스템 성능 검증

준비된 NFS/SMB 장치가 있을 때만 별도 승인한다. Worker·API·storage 호스트, NIC/디스크, mount/캐시/권한,
OS/JDK/프로토콜과 sync 조건을 기록한다. A=현재 HTTP, B=승인한 공유 방식(T/P/E)을 같은 바이트/순서/동시성으로 비교한다.
같은 PC의 명시적 공유 경로는 A 단계에 남기며 네트워크 이득으로 일반화하지 않는다.

공정 조건:

- t0=Blender 결과 파일 닫힘/기존 저널 게시가 끝난 동일 지점, t1=DB 결과 확정과 인증 응답. 결과 생성 시간과 전달 시간을 별도로 기록한다.
- 이미 만든 결과를 재생하면 렌더 제외 전송 비교라고 표시한다. 실제 렌더 포함 Job Makespan과 섞지 않는다.
- Local→shared 복사는 반드시 F bytes를 실제 이동시킨다. source를 shared에 미리 놓고 rename 시간만 B 전송 시간으로 쓰지 않는다.
- stage/force/형식검증/hash/보호 복사/publish/메타데이터 HTTP/DB Lock 대기·유지/다운로드를 분리한다. hash/검증 생략 조건을 다르게 두지 않는다.
- Worker·서버·공유 호스트별 CPU/RSS·NIC·디스크 I/O/peak bytes를 기록한다. 논리 파일 크기, 소켓 본문, NIC wire bytes, 장치 쓰기량은 별도다.
- 순서 AB/BA를 교차하고 입력 해시·mount·예산·JIT/파일 캐시 조건을 동일하게 공개한다. 임의 캐시 제거·다른 프로세스 중지는 하지 않는다.
- 기능 smoke는1회부터, 본 비교는 비용 확인 뒤 최소3쌍을 제안한다. 원시 표본·min/median/max, 작은 N의 P95 한계를 함께 보고한다.
- throughput뿐 아니라 Frame t0→t1, Job Makespan, retry 전송량, 저장 peak, 잘못 확정된 결과0건, 기존 원본/다른 Attempt 바이트 불변을 확인한다.
- 다운로드는 두 방식 모두 서버 HTTP를 유지하는 안이므로 이 경로의 비용도 비교한다. 별도 SMB 공개/직접 다운로드 기능을 끼워 넣지 않는다.

## 6. 워크로드와 예산 초안: 실행 승인 아님

| 단계 | 1회 논리 출력 L | Worker | 의미 |
| --- | ---: | ---: | --- |
| smoke |16MiB×1프레임=16MiB|1, 이후2개 독립 전송|기능·유효성·계측 확인 |
| 중규모 |256MiB×총10프레임=2.5GiB|2|두 Worker가10장을 나눠 처리.20장이 아님 |
| 최대 비교 |512MiB×총20프레임=10GiB|3|세 Worker가20장을 나눠 처리.60장/30GiB가 아님 |

1GiB×100프레임은 제외한다. 실제 유효 파일 크기가 목표와 다르면 실제 크기로 계산하고 padding하지 않는다.
다중 패스/압축/타일/복잡한 EXR을 대표한다고 주장하지 않는다. 실제 렌더의 품질·동일성은 별도다.

디스크 모델: Worker 로컬 총 L, HTTP 최종 L, B 공유 ready L, P의 보호 최종 L을 구분한다.
같은 디스크에서 T rename은 새 L을 만들지 않지만 최초 local→shared 복사는 이미 L을 쓴다.
P는 ready와 보호 최종이 함께 남을 수 있어 단독 B에서 약3L, A/B 결과를 함께 보존하면 약4L이다.
3쌍을 모두 보존하고 로컬 입력 한 벌을 재사용하면 P의 기본 보존량은 `(1+3R)L`, R=3에서10L이다.
여기에 예비 자료 P0, 동시 part/중복/실패 `C×F`, 허용 재시도 수에 따른 추가 파일, DB·로그·ZIP 저장·캐시를 더한다.
전송 실패로 part가 남으면 누적량도 증가한다. peak 보관량과 누적 생성/전송량을 따로 제한한다.

| 제안 gate | 시간·생성 상한 초안 | 실행 전 조건과 보류 기준 |
| --- | --- | --- |
| smoke |15분/4GiB|새 root/DB/소유 프로세스, free8GiB 이상. 기존 예산은 대규모 승인으로 확대 해석하지 않음 |
| 중규모3쌍 |30분/48GiB|기본10L=25GiB+P0/중복/로그를 계산, free64GiB 이상 제안. 예비 비용으로 시간 상한 준수 가능할 때만 |
| 최대1쌍 비용 예비 |30분/48GiB|기본4L=40GiB+추가분을 먼저 산정, free64GiB 이상 제안. 예비 결과는 본 통계에 섞지 않음 |
| 최대3쌍 |60분/128GiB|기본10L=100GiB. P0 등 포함시128GiB를 넘으면 미실행/별도 승인. free160GiB 이상 제안 |

전부 **미측정 가정**이다. #134의15분/4GiB로 중규모·최대 실험을 실행할 수 없다.
표의 L은 한 포맷·한 구성의 한 Job 총 출력이다. PNG/EXR 두 포맷, 실패 재현, 예비 run을 더하면 해당 gate의
시간·누적 생성량·보존량에도 모두 더한다. 포맷/Worker/반복을 바꾸며 같은 승인 예산을 리셋하지 않는다.
보존한 예비 결과를 지우지 않고 상한을 넘기면 자동 정리·예산 리셋 대신 NOT TESTED로 남긴다.
한 프레임씩 생성·전송해 준비 peak를 줄일 수 있지만 최종 결과 누적 L과 복제본은 사라지지 않는다.
실행 전 `예상 누적 bytes / 시간 예산`의 최소 필요 throughput과 실제 작은 예비 비용을 대조하며 완료를 보장하지 않는다.

RAM 초안: 서버 Xmx1GiB/관측RSS2GiB, DB512MiB, 입력 생성은 한 번에1개·관측RSS4GiB, Worker 전송은 bounded
buffer를 제안한다. 동시3 Worker와 장치 캐시·클라이언트·예비 여유를 포함해 free RAM16GiB 이상부터 검토한다.
RSS 감시/ActiveProcessorCount는 OS 하드 격리가 아니다. 플랫폼별 실제 제한 가능 여부와 종료·자원 소유권을 먼저 입증한다.
입력 생성·Blender 렌더가 이 범위를 넘으면 작은 데이터로 대체해 성공이라 쓰지 않고 중단한다.

## 7. 결정할 사항과 후속 이슈 초안

| 결정 | 추천과 대안 | 결정 전 제한 |
| --- | --- | --- |
| 보안 신뢰 모델 | T는 신뢰된 Worker 기능 PoC만. 동등한 최종 변조 방어가 필요하면 P 또는 검증된 E | 운영 적용·zero-copy 성능 주장 금지 |
| storage/OS/권한 | 먼저 격리 로컬 디렉터리, 실제 NFS/SMB는 준비 환경을 정한 뒤 별도 단계 | 프로토콜 일반 보장·실측 성능 미확정 |
| 최종 publish | 서버/publisher만 최종 쓰기. 기존 목적지 무교체와 열린 핸들 검증 필수 | Worker 전체 share 쓰기 금지 |
| API/저널 연결 | 기존 check/round/secret/최종 판정 재사용, 최소 key 재구성 우선 | 제품 endpoint/영속 세션 추가는 후속 설계 검토 |
| 다운로드 | 기존 서버 인증/DB 기준 HTTP·ZIP 유지 | 경로 공개/직접 share URL 미도입 |
| 자원·보존 | gate별 새 예산 승인, run manifest/해시/허용 증거 보존 | 원본·미확정 결과·orphan 자동 삭제/격리 금지 |

다음은 **생성하지 않은 이슈 초안**이다. 선행 조건이 충족되지 않으면 구현하지 않는다.

1. **공유 결과 경로·완료 프로토콜 최소 PoC**: T/P/E 신뢰 모델 결정 → 새 격리 디렉터리와 TEST adapter →
   기존 정상/후보 업무 검사 연결. DoD는 실제 바이트 복사, closed/ready/final 구분, 정상·중복·잘못된 key/SHA/형식,
   원래 소유권·round·취소·기존 성공 불변, 기존 HTTP 회귀. 경로·journal 연결이 커지면 제품 구현 PR을 별도 승인받음.
2. **공유 결과 장애·삭제 경합 검증**: 1의 계약 뒤 실시. 자기 프로세스만 제한적 종료, 부분 copy/notify 유실/재시작/
   만료·재할당/늦은 결과/삭제 목록 경합. DoD는 실제 DB·파일·해시·시각의 PASS/FAIL/BLOCKED 분리, 미확인 실행/파일 보존,
   루트 밖 오삭제0건과 원래 영속 정리 회귀. 전원 장애와 공유 장치 전체 장애는 별도이며 기존 장치에 주입하지 않음.
3. **공정 HTTP 대 공유 전송 비교와 선택**: 1·2 뒤 실제 storage 준비와 gate별 승인. 동일 입력·자원·검증·sync·다운로드,
   AB/BA·원시 표본·누적 바이트/peak·서버/장치 비용을 비교. DoD는 개선/악화 그대로 보고, 작은 표본 일반화 금지,
   HTTP 유지도 유효한 결론. 운영 전환·최적화 PR·S3/MinIO·자동 처분은 포함하지 않음.

현재 완료 근거는 이슈 전문·main 코드/기존 테스트/측정 보고서의 읽기 대조와 문서 정적 점검뿐이다.
소스·테스트·하네스 생성/수정이나 실행 검증은 하지 않았다. 설계 PR은 Draft, #139는 OPEN으로 둔다.
