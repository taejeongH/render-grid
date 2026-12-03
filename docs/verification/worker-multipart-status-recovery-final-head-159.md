# PR183 최종 코드 HEAD의 실제 상태 조회 복구 재검증

## 결론과 이전 결과 보존

사용자가 승인한 **`36dd50341aec99b238fe300a7d1b270140812dba` clean**을 변경하지 않고 실제 E2E를 한 번 실행했다. 신규 run `e21a8aea361540e98f017aa78e745cb2`는 **51.579초 PASS**다. 기존 Round 요청 예산 보완이 포함된 코드의 정상 기본 예산 경로를 확인했다. 실행 뒤에는 이 문서와 evidence만 추가하며 제품/하네스 코드는 변경하지 않는다.

이전 `1bbfbea` 실행의56.187초 PASS 및 이후 예산 보완이라는 [기존 기록](worker-multipart-status-recovery-159.md)과 원시 JSON은 변경하지 않았다. 그 원장에 있는 raw SHA가 현재 파일과 같은지도 확인했다. [최종 코드 실행의 별도 원시 SHA·sanitized evidence](worker-multipart-status-recovery-final-head-159-evidence.json)를 신규 파일로 추가했다. 최종 문서 HEAD와 실제 실행 HEAD를 구분한다.

## 사전 조건과 구체적 경계

PR183 Draft HEAD와 로컬 HEAD, main `3b09959b24217c807613f2b8f9931770ec709366`, clean/실행 container0을 확인했다. maxAttempts1에서 상태 조회가 기존 요청 예산을 소비한다는 단위1개, Python 소유권4개, 컴파일/Worker installDist/output-validation JAR 준비가 PASS했다. 기존 서버46/Worker125 고유 회귀 근거를 재사용했으며 이번 겹친 단위를 더하지 않았다. 실제 E2E는 maxAttempts1이 아니라 변경하지 않은 정상 기본 요청 예산이다.

새 WorkerApplication과 Blender5.2.3 LTS가 외부 에셋 없는 factory scene을 CPU1thread/1sample/512²/FLOAT/NONE/13채널로 렌더했다. 초기 Project/Job/Task와 archive 연결은 SQL fixture이며 웹 업로드/metadata/Job 생성 전체 pipeline은 아니다. 서버는 별도 Worker JVM과 통신하는 실제 SpringApplication/PG17/SeaweedFS4.55 환경이다.

실제 Seaweed Complete 성공→정확한 version HEAD→서버 VERIFIED commit→Complete API200의 순서를 거친 뒤 TEST HTTP proxy가 응답 전달을 보류했다. 로컬 COMPLETE_STARTED/all ETag/version null과 서버 영속 근거를 읽고, 실제 Blender 종료·execution_stopped/exit0 및 허용된 자식만 남았음을 확인한 자기 Worker만 OS 강제종료했다. 같은 workdir로 재기동해 인증된 상태 조회1회로 원자 승격하고 기존 finalizer를 사용했다. 요청 전 차단, 전원 장애, DB commit unknown을 재현한 것은 아니다.

## 실제 프로세스·파일

| 항목 | 관측값 (UTC) |
|---|---|
| 첫 Worker | PID18620/start `2026-12-03T05:53:12.790Z` |
| 실제 Blender | PID29700/start `2026-12-03T05:53:15.118Z`, kill 전 종료·server execution_stopped/exit0 |
| Worker kill 요청 | `2026-12-03T05:53:21.178065400Z` |
| 종료 확인 | `2026-12-03T05:53:21.178588900Z` |
| 재기동 Worker | PID21196/start `2026-12-03T05:53:21.183Z` |
| 신규 등록/저널 소유 | ID2 / 기존ID1 (현재 정책 그대로) |
| 새 EXR | 13,685,770B |
| whole SHA256 | `12edbcf4ec3417f0a263ff81d831d1afccb5614708ecf7bad4cc48c279d488ea` |
| transfer | `13c109b4-0461-4e00-9975-e1cd2ed8266a` |
| exact version | `671257671998aaa19235941310209e4c` |
| Storage COMPOSITE | `h++mb6My/0KXHW665BBkg/G08hIvn6TpsUgdxa3PEkw=-3` |

