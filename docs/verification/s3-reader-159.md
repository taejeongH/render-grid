# #159 S3 확정 결과 Reader 검증

2026-11-28, main `9100c704cc964b340147e6ad0990078f97dd6d47` 기준. A Reader만 구현했다. B Worker 자동 전송/저널 복구는 이 PR에 없다. [허용 정보 원시 결과](s3-reader-159-evidence.json)를 보존한다.

## 구현과 경계

- `OutputReadService`가 DISK는 기존 `OutputStorage`로 위임하고 S3는 기존 전송 기록의 target fingerprint와 bucket 및 정확한 version을 검사한다. version-specific HEAD 후 DB projection을 재조회하고, 전송 시 GET 응답 version/size와 DB 결과를 다시 확인한다. 외부 I/O는 TX 밖이다. latest/ETag/임의 경로 추측은 없다.
- 원본 PNG/EXR, PNG preview, 혼합 ZIP을 지원한다. EXR 변환 preview/cache는503이다. S3 Range는416, DISK 계약은 유지한다. S3 원본 Content-Length는 DB 값으로 지정한다. Spring이 임의 subclass Resource에 `Accept-Ranges: bytes`를 덮어쓰는 단위 반례를 발견해 실제 `InputStreamResource`와 명시한 DB 길이를 사용했다.
- 읽기는 `s3-direct-test` + `rendergrid.s3-read.test-enabled` 조건이다. 기본 OFF. 기존 S3 target/서버 자격을 사용하되 PUT opt-in과 분리했다. 업로드 OFF/읽기 ON 상태에서 확정 원본을 읽을 수 있다. 미설정/다른 target은503. Worker에 credential을 전달하지 않는다.
- ZIP은 모든 HEAD/목록 재검사 후 첫 GET을 열고 ZIP을 작성한다. 첫 GET이 응답 commit 전 실패하면 reset 후 오류 처리한다. 이후 네트워크 실패에는 부분200/ZIP 가능성이 남는다. 단위 테스트의 후속 실패는 commit 시점을 강제로 고정한 대역이며 실제 네트워크 단절 재현이 아니다.
- `UrlConnectionHttpClient`의 `ResponseInputStream`을 사용한다. 응답 변환기 또는 try-with-resources가 스트림을 닫는다. 검증 실패 후 close 실패는 원본 오류의 suppressed로 남긴다. SDK close 내부가 예외를 삼킬 수 있는 스트림 대역 대신 응답 스트림 자체의 close 실패로 검증했다. Apache client의 남은 본문 drain 동작을 이 client의 실측으로 주장하지 않는다. [공식 SDK 스트림 설명](https://docs.aws.amazon.com/java/api/latest/software/amazon/awssdk/core/ResponseInputStream.html)은 최신 문서이며 실제 의존성은2.59.10이다.

## 수행 결과

| 범위 | 결과 | 근거 |
|---|---|---|
| Reader 단위 | 9 PASS | 지연 GET, 미사용 GET0, target/version 거부, 삭제 재검사 close, primary/suppressed, PNG/EXR 범위, Range, 첫/후속 ZIP 실패, 원본 헤더 |
| 기존 선택 단위 | 27 PASS | OutputQueryHttpTest12 / S3PutGatewayTest4 / OutputPreviewCacheServiceTest11 |
| 기존 DISK 삭제 단위 | 6 PASS / 1 SKIP | JobDeletionStorageTest5 PASS+1 환경 skip, JobDeletionPendingStopTest1 PASS |
| Python 안전 테스트 | 4 PASS | 진단3개 DISK 호환/S3 거부, runner 소유권 및 문자열 argv |
| 실제 PG/S3/Spring HTTP | 1 PASS | 실제 PNG PUT→verify→finalize→다운로드/preview/mixedZIP→latest 변경 후 pin→업로드 OFF context 읽기 |

고유 사례 합계47 PASS/1 SKIP. 같은 Reader 클래스를 수정 과정에서 다시 실행한 횟수를 독립 표본에 더하지 않았다. 초기 테스트 대역 2건 실패와 Resource 헤더 반례1건을 수정하고 관련 선택 테스트를 통과했다. Python 최초 실행의 import 경로 오류는 테스트 시작 설정 문제였으며 수정 후4건 통과했다.

실제 입력은 ImageIO가 만든2×2 PNG68바이트, SHA-256 `d2809211f64314037d6fe3cb7bb784b6a19c986fa35850a0caaf5ad8fd4b97d4`다. Job/첫 Task는 SQL fixture로 준비하되 Worker register/claim/start 및 HTTP presign/PUT/verify/finalize는 실제 제품 경로다. 두 번째 DISK 프레임은 SQL로 대기를 추가한 후 기존 claim/start/upload/complete를 사용했다. ZIP2개 entry와 원본/preview 바이트를 비교했다. 별도의 정상 허가 PUT이 latest를 바꿔도 이전 version 다운로드가 유지됐다. 버전 삭제/권한 침해 시험이 아니다.

업로드 OFF/읽기 ON은 같은 전용 DB/루트를 사용하는 두 번째 실제 Spring context에서 확인했다. 물리 서버 프로세스 재시작/Worker 실행이나 자동 복구 시험은 아니다. public 응답에 locator를 추가하지 않았다.

## 환경과 비용

- 새 run `9e7076e4902a4b1786c0d3c68bc3e842`, PostgreSQL17-alpine, SeaweedFS4.55 고정 digest `sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`, SDK2.59.10. 같은 PC loopback이며 성능 비교가 아니다.
- PG1 CPU/512MiB, S3 1 CPU/768MiB. tmpfs192+256+16MiB. JVM512MiB/2 CPU 제한. 실행 전 디스크 C24.1GB/E463.7GB, 가용 RAM 약32.6GiB. 생성 데이터는 tiny PNG/새 DB뿐이며 RAM/물리 I/O peak는 측정하지 않았다.
- 실행 상한900초 내 실제28.093초(회수 전26.765초), 통합 테스트 본문3.286초. 컨테이너2개와 credential 파일을 소유 ID/라벨 검증 후 회수했다. 캐시 이미지/기존 컨테이너·볼륨은 그대로다. 원시 개인 로그와 새 테스트 루트는 이 worktree의 ignored `data/reader-<run>`에 보존한다. 제품 GC/자동 파일 삭제와 무관하다.
- 재현: `python scripts/verify_s3_reader.py`. 기존 디렉터리를 재사용하지 않으며 새 run만 생성한다. 실제 실행 후 runner의 cleanup 예외 보존과 소유권 검사 대역을 보강했다. 최종 도구 해시는 원시 JSON에 별도 표시하며 실행 당시 해시로 주장하지 않는다.

## 한계와 후속 gate

전체 파일/ZIP을 heap에 올리지 않는 것은 InputStream/순차 ZIP 코드 근거다. 큰 파일·RSS·NIC·처리량·Lock 대기시간은 미측정이다. HEAD/GET 요청 수 역시 실측 카운터를 추가하지 않았다. HEAD 성공 이후 삭제/GET 실패를 완전히 막지 않으며 마지막 DB 확인 뒤 삭제된 요청이 스트림을 끝까지 읽을 수 있다. 실제 TCP 단절/느린 client는 미실행이다.

유효 EXR의 S3 원본 다운로드는 새 실험을 하지 않았다. EXR Content-Type/이름/바이트 전달은 대역만 확인했다. S3 EXR preview/cache는 명시적503이다. 동시 삭제는 DB 재조회 실패/close 단위 대역이고 새 실제 삭제 경합 실험은 하지 않았다. 실제 Worker/Blender/MP/GC·버전 삭제/운영 활성화는 하지 않았다.

기존 `audit_mvp.py`, `export_central_recovery_evidence.py`, `compare_result_recovery.py`는 DISK 전용을 명시하며 S3/불명확 경로면 로컬 파일 접근 전에 중단한다. 구버전 backend 필드 없는 DISK 입력은 유지한다. #133 projection/diagnostic은 null S3 path에 보수적으로 실패하며 S3 소유권 수집은 아직 지원하지 않는다. 이를 자동 삭제 대상으로 바꾸지 않았다.

HTTP_DISK/PULL 및 모든 S3 TEST opt-in OFF 기본값은 그대로다. A 검토 뒤 B Worker 연결은 별도 브랜치/PR에서 다뤄야 한다. 자동 전송을 켜기 전 exact-version 응답 유실/저널 내구성/재시작 및 Candidate physical-stop 계약을 별도로 검증해야 한다.
