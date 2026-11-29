# #159 Worker TEST 단일 PUT 자동 연결 — 최초 FAIL 기록

이 문서는 `d7b40e3` 당시 기록이다. 원래 FAIL JSON은 변경하지 않았으며 새 재현과 수정 후 정상 검증은 [후속 보고서](s3-worker-single-put-159-diagnosis.md)에 별도로 기록한다.

**단위 검증은 통과했으나 실제 정상 E2E 1건은 Job FAILED로 끝났다. 원인을 확정하지 못했으므로 성공/운영 준비 완료로 판단하지 않는다.** 기존 Draft PR167을 갱신하며 #159를 닫지 않는다. main9100c704 기준이고 A Reader PR166의 코드는 합치거나 복제하지 않았다. [허용 정보 증거](s3-worker-single-put-159-evidence.json)를 보존한다.

## 구현한 흐름

기존 WorkerApplication이 읽는 SubmissionConfiguration에 기본 false인 `WORKER_S3_DIRECT_TEST_ENABLED`를 추가했다. true는 별도 TEST 허용일 뿐 서버 기본 모드를 바꾸지 않는다. 기존 stopped/check 및 요청 수/재시도 예산 안에서 NORMAL/CANDIDATE를 구분한다. 공통 구조 검증과 원본 크기/SHA 검사 후 서버 허가를 요청하고 목적별 receipt를 저장한다.

1. 서버에 purpose/입력 fingerprint/round/형식/크기/whole SHA를 보내고 UUID·PUT mode·유효기간·필수 헤더가 일치하는지 검사한다. URL은 저장하거나 로그에 쓰지 않는다.
2. PUT_STARTED를 내구성 있게 저장한 다음 내부 Bearer 없이 BodyPublishers.ofFile로 외부 PUT을 보낸다. Host/Content-Length는 Java client가 관리하고 서버 checksum/type/length와 원본이 맞아야 한다.
3. 응답의 정확한 x-amz-version-id를 받은 뒤 UPLOADED 영수증에 저장한다. 응답이 불명확하거나 version이 없으면 마지막 관측과 원본을 HELD로 보존하며 재PUT/latest 추측을 하지 않는다. 실제 PUT 전에 crash한 경우에도 보수적으로 보류할 수 있다.
4. verify에 저장된 exact version만 전달한다. HELD 응답은 로컬 UPLOADED 근거를 보존하며 중단한다. VERIFIED 수신 후 목적에 맞는 finalize/adopt를 호출한다. local stage는 서버의 상세 storage proof를 추정한 값이 아니다.
5. 동일 파일 재시도에서 verify 완료 응답 유실은 기존 version으로 다시 검증하고, 최종 응답 유실은 기존 인증 check/최종 처분으로 완료한다. 이전 Lease를 복원하거나 물리 중단 확인을 추정하지 않는다. 기존 최종 인증 처분 전 원본을 삭제하지 않는다.

NORMAL→UPLOAD 전환은 기존 candidate 심사와 복구 secret을 사용하고 이전 NORMAL receipt를 덮지 않는다. S3 receipt가 있는 결과는 설정을 false로 바꿨다는 이유만으로 HTTP에 자동 재업로드하지 않는다. 모호한 S3 기록의 실패는 기존 recovery의 safeToClaim=false를 사용한다. 별도 스케줄링 정책이나 영구 강제 해제는 추가하지 않았다. 수동 처분 정책은 별도 미결 사항이다.

## 단위와 대역 결과

이번 선택 실행 Java31 PASS: 새 S3SubmissionRecoveryTest7, 수정 receipt9, 기존 HTTP recovery13, 설정 회귀2. 앞선 기반 검증에서 서버19/Worker local2의21건은 관련 제품을 바꾸지 않아 결과를 재사용했다. 이 PR의 고유 Java52 PASS이며 Python runner2 PASS를 별도로 기록한다. 실제 E2E FAIL1을 이 합계에 섞지 않는다.

새 연결 테스트는 loopback HttpServer를 이용한다. PNG/합성 EXR 각각 NORMAL+CANDIDATE, 저장된 version으로 새 recovery 객체 재개, verify 응답 실패, final 처분 응답 유실, PUT 응답 version 누락 보류, server HELD, opt-out 뒤 HTTP 우회 차단을 확인했다. 실제 process restart/TCP 응답 소실은 아니다. 외부 PUT에 Authorization 헤더가 없고 파일 바이트/checksum이 일치하는지 대역이 검사했다. 실제 서명 검증이나 Storage 권한 검증을 대신하지 않는다.

