# NORMAL Multipart 완료 응답 경계의 실제 Worker 재시작 (#159)

## 결론과 범위

신규 run `833f3832d1404101ae0f56edf528f5d3` 한 번은 **63.781초 PASS**다. 실제 WorkerApplication과 새 Blender 렌더를 사용했다. Multipart 최종 DB commit 응답이 Worker에 전달되기 전, FINISH_STARTED 영속 기록과 렌더 종료를 확인하고 자기 Worker만 OS 강제종료했다. 같은 작업 경로로 재기동하여 기존 transfer/version/Output을 변경하지 않고 ACK 정리와 다음 claim, Reader SHA 일치를 확인했다.

제품 변경은0이다. 기존 `WorkerRestartProxy.FINALIZE_RESPONSE`와 `WorkerRestartSafety`, NORMAL E2E fixture를 재사용했다. [원시 SHA와 공개 허용 필드 evidence](worker-multipart-restart-159-evidence.json)는 새 파일이며 이전 FAIL/PASS 실행 자료는 변경하지 않았다.

## 실행 전 계약과 선택한 경계

실행 main은 PR#179 squash `9d2b4a4f90b510b2470c8140a8062ee81b9f15eb`, 실제 실행 소스는 clean `22caf0ea00f0684bc8ccdf80ee543b335e247204`다. 최종 문서 커밋과 구분한다. 사전 Java6개(단발 proxy1/물리 종료 Safety2/SDK·JPA 관측3), Python 소유권4개, 컴파일/Worker installDist/검증 JAR 준비가 PASS했다. 과거 HTTP/Multipart 회귀는 기존 보고서를 재사용했으며 다시 전체 실행했다고 주장하지 않는다.

part 업로드 중단과 finalize 응답 경계를 한꺼번에 확장하지 않고 **commit 후 응답 보류 한 경계**만 선정했다. proxy는 실제 서버의 성공200을 읽은 뒤 단발 latch에서 전달을 보류한다. 그 동안 DB와 로컬 원본·FINISH_STARTED를 읽고, submission.json의 렌더 PID/start와 OS 생존 여부 및 서버 execution_stopped/exit0를 확인한다. 아직 렌더가 살아 있거나 알 수 없는 자식이 남으면 kill하지 않는다. 이번 생존 자식은 기존 허용 목록의 conhost.exe뿐이었다.

이는 실제 Worker JVM을 종료·재기동한 검증이다. 네트워크 상황은 TEST proxy의 결정적인 성공 응답 미전달이다. 임의 패킷 유실, 운영 네트워크 단절, OS 전체 crash/전원 장애, DB commit unknown을 재현한 것은 아니다.

## 실제 실행 순서와 신원

| 관측 | 값 (시각은 UTC) |
|---|---|
| 첫 Worker PID/시작 | 14572 / `2026-12-03T01:35:39.410Z` |
| 실제 Blender PID/시작 | 2860 / `2026-12-03T01:35:42.119Z` |
| kill 전 렌더 | PID 종료, 서버 execution_stopped 확인, process_exit_code0 |
| Output commit createdAt | `2026-12-03T01:35:49.620858Z` |
| Worker 강제종료 요청 | `2026-12-03T01:35:49.708631Z` |
| 첫 Worker 종료 확인 | `2026-12-03T01:35:49.709164800Z` |
| 재기동 Worker PID/시작 | 17860 / `2026-12-03T01:35:49.728Z` |
| 등록 ID / 저널 소유 ID | 새 등록2 / 기존 Attempt 소유1 |

WorkerService.register는 같은 이름도 새 ID로 등록한다. 이를 변경하거나 ID를 강제로 복원하지 않았다. 새 프로세스가 같은 workdir의 저널을 읽어 기존 Attempt 소유ID1로 인증된 완료 재조회를 수행하고, 새 배정은 새 등록ID2로 계속한다. 만료 Lease나 current Attempt를 복원한 테스트가 아니다.

## 결과와 불변식

새 빈 factory scene의 Cycles CPU/1sample/1thread/512²/FLOAT/NONE/13채널 EXR을 실제로 렌더했다. 초기 Project/Job/Task와 archive 연결만 SQL fixture이며 웹 업로드/metadata 분석 전체 파이프라인은 범위가 아니다.