part 크기는5,242,880/5,242,880/3,200,010B다. receipt SHA `d1c62695c3e9774783a1c07e2ca5ee7ebee771dca3381e8b01fc29ff8a7b6db6`가 OS kill 전후 같았다. 같은 transfer/uploadId/고정 manifest로 복구했고 whole SHA와 Storage COMPOSITE를 별도로 보존했다. 다운로드 사후 헤더는13FLOAT/5EXR image part/NONE/512²이며 모든 AOV 픽셀 재디코딩은 아니다.

## 단계별 PASS와 계측 범위

| 항목 | 결과 |
|---|---|
| STATUS 요청 | 1회 |
| status 실제 PG before/after | rowVersion4, updatedAt `05:53:21.110918Z`, VERIFIED/exact version/COMPOSITE 동일 |
| status 후 finalizer 이전 | Output0, status 자체는 완료하지 않음 |
| FINALIZE | 1회, Output1/Task·Attempt·Job COMPLETED |
| Reader | HTTP200, 고정 version의 다운로드 SHA=원본/Worker claim/DB SHA |
| ACK 뒤 | 로컬 저널 정리, 신규 Worker slot1, 실제 claim Optional.empty1회 |
| 재기동 전후 Create/Complete | 각1회로 추가0 |
| 초기 candidate/check | 1회로 추가0, 정상 제출 판정이며 CANDIDATE Multipart가 아님 |
| SDK 조회/확정 전후 | requireVersioning2/create1/list1/complete1/headVersion1 불변, 검증 GET0 |
| Reader SDK | HEAD1/GET1만 추가 |

status가 행을 바꾸거나 저장소를 호출하지 않는 것을 조회 반환 직전 별도 PG before/after와 SDK 센서로 확인했다. finalizer의 상태 변경은 이후 별도 TX다. Lease/current Attempt/회차/fingerprint·소유권 정책을 바꾸지 않았다. root endpoint 제한과 일반 HELD/다른 stage/목적 거부는 그대로다.

**이 실행에는 실제 part PUT별 추가 전송의 직접 카운터가 없다(UNMEASURED).** 동일 영수증/manifest, status와 finalizer만 호출한 코드 경로 및 Create/Complete 증가0은 간접 근거이며 wire 레벨 part 재전송0을 측정했다고 주장하지 않는다. 네트워크 패킷/바이트·Storage 내부 I/O와 SDK/API 카운터도 구분한다. FINAL_ACKNOWLEDGED 순간 파일과 HTTP204 수신 자체의 센서는 없으며 저널 정리/후속 claim 후조건을 확인했다.

## 예산·회수·남은 gate

600초/호스트128MiB, Windows Job전체3GiB, PG512MiB·tmpfs192MiB/Seaweed768MiB·tmpfs256MiB/server512MiB/Worker256MiB/Gradle512MiB/CPU각1의 기존 예산이었다. 실행 전 C20.19GB/E463.04GB/가용 RAM 약37.2GiB/기존 실행 container0을 확인했다. 실제51.579초/생성13,879,306B로 상한 이내다. 새 자기 컨테이너2개/Windows Job/credential 회수와 cleanup error0을 확인했다. 기존 사용자 DB/자료/볼륨/다른 Draft는 변경하지 않았다.

새로운 코드/API/기능/테스트 조건을 추가하거나 첫 실행을 반복하지 않았다. 권한·version DELETE 공격과 GC 요청0이다. 일반 HELD/negative auth 보존 규칙, HTTP_DISK/PULL/S3 TEST 기본 OFF를 변경하지 않았다. 장시간 만료·취소·삭제/다중 Worker 경합, CANDIDATE Multipart, prefix endpoint, 대형 성능, 운영 활성화는 남은 gate다. 후속 작업은 자동 시작하지 않았다.