영수증 기존 이동 실패 테스트1건은 PUT_STARTED 추가 후 단계 검사에 먼저 걸린 fixture였으므로 앞 단계를 저장하도록 수정했다. 제품 검증을 생략해 통과시키지 않았다. 이후 관련31건을 통과했다. 빌드·테스트 컴파일·diff 검사와 새 runner 소유권/argv Python2건을 수행했다.

## 실제 정상 E2E 1건 — FAIL

- run `58e0640791254ff3a9e484ff4ca52054`,141.688초. 새 PostgreSQL17 + SeaweedFS4.55 고정 digest/SDK2.59.10. 독립 WorkerApplication JVM과 표준 설치 Blender5.2 실행 파일을 사용했다. --version 상세값은 미기록이다.
- SQL fixture로 Project/Job/대기 Task를 만든 뒤 새 .blend/ZIP을 준비했다. Worker 등록·claim/start·렌더와 자동 제출을 시도했다. 실제 Job 제출 UI/API 검증이 아니다. 입력은 기본 cube/camera, PNG24×20,1 sample,1 thread이며 큰 파일/부하는 없다.
- 기대 COMPLETED 대신 관측 Job FAILED, JUnit AssertionFailedError. Worker 종료 true만 별도 기록됐다. 정확한 렌더/업로드 실패 원인은 아직 미확정이다. S3 제품 실패 또는 Blender fixture 실패라고 단정하지 않는다. 실제 PNG S3 확정/자동 복구 성공 증거는 없다.
- AfterAll이 schema를 정리해 실패 DB 상태를 다시 조회할 수 없었다. 새 임시 private Worker/Blender 루트를 표준 Temp 및 전용 build 안에서 고유하게 확인하지 못했으므로 다른 파일을 열거나 원인을 추정하지 않았다. 실패 로그/입력/PID/단계 근거를 충분히 보존하지 못한 하네스 한계다.
- 후속 재현을 위해 TEST_RUN_ROOT를 run의 소유 루트로 명시하고 finally에 최소 Job/Attempt 상태 snapshot을 보강했다. 이는 **단위/컴파일만** 확인했으며 실제 재실행하지 않았다. 원래 resource-receipt.json/observed.json은 바꾸지 않았다. 실행 당시 도구 해시는 별도 고정하지 않았고, 최종 도구 해시는 실행 후 변경과 구분해 JSON에 남겼다.

초기 준비에서 A 미병합 runner 복제 요청은 자동 승인 검토가 독립 PR 제한 위반으로 거부했다. 해당 호출은 실행되지 않았으며 재시도하지 않았다. 이후 허용된 대안으로 main에 이미 병합된 #145 command/image helper와 WindowsScope만 사용하는 독립 runner를 만들었다. A 파일을 다시 읽거나 복제하지 않았다.

## 격리·회수와 후속 gate

실행 전 C24.88GB/E463.67GB, 가용 RAM약39.1GiB와 running 컨테이너0을 확인했다. PG1CPU/512MiB/tmpfs192MiB, S3 1CPU/768MiB/tmpfs256+16MiB, 새 Windows process tree는3GiB Job Object/CPU affinity로 제한했다. Worker heap256MiB, 서버 heap512MiB이며 900초 상한이다. 실제 memory peak/전송량/성능은 미측정이다.

자기 run ID/라벨/컨테이너 ID를 확인해 새 컨테이너2개와 credential 파일을 회수했다. Windows Job 종료/자식 회수도 성공했다. 새 전용 Worker를 테스트 종료 후 정리한 것이며 장애 복구 실험이 아니다. 기존 DB/컨테이너/볼륨/원본/다른 worktree는 변경하지 않았다. 설치 이미지 캐시는 보존한다. Storage 권한·version DELETE 공격 요청은0이며 GC/MP도 없다.

검증 실패 원인을 먼저 식별하고 새 증거 보존이 작동하는지 확인한 뒤 실제 E2E를 재승인받아야 한다. Candidate 재할당/실제 process restart·Lease/취소 경합, 실제 EXR 렌더/S3 전송, presigned URL 위협 모델과 로그 비밀값 경계, 원격 저장소 장애는 미검증이다. 운영 HTTP_DISK/PULL과 S3 비활성 기본값을 유지한다. S3 다운로드는 이 브랜치에서 여전히503이며 Reader는 독립 PR166 검토 대상이다.

재현 준비는 :worker:installDist와 BLENDER_EXECUTABLE 지정 후 `python scripts/verify_worker_s3.py`지만 본 보고서 이후 실제 추가 실행은 하지 않았다. 다음 실행은 자동으로 진행하지 않는다.
