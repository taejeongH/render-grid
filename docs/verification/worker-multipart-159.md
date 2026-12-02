# P1-2 첫 slice — Worker Multipart 전송·영속 저널, 최종 확정 미구현

## 결론과 구현 경계

실제 Worker 제출 코드가 기존 EXR 파일을 Multipart로 전송하고 서버 VERIFIED 및 로컬 SERVER_VERIFIED를 기록하는 첫 단계는 통과했다. **P1-2 전체 완료는 아니다.** 이번에는 Multipart 최종 RenderOutput/Task/Job 확정을 연결하지 않았다. 기존 PUT-only finalizer를 무리하게 열지 않고, 로컬 원본을 보존하며 복구의 claim 허용을 차단한다. 활성화한 Worker는 정상 전송 뒤에도 서비스 작업을 계속 처리할 수 없으므로 일반 서비스 설정으로 사용하지 않는다.

서버 제품/DB migration/Output/Reader/GC는 변경하지 않았다. WorkerApplication 소스도 변경하지 않고 기존 SubmissionConfiguration→SubmissionRecovery 호출 경로의 TEST 분기로 연결했다. 실제 검증은 그 제출 코드와 저널을 호출한 **파일 fixture**이며, 실제 WorkerApplication/Blender 실행이나 OS 프로세스 재시작이 아니다. 기존 HTTP_DISK/PULL, S3 TEST 기본 OFF 및 HTTP5초/재시도 기본값을 유지한다.

## 코드 책임과 선택한 작은 범위

- `MultipartConfiguration`: S3 직접 전송 TEST와 별도 Multipart flag, 사용자가 직접 지정한 threshold/part 크기를 함께 검사한다. 운영 threshold/part 기본값은 정하지 않는다. 설정은 [README](../../README.md)에 모았다.
- `MultipartReceipt`/`MultipartReceiptStore`: 입력/목적/회차/Worker 결합, 고정 offset·size·part SHA, 성공 ETag와 transfer/uploadId/target fingerprint를 별도 파일에 기록한다. 기존 ResultJournal의 fsync·atomic rename을 재사용한다. PUT 영수증과 submission.json은 바꾸지 않는다.
- `WorkerApiClient`: 서버 create/part-urls/complete, 메모리에만 둔 presigned URL의 헤더/만료/동일 대상 검증, 고정 파일 범위 스트리밍을 담당한다. 내부 인증은 외부 S3에 보내지 않는다. ETag와 체크섬을 혼동하지 않는다.
- `MultipartSubmission`: 같은 계획의 파트만 재개하며 성공 ETag를 건너뛴다. Create/Complete 결과 불명은 HELD다. 정상 서버 근거는 SERVER_VERIFIED까지만 저장한다.
- `SubmissionRecovery`: 새 파일의 TEST 선택과 기존 receipt 우선 복구, 라운드의 전체 요청 예산, 최종 확정 대기를 담당한다. 기존 PUT receipt는 Multipart 설정을 켜도 PUT으로 계속한다. MP receipt가 있으면 opt-out/threshold 변경으로 HTTP나 PUT에 자동 전환하지 않는다. 두 방식의 기록이 함께 있으면 보존·거부한다.

서버에는 상태 조회 API를 추가하지 않았다. COMPLETE_STARTED 응답이 없으면 정확한 version을 추측하지 않고 HELD로 끝내는 가장 작은 방식을 선택했다. 기존 MP finalizer는 계속409다. NORMAL/CANDIDATE의 새 결과 확정과 COMPOSITE proof를 수용하는 Output 제약은 별도 검토가 필요해 이번 PR에 섞지 않았다.

## 진행과 실패 경계

