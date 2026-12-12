# W-SENSOR-0 후보 B 구현 전 정책 결정안

검토 source/기준 PR HEAD `41f43a3e21255b365fb24c9e2aad5b542f4ee31e`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`. **ADOPTED=NONE. Native first1 NO-GO.** 이 문서는 정책 선택지를 정리할 승인만 받았다. 정책 채택·구현·테스트·실제 실행 승인이 아니다.

## 1. 기존 결론과 이번 결정 범위

기존 [최초 실측 책임 검토](w-sensor-0-first-native-custody-readiness-159.md), [기존 Controller hard120 검토](w-sensor-0-existing-controller-hard120-159.md), [외부 경계 대안](w-sensor-0-external-boundary-options-159.md), [Owner–Job–Target 수명 계약](w-sensor-0-owner-job-target-lifecycle-159.md)을 정책 판단 근거로 사용한다. 기존 운영 Controller가 실제 target lifecycle owner/receiver로 준비됐다는 증거는 없다. M의 기동·인증 주체 P도 존재한다고 가정하지 않는다.

[Microsoft Learn 감사](w-sensor-0-job-list-mslearn-audit-159.md), [SDK/ctypes 네 항목](w-sensor-0-sdk-ctypes-four-items-159.md), [HeapAlloc 비교](w-sensor-0-opaque-heapalloc-comparison-159.md)의 결론을 다시 조사하지 않는다. 명시된 기본 ABI 조건에서 확정 mismatch는 없지만 실제 runtime ABI는 미검증이다. opaque backing alignment는 **NOT_VERIFIED/P1, 코드 변경 필요 UNKNOWN**이다. 반복 정렬 조사는 종료하며 HeapAlloc 또는 수동16B 변경을 자동 승인하지 않는다.

## 2. 사용자 결정은 아래 두 개로 한정한다

| 결정 | 현행 유지 선택 | 변경 제안 — 모두 PROPOSED / NOT ADOPTED | 선택 후 효과 및 중단 조건 |
| --- | --- | --- | --- |
| **D1. hard120의 장애 보장 범위** | T0부터120초 안에 종료·회수 확인·receipt 인수까지 **모든 host/kernel 장애와 M/R 사망을 포함해 무조건 완료**를 요구 | 지원 OS/신뢰 가정과 포함·제외할 장애를 사용자가 명시한 조건부 보장으로 변경할지 결정. 정상100+정리20 및120초 내 완료 관측 기준은 유지하되, 보장의 적용 실패 집합을 바꾸는 것은 실질적 정책 변경임을 명시 | 현행의 문자 그대로 무조건 보장이 필수면 B 개발·Native 실측 **중단/NO-GO**. 변경 의향만으로도 구현 불가: 명시 장애 목록·제외 위험 disposition·승인자가 확정된 정책 artifact와 별도 작업 승인이 필요. 범위를 좁힌 보장을 현행 준수라고 쓰지 않음 |
| **D2. B의 actor/Job·회계·책임 묶음** | self Python1/child0/Job0 및 신규 actor 금지 유지 | 측정 대상 T1과 외부 M1을 구분하여 최소2 actor, T Job0→Job1을 허용할지 결정. M이 receipt receiver R을 겸하는 최소안, 실제 bootstrap P·root/ledger/receipt owner·M의 상한/집행/센서/비용을 함께 승인 대상으로 지정 | 거절 또는 owner/상한/집행 근거 미확정이면 B 착수 STOP. 승인돼도 D1과 admission 미충족이면 Native NO-GO. 별도 R이면 최소3 actor가 되므로 추가 비용·수명 승인 없이는 추가 금지. P가 별도 실행 프로세스라면 그 비용/actor도 별도로 계상 |

**권고:** D1에서 무조건적 요구를 유지한다면 구현 예산을 투입하지 않고 현재 NO-GO에서 종료한다. 사용자가 D1의 명시적 변경 검토와 D2 묶음을 선택할 경우에만, 정확한 장애 범위와 미정 책임·상한을 승인 artifact에 채운 뒤 좁은 TEST-only 구현 작업을 별도로 승인받는다. 답변 누락/모호한 “진행”은 정책 채택으로 보지 않는다. 이번 문서의 어느 선택도 채택되지 않았다.

## 3. 후보 B가 요구하는 정확한 정책 차이와 비용

| 항목 | 현행/확인 사실 | B 제안과 미정 사항 |
| --- | --- | --- |
| process 범위 | 현재 self-only 후보는 자기 Python1, child0, Job0이고 신규 actor 금지 | “총 프로세스1”이면 M+T는 불가. “측정 대상1”로 변경 승인할 때만 M+T 최소2 가능. T child0와 shell/helper/service 추가 금지는 유지. Python interpreter·DLL loader도 각 actor 비용에 포함 |
| T 제한 | workload Job active≤1/commit≤512MiB/CPU affinity1은 기존 Job 근거이며 Job0 self 프로세스의 OS cap 증거가 아님 | M은 T의 J 밖. T는 시작 전에 Job-list association과 suspended 생성, 제한 설정/requery·membership 확인 후에만 resume 후보. active1/Job commit512MiB/affinity1bit를 실제 집행·검증해야 함. Create→Assign fallback 금지. affinity는 CPU rate나 deadline이 아님 |
| M/R/P | 실제 실행·신뢰·기동·사망 감지 주체 미확정 | 최소안 R=M이면 M 사망 시 결과/receipt 수신도 UNKNOWN. 독립 R 또는 M을 감시할 P가 실제 없다면 있다고 쓰지 않음. 외부 actor 허용 자체가 무조건 장애 보장을 만들지 않음 |
| M 상한·accounting | target512MiB를 M에도 집행했다고 볼 수 없음. PJ-256/총768MiB 미채택 | M의 CPU time/affinity, commit/RSS, process/handles/threads, runtime/import/DLL/buffer, 기동~인수~종료 수명, 파일/temp/log 비용별 **상한·단위·센서·OS 집행 경계·owner**를 승인 artifact에 기입. commit과 RSS는 다른 센서. 미정 값은 0비용이나 무제한 허용으로 처리하지 않고 admission BLOCKED |
| 합산 방식 | global 파일/read 예산과 RAM/Job commit은 별개 | peak process는 동시 살아 있는 M+T+실재 P/R, host commit은 같은 시각의 각 actor commit과 별도 OS overhead로 계상. Job cap을 RSS/전체 host RAM 상한으로 대체하지 않음. 파일은 공통 ledger에서 동시 partial/final/raw/report/evidence/복사본과 UNKNOWN 예약을 합산. 수치 새 발급 없음 |

과거 G1 empty PASS/controllerOutsideThisJob, G2/순수 Fake 결과는 새 M/J/T 구조의 Native PASS가 아니다. M 제한 집행 주체와 root owner는 D2에서 지정해야 하며, 이미 존재하는 trusted launcher/service를 가정해 bootstrap 비용을 숨기지 않는다.

## 4. hard120 완료와 요청·불명은 구분한다

T0는 승인된 공통 clock의 run 시작이다. preflight/bootstrap/root/launch/binder/capture/storage/cleanup/수신을 모두 포함한다. D100=T0+100초, D120=T0+120초이며 epoch를 재시작해 예산을 늘리지 않는다. Job 자원 제한 자체는 wall-clock deadline 집행기가 아니다. TerminateProcess 요청은 비동기이며 wait/exit 관측, target graph/handle·마지막 Job 참조 정리와 receiver ack는 별개다. 기존 수명 계약의 의미만 요약하며 새 API 검증을 주장하지 않는다.

| 관측 | 판정 원칙 |
| --- | --- |
| D120 이전 의무 모두 완료 관측 | 정확한 target 종료/잔여 graph·handle/Job 의무 및 보존할 증거의 수신 시각을 각각 확인해야 하는 완료 후보. 그래도 센서 admission/attestation PASS는 아님 |
| terminate 요청만 있음 | 종료·회수 확인 아님. D120에 요청했거나 확인이 없으면 기한 내 완료 실패 |
| exit/receipt를 D120 뒤 확인 | 늦은 사실은 보존하지만 deadline exceeded이며 기한 내 성공으로 소급하지 않음 |
| wait/close/fsync/API 미반환, M/R 사망, host/kernel outage | UNKNOWN 또는 deadline 미확인. 같은 host가 실행/기록 불가능하면120초 내 회수·receipt 필달을 무조건 보장할 수 없음 |

D100에 정리를 시작한다고20초 내 완료 상한이 생기지 않는다. 더 이른 kill 요청 역시 scheduler/kernel/지속 OOM/receiver 사망까지의 유한 상한 증거가 아니다. 완료/요청/기한 초과/UNKNOWN은 결과 설명이며 새 코드 상태 enum이나 허용 성공 상태가 아니다. 절대 보장을 유지하면서 구현으로 해결됐다고 선언하는 선택지는 없다. D1 변경 전에는 현재 요구를 조금도 완화하지 않는다.

## 5. 첫 Native 전 담당자·증거·fail-closed admission

아래는 새 조직/서비스가 아니라 **실명을 지정해야 할 책임 슬롯**이다. 현재 지정·구현·입증되지 않은 항목은 모두 BLOCKED이며 문서 서명만으로 runtime 증거를 대체하지 않는다.

| 의무 | 지정할 담당자와 필요한 artifact | FAIL-CLOSED 규칙 |
| --- | --- | --- |
| P/bootstrap·M lifecycle | 사용자 승인 시작/취소/사망 처분 owner, M 이미지/권한 SID/parent/outer Job·정책 버전·T0·예산과 exact handle lease | 주체 부재/권한·상위 Job 불명/생성 UNKNOWN이면 T 시작 금지. 정확 생성 handle과 creation identity 없이 PID reopen/추측 kill 금지 |
| source/runtime/ABI | admission 담당자가 clean HEAD/sourceCommit·byte manifest, M/T image·Python runtime·DLL/export/OS build/ABI/principal·부모의 출처·검증 시점·TOCTOU 범위를 제출 | hash 입력은 attestation 아님. 불일치/시효/unknown은 거부. alignment P1 미해결을 임의 PASS/16B 추정으로 닫지 않음 |
| root/lease | root 담당자가 canonical object/parent identity·SID/ACL/reparse chain·same-SID hostile writer 범위·lease/보존/정리 허가를 인수 | TEMP/create-only 콜백 검사만으로 배타 소유를 주장하지 않음. 교체/unknown이면 접근·cleanup STOP, 기존 원본 보호 |
| Journal/receipt/R | T의 동일 J0·단일 binder handoff/preowner1회, 최초 오류·secondary·partial staging, M/R의 종료/누락·late error 수신과 receipt 인수 책임 | pre-Journal 오류는 기록이 없을 수 있음. snapshot 뒤 secondary는 final에 자동 반영되지 않음. flush/fsync/close/publish/readback·R ack와 power-loss durability를 구분. accepted final 자동삭제 금지. M=R 사망 시 UNKNOWN |
| global16MiB ledger | 지정 ledger owner가 write 전 logical 예약, 실제 byte 전환·cleanup 확인 후 반환과 explicit read 누적을 별도로 증명 | partial/final/raw/report/evidence/복사본 동시 보유 및 미확인 예약을 포함. local2×payload는 global ledger 아님. quota/소유 불명은 저장·실측 STOP. RAM 비용은 파일 예산에 숨기지 않음 |
| 단일 시도·실패 처분 | 실행 owner/R이 attempt1/retry0, 센서 baseline3+sample7≤10, child0·network0, freshness30·handshake5(해당 시)·공통 clock, 실패 보고 규칙을 인수 | M의 관리/loader API를 센서10회 밖 무료 비용으로 취급하지 않음. capture/record/storage 재진입·무단 retry0. FALSE/partial/unknown/기한 초과면 중단·원본 보존, 성공 승격 금지 |

## 6. 승인 후에도 분리할 최소 작업 순서

1. **정책 결정 먼저:** D1/D2의 선택, 정확한 장애 범위·미해결 위험 disposition, P/M/R/root/ledger 담당자와 M 상한·집행 근거를 승인 artifact에 확정한다. 부족하면 코드/테스트 착수 금지.
2. **다음 가장 작은 구현 작업 한 개:** 별도 명시 승인하에 기존 계약을 재사용한 M–J/T 진입점·단일 handle lease의 TEST-only 준비 범위만 정한다. 무조건 차단을 유지한 미실행 준비와 허용할 순수 검증을 승인서에 한정한다. 실제 Supervisor/Job/receiver 생성·배포는 자동 포함하지 않는다.
3. Runtime binding/admission/root·global ledger/receipt·late error 인수의 독립 증거와 제한 Windows 검증은 각각 별도 승인 후 확보한다. opaque allocator 선택도 명시 승인·소유권 증거 없이는 변경하지 않는다. 과거 PASS 재사용으로 통과시키지 않는다.
4. 위 조건이 충족돼도 **첫 actual Native self-only1회는 별도 실행 승인**이다. 정책 변경이나 TEST-only 준비 승인은 native gate 해제·실측 승인이 아니다. G2 full/S5/독립 Git collector는 별개 BLOCKED로 유지하며 센서 결과로 우회하지 않는다.

현재 허용되는 다음 행동은 사용자 D1/D2 리뷰뿐이다. 새로운 일반 실행기/서비스/프로젝트나 추가 ABI 재감사를 자동 시작하지 않는다.

## 7. 이번 변경·보존 기록

- 시작 원격/로컬 HEAD와 base 일치, 소유 worktree clean. root agent만 활성, 같은 native thread의 직전 요청 completed/이번 요청만 진행 중 확인. 별도 경합 없음. 과거 usageLimitExceeded 실패와 복구 완료를 이번 성공으로 재분류하지 않는다.
- **신규 문서1/코드0/테스트 변경0/suite0/import·AST0/Native0/file fixture0.** 기존 파일·문서·원장/PR state/정책 변경0. 문서 commit과 일반 Git/hash 조회는 실행 검증으로 세지 않는다.
- opaque 비교 SHA `11effc61c08bfb15b22ff2edd0fdfa8c3f6091162777605ecc19c15a397cc1bc`, sdk 네 항목 SHA `e91c603b05fc415a48e5840ffc5192165a8fc57f640786df9485d80bff2f6c20` 불변.
- pure33 raw `dc31002a2b791a1e61339a9d2725d247304a1cbc670136eca9df4deb715cc09f` / evidence `12ad4d0415a72e9ec5db4354d3860cd9b1f69b19a25a35b69351040a00eacbed`, prior FAIL raw `423fbe8499bf97c07a0ddbb99b7b45011aaf1d9b4d323f4149b89fcbe80eca9d` / evidence `7aebac591a870f4f90039c5e4560accc92c93d36659216344ed6e7c1e3fdbc4d` 불변. 과거 G1/PID2/PASS/FAIL을 재실행·재분류하지 않는다.
- 두 첫 unconditional `SensorError('WINDOWS_SENSOR_BIND_BLOCKED')`, caller MOCK_ONLY/canProceed=false/stop=true, proof=false/complete=false/NOT_ADMITTED/threadCount unsupported 유지. workload active1/512MiB/CPU1, normal100+cleanup20, handshake5(if applicable), freshness30, global logical/read16MiB 불변. PJ-256/768MiB 미채택.
- **ADOPTED=NONE, Native first1 NO-GO**, Sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 NOT_STARTED, #157/#159 OPEN, PR205 OPEN Draft·미병합. 최종 문서 SHA/원격 HEAD는 자기 참조를 피하여 완료 보고에 기록한다. ready/merge/close/정책 채택·자동 후속 착수0. 사용자 리뷰 대기.
