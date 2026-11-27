# DISK/S3 locator와 비활성 전송 이력 기반 검증 (#157)

## 변경과 범위

기준 main은 `688ad95e1b6878fa1a7ed0750f75a3be1799ed4d`다. #157은 최소 보존 정책을 기존 [설계 Draft #148](https://github.com/taejeongH/render-grid/pull/148)의 문서 커밋 `4467a6c01ec48bcaef52eb494d1ceb96e14dc152`에 먼저 반영한 뒤, 별도 main 기반 브랜치에서 이 호환 기반만 구현했다. 미병합 #150/#152/#155 코드를 운영 소스에 가져오지 않았다.

- `ResultLocator`는 DISK 경로와 S3 bucket/key/versionId를 서로 섞지 않는 값 모델이다. S3 버전 누락/빈 값/`null`은 거부한다. 경로를 열거나 파일 접근 권한을 부여하지 않으며 key를 로컬 Path로 변환하지 않는다.
- `RenderOutput` 기존 생성자와 storage_path NOT NULL, Task당 UNIQUE·Attempt FK를 보존했다. V15가 기존 행에 DISK 기본값을 부여하고 **DISK만 허용하는 CHECK**를 추가한다. `locator()`는 기존 경로의 값 표현일 뿐 기존 서비스/DTO/조회 호출부를 교체하지 않는다.
- `ResultTransfer`와 repository는 UUID 전송, Attempt/Task 복합 소유 참조, 실행 회차/fingerprint 스냅샷, 목적, 예상 크기/형식, Worker whole SHA 주장과 저장소 체크섬 종류/값, 정확한 버전·선택 uploadId를 별도로 영속 보관한다. URL/credential/복구 secret은 저장하지 않는다. 낙관 잠금으로 같은 이력의 stale 갱신을 거부한다.
- 기록 상태는 ISSUED/VERIFIED/HELD다. VERIFIED는 **외부 검증자가 전달할 근거를 저장하는 모델 상태**다. 실제 HEAD/체크섬 검증/Task 완료를 실행하지 않는다. 저장소 checksum은 종류와 비어 있지 않은 값 검사까지만 한다. 실제 바이트·서명·checksum 대조는 후속 구현이다.
- 버전 불명은 HELD이며 기록을 지우지 않는다. 기존 pin과 다른 근거는 거부하고 HELD 자동 재개/삭제는 없다. transfer의 회차/fingerprint가 현재 Attempt에 유효한지는 후속 인증/최종 TX에서 검사해야 한다. 현재 DB FK는 Task와 Attempt 소속만 보장한다.

S3 Output 행을 지금 허용하면 `ConfirmedOutput.storagePath`와 download/ZIP/preview, `JobDeletionRepository.outputPaths`가 S3 위치를 디스크로 읽는다. 따라서 storage_path를 nullable로 풀거나 가짜 경로를 채우는 대신 DISK 전용 제약을 남겼다. 실제 S3 결과 locator 매핑과 서비스 연결은 **이번에 구현하지 않았다**. S3 업로드/서명/확정/설정 플래그/Worker 저널/cleanup 실행도 없다. 기존 HTTP_DISK 동작과 PULL 기본값을 유지한다.

## 검증 결과

| 종류 | 실제 범위 | 결과 |
|---|---|---|
| 새 모델 단위 | legacy 생성자/DISK 위치, S3 정확 버전·혼합 거부, 누락 버전 HELD4조건, claim/COMPOSITE 분리, 멱등/변경 거부, HELD 보존, uploadId 재바인딩 거부, 잘못된 소유/근거 |12 PASS |
| 기존 단위 회귀 | OutputHttpTest3, OutputQueryHttpTest11, OutputQueryServiceTest1, OutputStorageReadTest2 |16 PASS, Linux symlink1 SKIP(Windows) |
| 새 PostgreSQL | V14 legacy 행→V15, JPA 저장/재조회·낙관 충돌·HELD, FK/RESTRICT/CHECK |3 PASS |
| 기존 PostgreSQL | OutputQueryIntegrationTest3, JobDeletionIntegrationTest21 |24 PASS |
| 빌드/정적 | 해당 Gradle 작업의 compileJava/compileTestJava, diff/문서 링크 검사 |통과 |
| S3/Blender/Worker 전송·운영 권한/삭제 |기동·실행하지 않음 |NOT TESTED |

최종 **56건 중55 PASS/1 SKIP**, 실패0이다. 초기 테스트 파일 생성 도구에서 UTF-8 읽기 설정 누락으로 파일 작성이 중단되어 첫 Gradle 필터가 테스트 없음으로 실패했다. 도구 인코딩을 고친 후 위 선택 범위를 실행했고 최종 XML을 집계했다. 제품 동작의 실패 재현이나 장애 실험은 아니다.