| 지점 | 처리 | 검증 종류 |
|---|---|---|
| 로컬 형식/whole SHA 검사, 고정 part 계획 | 기존 공통 검증기와 전체 해시 확인 후 파트별 해시를64KiB buffer로 계산 | 단위 및 실제 EXR 전송 |
| PREPARED 저장 뒤 Create 결과 불명 | 실제 요청 전이었더라도 HELD. 새 Create 자동 발급0 | HTTP/파일 대역 음성 |
| part 응답/기록 전 중단 | 같은 uploadId/번호/크기/SHA만 현재 권한으로 재허가해 다시 전송 | 작은 PNG HTTP 대역·객체 재생성 |
| part ETag 기록 후 중단 | 저장한 성공 part는 재전송하지 않음 | 완료 요청 전 예외 대역 |
| 원본/계획·uploadId 변경 | 진행/덮어쓰기 거부, 원본/기존 기록 보존 | 단위/HTTP 대역 |
| 원자 rename 실패·손상 JSON | 기존 기록을 덮지 않고 보존 | 임시 디렉터리 대역 |
| COMPLETE_STARTED 응답 오류/버전 누락 | HELD, latest HEAD/GET/새 Create/Complete 추측0 | HTTP503·응답 fixture 대역 |
| SERVER_VERIFIED | 원본 유지, 다음 복구는 외부 요청 전에 claim 불가 반환 | 단위 및 실제 객체 재생성 |

part 재전송이 허용되는 이유는 최종 object 완료 전 같은 세션의 같은 part를 같은 체크섬 바이트로 다시 쓰기 때문이다. 다른 SHA나 세션으로 바꾸지 않는다. 서버 ListParts/Complete/정확 version HEAD가 최종 검증을 담당한다. 이 정상 경로로 모든 저장소 권한/불변성 공격을 검증한 것은 아니다. 목적이 바뀐 기존 MP 기록을 새 후보 transfer로 자동 전환하지 않는 보수적 한계도 남긴다.

URL/credential/recovery secret은 MP receipt에 저장하지 않는다. submission.json에는 기존 복구 자격이 있으므로 원문을 artifact로 복사하지 않았다. 각 문서는 따로 원자 저장하며 두 파일 동시 commit은 보장하지 않는다. Windows 디렉터리 fsync와 실제 전원 장애는 미검증이다. HELD 자동 해제·파일 삭제·스토리지 Abort/GC는 추가하지 않는다.

## 실제 1회 전송

run `fb98392abb7144ef8f33e5b15d891e1b`가 **PASS**했다. 실행 소스는 clean commit `54be0304ff0d1f23fc7f59c0dcb55a8a4ea9f9e8`이며 원장에 도구/제품별 SHA를 고정했다. 이후 문서와 추가 단위1건의 커밋은 실행 코드와 구분한다. [sanitized raw projection](worker-multipart-159-evidence.json)에 SDK/DB/receipt/자원 근거와 원시 파일 SHA를 보존했다.

| 항목 | 실제 관측 |
|---|---|
| 구성 | 실제 ServerApplication·PG17·SeaweedFS4.55, 독립 클라이언트 JVM에서 실제 WorkerApiClient/SubmissionRecovery/ResultJournal 호출 |
| 입력 | 기존 실제 Cycles CPU 생성 EXR13,685,571바이트. 신규 Blender 실행0 |
| whole SHA | `b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c` |
| TEST 선택 | threshold1,048,576/part5,242,880바이트를 이번 fixture에서 명시. 운영 초기값이 아님 |
| 계획 | offset0/5,242,880/10,485,760, 크기5,242,880/5,242,880/3,199,811. 실제 ETag 세 개를 로컬 기록 |
| 서버 | Create/List/Complete/exact HEAD gateway 각각1회, 모두 DB TX 밖. part ListParts checksum은3개 null |
| 완료 근거 | 실제 Complete/HEAD200, type COMPOSITE, `UtVjpHZ09dNSOAzfUmvydZwHrd62aCjX3dyYunMnHOA=-3` |
| exact version | `67129684dbd492b5a935f5f85aa617f3` |
| PG | VERIFIED/MULTIPART/COMPLETED, rowVersion4. COMPOSITE와 exact version 저장 |
| 로컬 | SERVER_VERIFIED, held=false. whole SHA와 COMPOSITE 별도, 원본 보존 SHA 일치 |
| 객체 재생성 | 새 SubmissionRecovery의 recover=false. receipt 바이트/mtime·DB 행·SDK 관측 그대로 |
| 범위 밖 | Job/Attempt RUNNING, RenderOutput0. finalize/adopt·Reader/ZIP/preview0 |

