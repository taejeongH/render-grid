# W-SENSOR-0 실행 환경 선택: E0 단일 승인 게이트

기준 source/PR HEAD `72a75e2e841e0f1906e5f44951204ad6f2d35e4a`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`. **ADOPTED=NONE, Native first1 NO-GO.** 이 artifact는 실행 환경 선택과 그 이후 코드 준비의 조건만 제안한다. 정책 채택·구현·측정 승인이 아니다.

## 지금 확인된 entrypoint와 신뢰의 끝점

[고정 source](https://github.com/taejeongH/render-grid/tree/72a75e2e841e0f1906e5f44951204ad6f2d35e4a)의 `README.md:274–292`는 사용자가 Windows installDist의 `worker.bat`를 수동 실행하는 지침이다. `worker/build.gradle.kts:1–13`은 Java21 application main=`WorkerApplication` 배포 정의이며, 설치·현재 실행·trusted Windows parent의 증거는 아니다. `BlenderExecution.java:131–140`는 ProcessBuilder.start 이후 PID 기록/wait, `SubmissionRecovery.java:279–297`은 재기동 후 PID+startInstant 대조/종료 확인이다. 기존 경로로 M birth-time containment와 사망 후 receipt 인수를 입증하지 못한 [직전 source 판정](w-sensor-0-existing-bootstrap-owner-source-proof-159.md)을 유지한다.

`controller_self_windows.py:82–85,229–232`의 binder/native owner는 첫 unconditional BLOCKED다. `w_sensor0_caller.py:7,115,185–186`의 prepare/consume는 함수이며 native 실행 CLI가 아니다. binder 후보는 내부 call_preowner1회 후 handoff dict를 반환하므로 외부에서 다시 감싸면 안 된다(`controller_self_windows.py:44–81,152–166`). `g2_single_helper.py:503–509`의 실행 후보도 BLOCKED다. 테스트 파일의 main을 실측 runner로 간주하지 않는다. Worker 배포나 Docker 기본 ENTRYPOINT에 W-SENSOR 자동 기동 연결은 조사한 source에서 확인하지 못했다. 사용자 shell/desktop은 정책 서명·시작 주체 후보일 뿐 exact target handle lease·OS cap·M 사망 감지 증거가 아니다.

**조건부 신뢰의 끝점 제안:** 아래 선택2에서는 사용자에게 실제로 제공된 Windows host의 OS/kernel과 명시된 기존 관리 경계의 운영 owner를 신뢰 기점으로 삼는다. 이 경계 위에 또 다른 P를 필수 개발하지 않는다. 대신 경계의 실재·계약·권한·비용과 포함/제외 장애를 명시 승인해야 한다. source/runtime attestation·스케줄링/termination의 strict 상한이 자동 생기는 것은 아니다. host power loss/OS 전체 정지처럼 같은 host가 관측할 수 없는 실패의 제외조차 아직 미채택이며, 일반 hang/OOM을 그 이름으로 제외하지 않는다.

## 선택 비교 — 권고는 2 하나, 존재 확인 전 조건부

| 선택 | actor·OS Job·delivery 변경 | bootstrap/death·root/receipt | D120·정책 충돌 판정 |
| --- | --- | --- | --- |
| 1 제품 Worker를 직접 P로 승격 | JVM P+M+T이면 최소3 actor. Windows pre-start native owner와 관리 제한·제품 배포 변경 필요; target J 외 관리 경계도 미정 | 제품 재기동 저널은 W-SENSOR root lease/독립 receiver가 아님. Worker 자신의 시작/사망은 여전히 gap | 현재 ProcessBuilder·사후 복구로 hard120 미충족. 센서 준비가 제품 책임 변경으로 확대되어 우선 선택하지 않음 |
| **2 외부 제공 OS/trusted launcher를 경계로 두고 M+T** | run 자체 M1+T1, target J1 제안. 외부 launcher가 process/service면 실제 actor·RAM/CPU/handles/파일/수명을 추가 계상. M 제한용 기존 상위 Job/containment 유무와 개수는 artifact로 확정, 공짜/Job0로 추정 금지 | 실제 공급된 경계가 M 생성 전 제한·보호된 handle/death 인수·receiver/root 권한을 계약해야 함. 수동 shell만 있으면 미충족. M=R crash의 인수 주체가 없다면 거부 | **단일 조건부 권고.** 현재 존재/권한 미확인. 현 actor 금지·target Job0와 충돌하므로 별도 정책 승인 필요. 실제 kernel scheduling/I/O·kill/wait/R ack 상한 미입증이면 여전히 NO-GO |
| 3 새 P+M+T 개발 | 최소3 actor와 P 기동/관리 cap·Job/owner 새 구현·배포·비용 추가 | P 자체 bootstrap/death를 또 새 supervisor로 채우는 재귀를 해결하지 못함. root/receipt도 자동 보장 안 됨 | 현재 필수로 확정하지 않음. 선택2가 없다고 자동 전환하지 않고 STOP. 별도 개발 결정을 요구 |

## 외부 사실은 아래 두 개만 요청한다

1. **누가 어느 환경에서 시작할 것인가?** 사용자가 이미 아는 Windows 버전/build, exact Python 이미지·버전, 기동할 사람/계정과 보유 권한을 답한다. 모르면 `미확인`으로 남긴다. 새 명령·host probe·관리자 권한 변경은 요구하지 않는다. 이전 문서의 Windows11 x64/Python3.12.1 목표가 현재 host의 확인된 사실은 아니다.
2. **이미 제공된 관리 경계가 실제 있는가?** 기존 launcher/service/상위 Job 제공자 이름·버전·운영 owner와 보유한 배포 설정/정책·문서 경로 또는 URL을 제출한다. 그 자료에 M 시작 전 cap/정확 handle 인수, M 사망 시 T·누락 receipt 책임, parent/outer Job·권한·root/보존 책임이 어디에 규정됐는지 표시한다. 없거나 수동 shell/desktop뿐이면 그대로 답한다. 새 설치·측정·추출·실행은 필요 없다.

두 사실은 이번 턴에 사용자에게 질문했으며 문서 작성 시 미확인/답변 대기다. 답변이 없어도 사실을 추정하지 않는다. runtime 실행/Job 구조를 확인할 자료가 없으면 환경 적합성은 NOT_VERIFIED다.

## E0: 하나의 승인 묶음과 최초 코드 준비 한 개

**E0 선택문:** “제출된 환경/배포 artifact를 최초 신뢰 경계로 지정하고, 그 경계가 제공하는 M birth-time cap·death/receipt 책임·parent/Job·root 및 run 회계와 명시 장애 범위에 한해, 제공자 전용 미실행 TEST-only launch 요청 준비 한 개를 승인한다.” 환경의 실재·owner·API/권한·정확 cap 값·비용·M crash 인수가 비어 있으면 이 문장을 승인 가능한 것으로 채우지 않고 STOP한다. D1 장애 범위 변경과 M+T/Job1 정책 diff는 별도 명시 채택 없이 유효해지지 않는다. E0 자료 제출/정적 적합성 검토와 코드 작업 승인은 구분하며, “다음 단계”만으로 E0 채택·native 실행을 허가하지 않는다.

E0 사실/정책이 확정되고 **별도 코드 준비 승인**을 받은 뒤 착수할 첫 작업은 기존 `w_sensor0_caller.py`에 **선택된 제공자 요청 형식으로 M launch 요청을 준비하는 TEST-only 함수 한 개**를 추가하는 범위다. 범용 launcher/새 Fake 모델/새 owner 계층은 만들지 않는다. 제공자의 실제 interface가 없으면 함수 이름/가짜 실행 protocol부터 발명하지 않는다.

| 준비 함수의 경계 | 고유 범위·통과·중단 조건 |
| --- | --- |
| 입력 | E0에 고정된 실제 제공자 interface/배포물 version, 승인 sourceCommit/clean HEAD·runtime image/정확 M executable·허용 argv, runId·공통 clock/T0, M cap·parent/Job lease 조건, root/receiver·global 예약 인수 자료. 문자열 주장만으로 검증된 OS 사실이 되지 않음 |
| 동작/출력 | 기존 prepare_caller/J0·context 검증을 재사용하여 **실제 제공자가 받는 형식의 미실행 요청**만 생성. source/run/clock/owner·root/reservation과 제공된 boundary 계약의 일치 여부를 반환. native bind/owner mint/capture·process start/storage I/O·제공자 호출은 하지 않으며 실행 gate BLOCKED 유지 |
| 준비 단계 통과 | 고정 interface에 맞는 허용 값과 동일 J0/context 인수·one-shot 요청 준비, 변경된 source/owner/cap/시효·없는 parent/death 계약의 거부를 source 및 직접 영향 순수 검증으로 확인할 수 있는 상태. 과거 Fake PASS를 실제 cap/lease 증명으로 승격하지 않음 |
| STOP | 경계 interface·M entrypoint/이미지·cap/권한/receiver 미확정, 순환 self-attestation, callback이 실제 OS 호출을 요구, root/global 예약 책임 부재이면 미실행 거부. 현재 M native entrypoint 전체가 구현됐다고 가정하지 않음. 별도 caller/native 활성화 작업을 숨겨 포함하지 않음 |

이는 환경이 선택된 후 첫 **code preparation**만 정의한 것이다. 이를 통과해도 실제 M/T 생성이나 센서 활성화·정책 채택·실측은 승인되지 않는다.

## 계속 Native NO-GO인 정확한 이유

actual deadline kill **요청**과 D120 내 wait/graph·자원 회수 확인 및 receipt 인수는 다르다. M crash/수신자 사망, process/outer Job·creation identity/handle custody, source/runtime/DLL/ABI·권한, root lease/동일 SID writer·post-snapshot secondary, global logical/read16MiB의 소유·예약·인수, opaque alignment NOT_VERIFIED/P1은 아직 닫히지 않았다. 외부 경계를 신뢰한다고 선언해 이 증거를 PASS로 대체하지 않는다. 호스트 전체 장애 범위 선택과 일반 native hang/OOM의 완료 요구도 다른 문제다. 신뢰 기점 위로 무한 P를 설계하지 않고, 필요한 계약을 제공할 환경이 없거나 승인된 장애 범위에서 D120 의무를 입증 못하면 **여기서 STOP**한다.

## 변경 및 보존 기록

- 시작 remote/local HEAD·base 일치, 소유 worktree clean, root agent만 활성. native thread는 직전 요청 completed/이번 요청만 진행 중. 기존 보고서·PASS/FAIL 지정 SHA 일치, 이전 실패/복구·과거 결과 재분류0.
- 신규 decision artifact1개만 추가. 코드/테스트/config/기존 docs/raw/evidence 변경0, suite/import/AST/Native/Job/host probe/실제 file fixture0. 문서 기록·Git metadata/hash 확인을 runtime 검증으로 세지 않는다. 문서 SHA/최종 PR HEAD는 완료 보고에 기록한다.
- 직전 P 보고서 `f01c354ad471bb3980d258d1e3a4be01f7ec3553124c238795426c0a78f161ad`, D1/D2 `45a2310f7161cbd4a3f8f462fdf17642cd4a8bd401ba83ec2880e0c31daa68e6`; pure33 raw `dc31002a2b791a1e61339a9d2725d247304a1cbc670136eca9df4deb715cc09f` / evidence `12ad4d0415a72e9ec5db4354d3860cd9b1f69b19a25a35b69351040a00eacbed`; prior FAIL raw `423fbe8499bf97c07a0ddbb99b7b45011aaf1d9b4d323f4149b89fcbe80eca9d` / evidence `7aebac591a870f4f90039c5e4560accc92c93d36659216344ed6e7c1e3fdbc4d` 원형 보존.
- **ADOPTED=NONE**. hard120(normal100+cleanup20/no reset)·receipt 인수, self Python1/child0/Job0·신규 actor 금지, attempt1/retry0, target active1/Job commit512MiB/affinity1, sensor3+7≤10, global logical/read16MiB, freshness30/handshake5(if applicable) 불변. host outage 제외/bounded model·M+T/Job1·새 P·PJ-256/768MiB 모두 미채택.
- 두 첫 unconditional WINDOWS_SENSOR_BIND_BLOCKED, caller MOCK_ONLY/canProceed=false/stop=true, all proof=false/complete=false/NOT_ADMITTED/threadCount unsupported, Sensor/G2/collector/I3 BLOCKED/C1 HOLD/D2 NOT_STARTED, #157/#159 OPEN, PR205 OPEN Draft·미병합 유지. 구현·실측·ready/merge/close/자동 다음 단계0. 사용자 답변과 리뷰 대기.
