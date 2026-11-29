# #159 Worker S3 자동 전송 선행 기반

이 문서는 선행 기반 커밋 `b3556db` 당시 범위다. 이후 TEST 자동 연결 코드와 실제 E2E FAIL은 [후속 보고서](s3-worker-single-put-159.md)에 별도로 기록한다.

2026-11-29, main `9100c704cc964b340147e6ad0990078f97dd6d47` 기준. A Reader [PR166](https://github.com/taejeongH/render-grid/pull/166)과 독립적인 B 선행 PR이다. PR166을 합치거나 cherry-pick하지 않았다. 이 PR은 자동 S3 전송 완료가 아니며 실제 Worker/Blender E2E도 수행하지 않았다.

## 변경 이유와 범위

기존 `ResultJournal.ready()`는 결과 크기와 SHA-256을 기록하지만 PNG/EXR 구조 검증을 수행하지 않는다. 서버 S3 검증은 형식 검사를 Worker에 위임하므로 자동 연결 전 같은 검사 기준이 필요하다. 기존 `OutputValidator`의 JDK 파서를 작은 `output-validation` 모듈로 이동했다. package/annotation/예외 생성부를 제외한 파서 본문이 원본과 동일한지 정적으로 대조했다. 서버 wrapper는 기존 OUTPUT_INVALID와 EOF 원인을 보존하고 물리 I/O 실패를 그대로 전달한다. Worker `LocalResultValidator`는 호출 가능한 진입점만 제공하며 기존 렌더/제출 흐름을 바꾸지 않았다. 픽셀 전체 디코딩/렌더 내용 정확성을 보장하는 새로운 검사가 아니다.

기존 `submission.json`에는 transfer/version 정보가 없다. 기존 Entry JSON과 phase를 변경하지 않고 같은 복구 디렉터리 안의 `s3-transfer-NORMAL.json`, `s3-transfer-CANDIDATE.json`으로 목적별 영수증을 분리했다. UUID, PUT mode, Task/Attempt/Worker/round/fingerprint, 형식/크기/whole SHA, 관측 stage, 정확한 version과 HELD 플래그만 저장한다. URL·자격·복구 secret·서버가 반환하지 않은 storage proof는 저장하지 않는다. SERVER_VERIFIED는 향후 서버 VERIFIED 응답 수신 사실을 기록할 자리이며 현재 실제 응답을 관측하거나 검증하는 코드가 아니다.

AUTHORIZED는 version이 없고 UPLOADED 이후는 정확한 비어 있지 않은 version이 필요하다. 같은 기록은 파일을 다시 쓰지 않는다. 단계 후퇴/건너뛰기와 version/transfer/binding 변경은 거부한다. HELD는 마지막 관측 stage/version을 보존하고 자동 해제되지 않는다. NORMAL 다음 CANDIDATE 파일을 만들더라도 이전 NORMAL 증거를 덮지 않는다. 이 상태값은 원격 S3의 상태 보장이 아니라 로컬 관측 기록이다.

영수증 조회는 Entry 결합과 원본 크기/SHA를 확인한다. 없는/손상된/다른 결합의 영수증은 Inspection HELD로 돌려주며 파일을 삭제·수정하거나 자동 전송하지 않는다. 파싱 오류와 로컬 검증 오류의 원인은 내부 Inspection에 보존하며 안전한 toString은 reason만 표시한다. 첫 AUTHORIZED 기록을 명시적으로 쓰는 동작은 가능하나 현재 호출하는 운영 producer는 없다.

## 저장과 실패 경계

기존 ResultJournal의 temp write→file force→ATOMIC_MOVE→Linux 디렉터리 fsync를 좁게 재사용한다. 제출 파일과 영수증은 **각각** 원자적으로 교체할 뿐 두 파일의 동시 commit은 보장하지 않는다. Windows JDK에서는 기존과 같이 디렉터리 채널 fsync를 지원하지 않는다. 원자적 rename과 전원 장애 내구성을 동일시하지 않는다.

이동 실패는 원래 IOException을 보존하고 이번 temp 파일만 정리한다. 정리 실패는 suppressed로 보존한다. 기존 receipt와 결과를 지우지 않는다. AtomicReplace는 실패 주입용 package-private seam이며 기본 동작은 원래 Files.move 옵션 그대로다. 독립 store 간 동시 writer나 프로세스 crash/OS crash를 시험하지 않았다. 현재 synchronized는 store 인스턴스 내부만 직렬화하며 다중 writer 해결책이 아니다. 실제 연결 전 기존 WorkerWorkspace 단일 소유/실행 직렬화와 영수증 저장 순서를 검증해야 한다.

## 검증

고유 Java 단위 **43 PASS / 0 FAIL / 0 SKIP**:

| 테스트 | 건수 | 실제 범위 |
|---|---:|---|
| 기존 서버 OutputValidatorTest + 원인 호환 추가 | 4 | PNG CRC/잘림, scanline/multipart EXR offset/블록, stage I/O 원인, OUTPUT_INVALID/EOF/파일 없음 |
| 기존 서버 OutputQueryHttpTest | 12 | 기존 DISK 조회/다운로드/미리보기/ZIP 계약의 MockMvc 회귀 |
| 기존 서버 OutputHttpTest | 3 | 기존 HTTP 업로드/완료 오류 계약의 MockMvc 회귀 |
| LocalResultValidatorTest | 2 | ImageIO PNG 및 기존 테스트의 작은 합성 EXR 구조, 손상/형식 불일치 |
| S3TransferReceiptStoreTest | 9 | 옛 JSON, 새 store 재조회, 동일 기록 no-write, 손상/결합 오류 HELD, 목적별 이력, 단계/다른 UUID/HELD 거부, atomic move 실패, 원본 변경 |
| 기존 SubmissionRecoveryTest | 13 | 기존 HTTP 제출/응답 실패/후보/재시작 복구 단위 회귀 |

서버와 Worker 컴파일 및 공유 모듈 jar 생성에 성공했다. 기존 fixture를 복사한 합성 EXR은 Blender 결과가 아니다. 처음 추가한 EOF 호환 fixture는 signature만 있어 EOF가 아닌 형식 오류를 만들었다. 파서를 바꾸지 않고 청크 읽기 중 EOF가 나는 fixture로 수정했다. 관련 선택 테스트를 재검증했으며 반복 실행을 고유 테스트 수에 더하지 않았다.

실제 DB/S3/서버/Worker 프로세스/Blender 기동과 네트워크·부하·장애 주입은 모두0이다. 테스트는 새 임시 디렉터리만 사용했다. 다른 작업트리·원본·컨테이너·기존 실험 데이터는 변경하지 않았다. S3 관리/삭제 권한 시험도0이다.

재현:

```text
./gradlew :server:test --tests '*OutputValidatorTest' --tests '*OutputQueryHttpTest' --tests '*OutputHttpTest' :worker:test --tests '*LocalResultValidatorTest' --tests '*S3TransferReceiptStoreTest' --tests '*SubmissionRecoveryTest' --no-daemon
```

## 다음 자동 전송 단계의 선행 조건

1. 선택한 S3 모드에서만 공통 형식 검증과 whole SHA 확인 후 기존 stopped/check 판정을 재사용한다. 기존 HTTP_DISK/PULL 기본값과 PNG/EXR 지원은 그대로 둔다. 아직 새로운 S3 전송 설정이나 모드를 노출하지 않았다.
2. 서버 presign 응답의 transfer/binding을 기록한 뒤 credential 없는 외부 PUT을 별도 client 경로로 수행한다. 서버 Bearer 토큰을 S3로 보내지 않고 URL은 저널/로그에 남기지 않는다.
3. PUT 응답 exact version을 먼저 내구성 있게 저장하고 그 값으로만 verify→finalize/adopt한다. 버전이 유실됐다는 이유로 latest HEAD를 추측하지 않는다. HELD/모호한 응답은 보존한다.
4. NORMAL→CANDIDATE 전환, 이미 성공한 처분, 재시작 및 응답 유실 뒤 정확한 재개 위치를 검증해야 한다. 재렌더 없이 복구하려면 실제 Worker 루프와 작은 실제 Blender 실행이 필요하다.
5. 기존 HTTP SubmissionRecovery와 새 receipt를 섞는 producer를 켜기 전에 최종 인증 처분까지 보존하도록 연결해야 한다. 기존 discard/자동 제출은 이 PR에서 변경하지 않았으므로 새 receipt의 원격 객체 정리나 자동 복구를 대신하지 않는다.

서버 API client 확장, 외부 PUT, version 수신, 실제 verify/finalize/adopt 호출, Worker 자동 연결, GC/MP 및 운영 활성화는 전부 미구현이다. 위 순서를 위한 기반만 제공했으며 새 전송 정책·TTL·크기·보관 수치를 확정하지 않았다. #159는 OPEN으로 남긴다.