복구 객체 재생성은 OS kill/restart가 아니다. 실제 WorkerApplication/슬롯·Heartbeat 동작을 새로 관측한 것도 아니다. recover=false를 기존 실행 루프가 claim 차단으로 사용하는 코드를 재사용했다. 이번 실제 근거는 SDK gateway 추가 호출이 없음을 확인하며, 전체 NIC/모든 내부 API 트래픽을 센서로 관측한 것은 아니다. 네트워크 drop이나 DB commit unknown을 실측했다고 주장하지 않는다.

초기 Project/Job/Task만 전용 SQL fixture다. 이후 register→idle Heartbeat→claim→start와 기존 stopped/check, 업로드/Complete는 실제 제품 API다. 렌더 프로세스를 만들지 않은 파일 fixture의 stopped 보고를 실제 Blender 종료 실증으로 해석하지 않는다. 새 NORMAL 전송만 실제 검증했고 CANDIDATE credential 경로는 작은 HTTP 대역이다. Whole SHA는 관리 Worker의 검증/주장이고 COMPOSITE에서 유도하지 않는다.

## 자원과 테스트

새 UUID loopback 포트/버킷/credential, PG512MiB/tmpfs192MiB, Seaweed768MiB/tmpfs256MiB, 서버/클라이언트 heap512/256MiB·ActiveProcessorCount1과 기존 Windows Job을 사용했다. 실행 전 메모리 약33.6GB/C 약20.8GB 여유를 확인했다.600초/호스트 추가128MiB 상한 안에서 실제33.156초·27,393,510바이트를 기록했다. CPU/RSS peak/성능 개선율은 측정하지 않았다. 애플리케이션 해시 buffer와 전체 프로세스 메모리를 혼동하지 않는다.

소유 컨테이너2개 제거, Windows Job 닫힘, private credential/args 부재를 확인했다. 작은 원시 근거/원본/MP 저널은 새 소유 루트에 보존했다. 민감한 submission.json/서명 URL/개인 절대 경로는 커밋하지 않는다. 기존 worktree/DB/볼륨/과거 raw를 변경하지 않았다. 객체/version DELETE·권한 공격0, 기존 플랫폼 BLOCKED 유지다. disposable 컨테이너 회수는 제품 GC 성공을 뜻하지 않는다.

- 전체 비Blender Worker 회귀116건 PASS, skip0. 그 뒤 제품 변경 없이 추가한 PREPARED 결과 불명 음성1건도 PASS. 합산한117건을 하나의 전체 실행이라고 표시하지 않는다.
- 신규 모델/저널/스트림8건과 MP HTTP/중단 대역8건, 기존 PUT 우선 경로1건을 포함한다. 실제 OS restart나 실제 storage fault로 바꾸어 표현하지 않는다.
- Python 소유권4건 PASS, 서버/Worker/검증기 JAR·진단 클래스패스 컴파일 PASS, 정적 검사 PASS. GitHub CI 결과가 아닌 로컬 실행이다.

## 후속 순서와 미검증

1. 별도 PR에서 NORMAL/CANDIDATE MP 최종 확정과 V19 Output의 COMPOSITE/whole SHA 신뢰 경계를 검토해야 한다. 현재 TEST MP는 정상 검증 후에도 보수적으로 새 claim을 막는다.
2. 이후 실제 WorkerApplication+Blender, OS part/reply crash·복구, finalizer 응답 유실과 Reader SHA를 검증한다. 이번 객체 재생성/HTTP 대역으로 대체하지 않는다.
3. 실제 CANDIDATE·Lease 만료/재할당/삭제/취소 경쟁, 권한/버전 보존 gate와 큰 파일/성능은 여전히 별도다. ListParts pagination, Complete 결과 불명의 서버 상태 조회나 명시적 재개 정책은 추가하지 않았다.

부족한 liveness를 안전성 성공으로 과장하지 않는다. 임의 재시도·새 버전 추측·자동 cleanup으로 이 단계를 숨기지 않고 사용자 리뷰를 기다린다.