- 파일 크기 **13,685,770B**, whole SHA **`9fc015de58f8145bde5f9209eced28cb519f7c8e036038352fc97a90f69e7b3e`**.
- 같은 transfer **`77605e44-56ad-45fc-a434-8c65e35c3d1e`**, uploadId는 kill 전 영수증에 보존했다.
- Storage COMPOSITE **`KfQMn/Oq+LBuWazZ8h1wb5RDIsDGXqp1oZY2piPpjFM=-3`**, exact version **`67126574b8feefbd481ca8bfab79392b`**.
- kill 전 transfer VERIFIED/MULTIPART/COMPLETED, Output1개이며 Job/Attempt COMPLETED였다. 같은 Output ID/version/whole SHA, Output createdAt/Task updatedAt/Attempt finishedAt/Job finishedAt, transfer rowVersion4가 재기동 뒤 동일하다.
- FINISH_STARTED receipt SHA **`5b93142c0a4ceb8cb7a97263bbe48d34b75455522aa77dcf498ab35e30204820`**가 OS kill 전후 동일했다. 원본 whole SHA도 receipt와 일치했다.
- 재기동 후 저널과 로컬 원본이 ACK 정리됐고 새 Worker의 실제 claim 서비스가 Optional.empty를1회 반환했다.
- Reader HTTP200, 정확한 version의 다운로드 SHA가 원본/DB SHA와 일치했다.

재기동 전/후 Reader 이전 SDK 관측은 requireVersioning2/create1/list1/complete1/headVersion1로 동일하다. 새 Create/Complete/HEAD/GET을 재실행하지 않았다. FINISH_STARTED의 인증된 동일 Output lookup을 사용했다. Worker UploadPart의 wire 요청 카운터는 없으므로 wire 레벨 재전송0이라는 별도 측정 주장은 하지 않는다. Reader 후 HEAD가2/GET이1로 늘었다. 검증 전체 GET0과 Reader GET1을 구분한다. 해당 외부 SDK가 TX 안이면 실패시키는 기존 센서를 통과했다.

whole SHA는 관리 Worker의 전체 파일 claim이고 COMPOSITE는 저장소의 별도 파트 근거다. 둘을 동일시하지 않았다. 사후 다운로드 헤더 관측은13FLOAT 채널/5EXR image part/NONE/512²이며 모든 AOV 픽셀을 다시 디코딩한 증거는 아니다.

## 예산·회수·관측 한계

600초/호스트128MiB, PG512MiB·tmpfs192MiB/Seaweed768MiB·tmpfs256MiB/server512MiB/Worker256MiB/Gradle512MiB, CPU각1, Windows Job전체3GiB 조건이었다. 실행 전 C20.21GB/E463.17GB/가용 RAM 약38.8GiB와 실행 컨테이너0, Blender5.2.3 LTS를 확인했다. 실제 호스트 생성13,876,186B,63.781초다. 새 자기 컨테이너2개/Windows Job/credential을 회수했고 cleanup error0이다. 제품 객체 GC가 아니며 기존 DB/컨테이너/볼륨/자료를 수정하지 않았다.

FINAL_ACKNOWLEDGED 순간 파일은 직접 표본으로 보존하지 못했다. 저널 제거와 다음 claim의 후조건을 관측했다. HTTP204 응답의 클라이언트 수신 자체는 별도 센서가 아니다. 이번은 NORMAL 한 경계1회이며 part 성공 직후 kill/부분 기록·Complete 응답 불명·취소/Lease 만료 동시 경합·CANDIDATE Multipart·대형 전송·성능·운영 활성화를 검증하지 않았다. 권한/버전 DELETE 공격과 GC 요청0이다. 기존 HTTP_DISK/PULL/S3 TEST 기본값을 유지했다.

## 재현과 후속 목록

기존 `:worker:installDist :server:compileTestJava :output-validation:jar` 준비 뒤 BLENDER_EXECUTABLE, TEST_WORKER_MULTIPART_RESTART=true, 신규 WORKER_S3_RUN/짧은 WORKER_S3_RUN_ROOT를 명시하고 `python -B scripts/verify_worker_s3.py`를 실행하는 전용 모드다. 원시 secret/서명URL/개인 절대 경로는 공개하지 않는다.

후속 후보는 part 성공 영속화 뒤 실제 재시작, Complete unknown의 HELD 관측, CANDIDATE Multipart 채택 설계/검증이다. 이번 작업에서 자동으로 착수하거나 새 이슈를 만들지 않았다.
