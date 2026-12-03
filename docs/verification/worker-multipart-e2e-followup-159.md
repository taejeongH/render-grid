# 실제 Worker Multipart 정상 E2E 후속 검증 (#159)

## 결론과 이전 실행 구분

별도 승인된 신규 run `e41dc26b6ce44c0a92ed27134ff60e93` 한 번은 **71.562초 PASS**다. 실제 WorkerApplication과 새 Blender 렌더에서 NORMAL Multipart 전송, 최종 Output/Task/Attempt/Job 완료, 정확한 버전 Reader SHA, 로컬 저널 정리와 후속 claim 재개까지 확인했다. 제품 코드는 변경하지 않았다.

이전 run `294b5f7bd37e4ecaa8321d95b776799a`의92.407초 FAIL은 [기존 보고서](worker-multipart-e2e-159.md)와 evidence에 그대로 남겼다. 원시 FAIL observed/resource 파일의 SHA가 기존 evidence와 같은지 확인했다. 이번 PASS를 기존 실패 증거에 덮어쓰지 않았다. [신규 원시 SHA 및 안전한 관측 JSON](worker-multipart-e2e-followup-159-evidence.json)은 별도 파일이다.

## 실행 조건

실행 소스는 `2525af78f7c31aa25185c881ffb7d2505b2b8a79`이며 clean이었다. 이후 문서 커밋과 구분한다. 사전 관측기/JPA projection 매핑 단위3개와 Python 소유권4개 PASS, compileTestJava/Worker installDist/output-validation JAR 준비 PASS였다. 기존 관련 Java16개 회귀 근거를 재사용했으며 이번3개를 더해 고유 테스트 수를 부풀리지 않는다.

Blender5.2.3 LTS, 빈 factory scene, 외부 에셋0,1프레임 Cycles CPU/1sample/1thread/512²/FLOAT/NONE/13채널 조건은 이전 실패와 같다. 초기 Project/Job/Task 및 archive 연결만 SQL fixture이며 Worker register/heartbeat/claim/start/렌더/업로드/완료는 실제 제품 경로다. Server는 통합 테스트 JVM의 실제 SpringApplication이고 Worker는 별도 OS JVM이다. 기존 HTTP_DISK/PULL/S3 TEST 기본 OFF는 바꾸지 않았다. TEST threshold1MiB/part5MiB를 명시했고 Worker 환경에 S3 장기 credential을 전달하지 않았다.

## 실제 관측

| 항목 | 결과 |
|---|---|
| 서버 JVM / Worker PID | 24704 / 2860 |
| 실제 렌더 Blender PID | 26464, 시작 `2026-12-02T13:36:14.318Z`, 종료 확인/exit0 |
| Worker 시작 시각 | `2026-12-02T13:36:08.879025900Z` (시각은 UTC) |
| 새 EXR 크기 | 13,685,770B |
| whole SHA256 | `cebcfaa223857709bf7fc097c52815e962e8c8b332aba6c2e737f3f81ade231d` |
| S3 part 크기 | 5,242,880 / 5,242,880 / 3,200,010B |
| Storage COMPOSITE | `zpNrjfRpyOWapCvXg3U3vzTmST60cTfN7HaxiZd9Ay8=-3` |
| 고정 version | `67128cb6e39e2018a1df2b25ec9d1eca` |
| DB transfer | VERIFIED / MULTIPART / COMPLETED |
| DB 결과 | S3 Output1, TRUSTED_WORKER_MULTIPART, Task/Attempt/Job COMPLETED |
| Reader | HTTP200, 정확한 version, 다운로드 SHA와 DB whole SHA 동일 |
| 로컬 정리/다음 claim | 저널 제거 후 같은 Worker의 실제 claim Optional.empty3회 |

EXR 헤더의5 image part/13FLOAT 채널/NONE/512²를 종료 후 읽기 전용으로 확인했다. 이는 S3의3part와 다르며 모든 AOV 픽셀 재디코딩은 아니다. 원본은 새 Blender가 렌더했고 다운로드 바이트의 제품 구조 검증도 통과했다. 기존 입력 파일 재사용으로 대체한 실행이 아니다. 이전 파일과 몇 바이트 다른 원인은 조사하지 않았고 동일 바이트 A/B 비교로 취급하지 않는다. 이번 파일의 Worker claim/DB/Reader SHA 일치가 검증 대상이다.

## SDK 및 ACK 관측 경계

Reader 직전 관측은 requireVersioning2/create1/list1/complete1/headVersion1, getVersion0이다. Reader 후 headVersion2/getVersion1이다. 검증을 위한 서버 전체 GET은 없고 Reader의 정확 version GET은 별도다. TEST 관측기는 해당 외부 호출이 DB TX 안이면 실패시키며 이번 실행은 통과했다. 이는 SDK 호출 관측이며 NIC/wire 요청량이나 Storage 내부 I/O 측정이 아니다.

로컬 단계 표본은 PREPARED/AUTHORIZED/UPLOADING/COMPLETE_STARTED/SERVER_VERIFIED/FINISH_STARTED를 관측했다. FINAL_ACKNOWLEDGED 파일은 정리 전 순간을 직접 포착하지 못했다. 따라서 그 파일 snapshot을 확보했다고 주장하지 않는다. 제품의 성공 ACK 정리 뒤 result-recovery가 비었고 동일 Worker의 다음 claim 서비스 반환이3회 Optional.empty인 후조건을 확인했다. HTTP204 응답의 클라이언트 수신까지 별도 센서로 측정한 것은 아니다.

## 안전 예산과 회수

600초/호스트128MiB 상한에서71.562초, 생성13,876,084B였다. 전용 UUID/loopback 포트/버킷, PG17 512MiB·tmpfs192MiB, SeaweedFS4.55 768MiB·tmpfs256MiB, server512MiB/Worker256MiB/Gradle512MiB, CPU 각1 및 전체 Windows Job3GiB 조건을 유지했다. 실행 전 C20.56GB/E463.21GB/가용 RAM 약32.4GiB를 확인했다.

새 자기 컨테이너2개, Windows Job, 임시 credential을 회수했고 cleanup error0이다. 기존 DB/컨테이너/볼륨/실험 자료는 변경하지 않았다. 원시 private 로그는 공개하지 않으며 공개 JSON에는 URL/secret/개인 절대 경로를 넣지 않았다. 권한·버전 DELETE 공격과 GC 요청0이다.

## 남은 범위

NORMAL 정상 경로의 기능 검증 한 번이며 처리량/성능 개선 근거가 아니다. OS kill/restart, 응답 유실/TCP drop, DB commit unknown, 취소/삭제/Lease 동시 경합, CANDIDATE Multipart, 대형 파일·Multipart 성능/GC/운영 활성화는 이번 범위 밖이다. FINAL_ACK 순간 파일과 HTTP204 수신 관측의 한계도 남는다. 추가 실행이나 후속 구현은 자동으로 시작하지 않았다.