실행 명령:

```text
./gradlew.bat :server:test --tests '*ResultTransferTest' --tests '*OutputHttpTest' --tests '*OutputQueryHttpTest' --tests '*OutputQueryServiceTest' --tests '*OutputStorageReadTest'
./gradlew.bat --no-daemon :server:integrationTest --tests '*ResultTransferIntegrationTest' --tests '*OutputQueryIntegrationTest' --tests '*JobDeletionIntegrationTest'
```

V14 migration 검증은 실제 legacy Output의 저장 경로/크기와 새 DISK 분류 보존, S3 backend·NULL path 차단을 확인했다. 이전 DB의 임의 데이터 전체/대규모 migration 시간은 측정하지 않았다. 기존 PostgreSQL 조회 회귀는 별도 작은 fixture 파일의 개별/ZIP 바이트·이름을 확인했다. 이 두 검증을 실제 운영 DB/Blender 결과 이전으로 부풀리지 않는다. 새 JPA 테스트는 같은 DB에서 다른 트랜잭션으로 재조회했으며 실제 서버 프로세스 재시작 시험은 아니다.

## 전용 검증 자원과 보존

2026-11-27 읽기 전용 사전 확인에서 E 약463.79GB/C 약21.61GB, 가용 RAM 약32.7GiB, Docker29.1.2와 실행 중 컨테이너0을 확인했다. 기존 cached `postgres:17-alpine`(이미지 prefix `3540c0362c80`)를 사용했으며 기존 이미지/컨테이너/볼륨은 수정하지 않았다.

- run: `e38c411e7d3e4e1db1fef9bf1c844f5c`
- 새 컨테이너: `rg-issue157-e38c411e7d3e4e1db1fef9bf1c844f5c`
- 생성 ID: `2a9ef0a9e90e7cf9e1142ff824ef190704694bce52f9cb64361403727387d1d0`
- 라벨: `rendergrid.issue=157`, 동일 run 라벨. UUID 전용 schema/임시 저장 루트만 사용.
- loopback 포트6602, CPU1/메모리512MiB, PG 데이터 tmpfs192MiB, 명명 볼륨·기존 DB 접속0.
- UTC 시작12:36:03.6216→테스트 종료12:36:36.9628, 약33.34초. Gradle integration 작업29초. 600초 상한보다 짧게 완료.
- ID/이름/이슈·run 라벨 일치 확인 후 새 컨테이너만 회수하고 새 credential 파일을 제거했다. 이후 running0을 확인했다. 이미지 캐시는 보존했다.
- 선택 테스트 XML과 로그·비밀값 없는 영수증은 이 worktree의 ignored `data/issue157/{runId}` 및 `server/build` 산출에 남는다. 기존 파일·ignored 원본·다른 작업트리는 건드리지 않았다. 작은 테스트 생성 파일은 운영 보존/자동 삭제 정책의 근거가 아니다.

## 남은 차단 조건

1. 현재 HTTP는 transfer 행을 만들지 않는다. 미래 생성 경로를 활성화하기 전에 Job/Project 삭제에서 transfer 소유권을 영속 cleanup으로 넘겨야 한다. 지금 FK RESTRICT는 참조 Attempt 삭제를 막는다. 이를 cascade로 풀면 미확정 객체의 소유 증거를 잃으므로 자동 삭제를 추가하지 않았다. 기존 전송 없는 Job 삭제 회귀24건 중 관련21건이 통과했지만 transfer가 있는 Job의 정상 삭제는 **미구현**이다.
2. S3 backend RenderOutput, 서버 권한·서명/Create/Complete/Abort/version HEAD, 최종 짧은 Job Lock·Lease/Candidate 검사, ordered part manifest, Worker 저널, version-specific reader/preview/cleanup은 후속 별도 구현이다. repository만으로 전송 승인/멱등 endpoint가 완성되지 않는다.
3. 최소 네 불변식(Worker credential0, 정확 version, live Output 버전 삭제 금지, 불명확 보존)은 후속 구현의 계약이다. 이번 모델만으로 저장소 보안·내구성·GC 안전성 완료를 주장하지 않는다. 이전 권한·버전 삭제 플랫폼 BLOCKED(요청0)는 그대로이며 우회/재실행하지 않았다.
4. TTL/part 크기/전송 만료/보관/자동 삭제/WORM 수치는 도입하지 않았다. 실제 S3 신규 업로드는 여전히 불가능하며 운영 전환을 승인한 결과가 아니다.
