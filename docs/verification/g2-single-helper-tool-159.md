# PR #205 G2 고정 비Java helper 도구 — 구현·정적 검토만

> **후속 P1 판정: 실행 BLOCKED.** [생성 소유권 검토·합성37·차단 계약](g2-create-ownership-p1-159.md)이 아래 과거 실행 가능성 판단보다 우선한다. 현재 `execute()`와 CreateProcess dispatch는 잠겨 있다. 아래 과거 CLI 템플릿이나 승인 플래그로 해제되지 않으며 AST17 원장은 native 안전 보증이 아니다.

## 결론

고정 Python helper1개를 대상으로 하는 독립 TEST 도구를 구현했다. **실제 G2/helper/WinAPI/Job/probe/컴파일/JVM/JUnit/Gradle 실행은0회**다. 최종 AST17항목만 확인했으며 모든 native 수명·프로토콜·자원 결과는 NOT_TESTED다. 실제 실행은 HOLD이며 별도 코드 리뷰·사용자 승인이 필요하다.

시작 시 remote main/base `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`, #205 HEAD `bea4da0c364ec9b26fe6d255fe65a312c8407aac`와 clean 소유 worktree가 일치했다. chat 내 다른 agent는 없었다. 비소유 프로세스/Job/Docker/포트 probe나 조작은 하지 않았다. 이번에 생성한 것은 자기 worktree의 소스·정적 원장·문서뿐이다.

기존 G1 run `3e42d8c18fc74b989a9b3c3012bac4bb`의 PASS_JOB_BASELINE_ONLY/exit0/source `c6c4f37f67748c414673a079e4a05062e3e6dce7`와 raw SHA `ced11419ef1ef95c6ad3984841b7c28e0436b72433ad5002f84c4c731752129e`는 그대로다. G1을 재실행하지 않았다. 과거 run75af3d FAIL의 PID2 원인은 미확정, 합성 decoder/state48개는 PASS_SYNTHETIC_ONLY, Jupiter17개는 NOT_TESTED를 유지한다.

## 선택한 구현과 분리

* [g2_single_helper.py](../../scripts/g2_single_helper.py): native CreateProcessW를 사용한 소유 controller다. 기존 WindowsScope/usage/Jupiter runner/Popen을 사용하지 않는다. G1의 비활성 ctypes 정의·제한/metadata 함수만 import하며 **G1 execute는 호출하지 않는다.** G1 소스는 수정하지 않았다.
* [g2_marker_helper.py](../../scripts/g2_marker_helper.py): 명시된 controller와 같은 로컬 Python 실행 이미지만 사용하는 standalone helper다. `-I -S -B`로 실행하도록 고정했고 다른 helper/binary 선택 옵션·셸 임의 명령·네트워크 listener가 없다. helper는 자기 PID metadata와 자기 root의 READY/release/result만 다룬다.
* [check_g2_static.py](../../scripts/check_g2_static.py): 위 파일과 G1/model의 AST만 읽는다. native/controller/helper 모듈을 import하거나 실행하지 않는다.

G2는 기존 G1 receipt/summary의 고정 byte SHA와 제한 PASS/exit/close를 읽어 precondition으로 사용한다. checkout의 줄바꿈 변환 등으로 고정 byte hash가 다르면 실패하며 과거 원장을 다시 쓰거나 기대값을 자동 변경하지 않는다. 이 precondition은 새로운 child admission 검증을 대신하지 않는다.

## 예정된 정상 흐름 — 전부 미실행

1. 명시적 G2 실행+risk flag가 없으면 BLOCKED/exit4다. controller가 source/clean 상태를 외부에서 먼저 고정해야 한다. 도구는 git subprocess를 사용하지 않으므로 source commit은 선언값이며 실제 source/tool/runtime hash와 구분한다.
2. Windows build·Python 이미지 SHA·G1 증거 SHA·x64 ABI·가용 자원과 canonical parent를 확인한다. UUID `g2-single-<run>`/`.g2-owned`를 배타 생성한다. source/helper/Python 파일 hash·고정 인자 digest를 기록한다.
3. anonymous Job 하나를 만들고 첫 Set부터 flags0x2218/active1/commit512MiB/단일 affinity를 설정·재조회한다. 새 Job의 빈 snapshot을 얻는다. 이것은 G2 안의 precondition이며 별도 G1 runner 재실행이 아니다.
4. mutable UTF-16 command buffer와 explicit lpApplicationName으로 **CreateProcessW call site1개**에서 helper를 suspended/no-window(0x08000004)로 만든다. handle inheritance=false, 임의 셸/실행 파일 검색은 없다. Job에 assign한 다음 같은 process handle의 PID/creation/image/소속을 확인한다.
5. SUSPENDED snapshot에서 class9→1→3→같은 소유 handle observer→1→9를 읽는다. raw PID가 정확히 기대1개가 아니면 즉시 중단한다. 모르는 PID를 OpenProcess로 열지 않는다. ResumeThread는1회이고 이전 suspend count가1이어야 한다. 0/>1/실패는 재시도하지 않는다.
6. POST_RESUME snapshot 후 READY를 최대5초 기다린다. READY의 run/source/helper hash/Python hash/PID/phase가 고정 binding과 같아야 한다. **READY 뒤 추가 긴 snapshot을 끼우지 않고** release marker를 쓴다. helper도 READY 뒤 release를5초만 기다린다. native 조회 지연으로 이 창을 놓치면 실패/불명으로 남기며 시간 연장하지 않는다.
7. release 후 종료를 최대5초 관측한다. EXIT_WITH_HANDLE snapshot은 같은 handle/creation/image와 wait0·exit0 및 유효 exit time을 확인한다. helper-result도 같은 binding/RELEASED여야 한다. 테스트 marker이지 Worker/서버 ACK가 아니다.
8. 정상 종료 확인 후 thread handle→process handle을 각각1회 닫는다. 이어서 Job class1/3/9를 **1회만** 읽어 Total1/Active0/Terminated0 및 빈 PID를 확인한다. 참조 해제 직후에도 OS/외부 참조가 남아 값이 불명확하면 INCONCLUSIVE로 끝내며 0이 될 때까지 polling하지 않는다. 마지막에 Job handle을1회 닫는다.
9. receipt/최종 summary/exit가 결합돼야 제한된 성공이다. 어느 단계도 javac/Jupiter나 다음 실험을 호출하지 않는다.

정상 기준을 만족하면 `PASS_G2_HELPER_LIFECYCLE_ONLY/exit0`, 명백한 불일치/예상 밖 오류/정리·기록 실패는 `FAIL/exit1`, 불명 조회·race·예산 부족은 `INCONCLUSIVE/exit4`다. 성공은 원래 PID2 사건의 원인 확정이 아니다. 실제1개가 있는 Job에서 생긴 새 사실을 별도로 해석해야 한다.

## handle·관측 계약

CreateProcessW가 성공한 경우 반환한 process/thread handle을 controller가 소유한다. Popen private handle이나 PID 재open을 사용하지 않는다. thread는 resume에 마지막으로 쓰고 cleanup에서 닫는다. process는 종료·exit metadata까지 사용한 뒤 닫는다. 이미 닫은 process handle로 다시 query하지 않고 Job만 사후 query한다.

observer는 IsProcessInJob을 먼저 확인한다. live 단계는 반드시 자기 Job 소속이어야 한다. 이미 종료돼 소속이 해제된 경우에는 **CreateProcess부터 계속 보유한 같은 handle·기존 creation·확정 wait0**가 있을 때만 그 자기 종료 정보 확인을 허용한다. raw 목록의 알 수 없는 PID를 조사하는 예외가 아니다. 종료 직후 PID 목록은 `[ownedPid]` 또는 `[]`일 수 있으므로 EXIT 단계에서 구분해 보존한다. 목록2/다른 PID는 무조건 중단 사유다.

GetProcessTimes의 exit time은 live 상태에서 undefined다. `exitTimeValid=false/exitFileTime=null`을 기본으로 두고 앞뒤 wait0 후 다시 얻은 값만 유효하게 공개한다. exitCode259를 단독 생존 판단으로 쓰지 않는다. WaitForSingleObject(0)의 raw 반환값, GetExitCodeProcess, creation·phase를 분리하며 비원자적 race를 감추지 않는다.

이미지 비교는 QueryFullProcessImageNameW 값과 명시된 로컬 이미지의 **ntpath 문자열 비교**다. 관측한 임의 image 경로를 resolve/open하지 않는다. 공개 자료는 imageMatches/고정 역할/PID/creation/예외 유형·Win32 code만 남긴다. 경로·명령 인자·stack은 공개하지 않는다.

명령 marker는 controller가 만든 고정 인자의 digest와 helper READY의 binding으로 검증한다. OS 명령줄 readback은 **구현하지 않았고 `osCommandLineReadback=false`**다. explicit 이미지·명령 생성·받은 marker를 결합한 증거이지 PEB/원격 명령줄 조회 성공으로 주장하지 않는다.

정상 경로는 initialActor와 최대4개 snapshot(empty/suspended/post-resume/exit), 별도 afterHandles metadata다. 실패는 이미 읽은 partial row와 firstAnomaly/firstFailure를 보존하고 이후 정상 단계는 생략한다. snapshot 쓰기가 뒤따라 실패해도 원래 원인을 secondaryErrors로 대체하지 않는다. raw PID2를1개로 필터링하지 않는다. Job Accounting과 PID 목록이 한 시점의 원자적 census라는 가정도 없다.

## 정리와 미확정 Create 결과 — 실제 실행의 중요한 HOLD

* 정상 Create 성공이 확인된 handle만 강제 종료 대상으로 삼는다. 이상 시 같은 소유 process handle을 Wait0으로 확인하고 필요하면 TerminateProcess를1회 요청한 뒤≤5초 종료 확인을 시도한다. raw PID 또는 관측한 다른 member에 TerminateProcess/OpenProcess를 호출하지 않는다.
* thread/process/Job CloseHandle 성공을 각각 기록한다. 정리 실패는 원인 원문을 노출하지 않고 최초 실패와 별도로 기록하며 최종 nonzero다. 보존된 root/partial marker는 무작정 삭제하지 않는다. helper의 정상0, 오류70, 실패 metadata도 기록할 수 없으면71을 쓰며 정확한 원인을 모르면 추측하지 않는다.
* **native CreateProcess의 결과를 Python에서 확정하기 전 interrupt/예외가 발생하는 경계는 미해결 위험이다.** wrapper가 성공 반환을 기록한 경우에는 바깥 Python 기록이 중단돼도 PROCESS_INFORMATION의 소유 handle을 회수한다. 그러나 성공/실패가 확정되지 않은 경계는 UNKNOWN_NATIVE_BOUNDARY로 기록하고 검증되지 않은 handle/PID를 추측해 제어하지 않는다. 이 경우 아직 Job에 assign되지 않은 suspended helper가 남지 않는다고 보장할 수 없다. Job close만으로 그 프로세스 정리를 보장하지도 않는다. **이 경계를 검토하지 않은 채 G2를 실행 준비 완료로 선언하지 않는다.**
* suspended 생성과 assign 사이에는 아직 Job 한도가 적용되지 않는 짧은 구간이 있다. 생성 이전의 메모리 작업이 Job 한도로 소급 검증된다고 가정하지 않는다. 정상 helper 코드가 이 구간에서 실행된다는 뜻은 아니지만 전체 host 비용512MiB 보증으로 표현하면 안 된다.
* 동기 WinAPI나 filesystem 작업이 돌아오지 않으면 cooperative120초·5초 handshake가 hard termination을 보장하지 않는다. 이전 G1의 위험 수용은 G2 승인·이 추가 생성 위험의 수용이 아니다.

실제 G2 실행 승인 전에는 정상 수명뿐 아니라 위 native 결과 불명/정리 미확정 경계를 리뷰해야 한다. 필요한 안전 근거를 얻지 못하면 **HOLD/NO-GO**가 맞으며 권한/한도/불변식을 완화하지 않는다. 이번에는 이를 재현하는 실험이나 추가 실패 주입을 하지 않았다.

## 자원·파일 protocol

| 항목 | 구현 정책/미검증 |
|---|---|
| 실행 이미지 | controller와 같은 명시 Python 이미지 SHA를 요구. 고정 helper 소스 SHA와 version/isolated/no-site/no-bytecode를 READY에 기록하도록 작성 |
| 프로세스 | CreateProcess/Assign/Resume 각 call site1개, 새 Job active≤1. controller는 자기 Job 밖. 실제 동시 수/footprint는 NOT_TESTED |
| memory/CPU | Job commit512MiB/CPU1 affinity, Java128MiB는 미사용. controller·preassign 비용을 포함하는 전체 host 보증 아님 |
| 데이터 | host logical16MiB, 파일2MiB, source/runtime hash 파일4MiB, payload0. root metadata64KiB reserve 포함. 물리 allocation 센서 아님 |
| helper 파일 | READY/result/failure 각≤4KiB. helper rename과 controller stat 경합을 피하려고 알려진 helper 파일·staged 비용16KiB를 보수적으로 예약하고 exit 후 실제 이름/크기/소유 leaf를 확인 |
| 시간 | 일반 작업100초+정리 reserve20초를 전체120초 안에 둠. READY/release/exit 대기는각5초. native 호출/정리의 종료 상한은 미보장 |
| 관측량 | 정상 phase 고정/알 수 없는 PID 상세 조회0. native call 로그4096개에서 일반 진행 중단; 자기 정리 호출은 누락하지 않음. 실제 serialization/정리 비용·한도 동작은 NOT_TESTED |

helper는 자기 marker가 맞는 root에만 원자 READY/result를 쓴다. 다른 root를 정리하거나 old evidence를 수정하지 않는다. parent는 helper가 실행한 동안 알려진 파일의 최대 예약량을 host 합산에 넣는다. stage와 final을 동시에 계산하고 조용한 truncation은 하지 않는다. 사용자 파일에 대한 보안 공격/ACL 변경/FS 완전 불변성 시험이 아니다.

성공 판정은 G1과 마찬가지로 receipt 단독이 아니라 최종 receiptFinalized=true·같은 SHA·같은 제한 status·exit0·소유 helper 종료 및 모든 handle 정리가 함께 맞아야 한다. 늦은 기록/시간/출력 실패에서 남은 candidate 파일을 성공으로 쓰지 않는다. fsync crash durability나 서버 receipt/Worker claim/ACK를 입증하는 도구가 아니다.

## 실제 정적 검증

첫 코드 commit `e9b0c70a4a34a55ed1b1c7745f67301fcbcdd7dd`의 구조 검사16/16은 [초기 정적 원장](g2-single-helper-static-e9b0c70a4a34-evidence.json)에 보존했다(SHA256 `cfcffcb3f98cb2eefd23a75bed9505487c950c2470ae9eab6e52183c5de12c4a`). 이후 수동 검토에서 Accounting 조회 실패를 뒤늦게 검사하는 경로와 helper 실패 자료 조회 오류가 성공 후보에 남는 경로를 찾았다. TEST-only로 다음 정상 조회를 즉시 차단하고 실패 상태를 보존하도록 수정했다. 실제 OS/제품 결함 재현이 아니라 실행 전 코드 검토 결과다.

최종 코드 commit **`10dc21756d9ce7431d385053e9dcca3439b366c2`**에서 다시 AST만 검사했다. 결과 **STATIC_G2_CHECKS_PASS17/17**, [최종 정적 원장](g2-single-helper-static-10dc21756d9c-evidence.json) SHA256 **`39b95317fe6384db8ee54dddde275048463dcd5b64b43215f27b268b9d0a7eb9`**다. 정적 checker 실행은 초기/최종2회이며 이를33개의 독립 테스트라고 합산하지 않는다. G2/helper/G1/model은 어느 경우에도 import하지 않았다. 문법 AST 읽기 외에 컴파일·bytecode 생성도 하지 않았다.

검사는 추가10개 API/signature 일치, 고정 dispatch, Create/Assign/Resume site각1개/Create loop 부재, no-window+suspended flag/handle inheritance false, 금지 PID 재조회·셸 route/import, 모듈 수준 실행 없음, 실행+risk guard, 고정 helper/isolated flags, Accounting guard가 PID/actor 진행보다 앞서는 위치 등을 확인했다. **정적 문자열·AST 경계 검사이지 모든 동적 행위의 형식 증명은 아니다.** 특히 ctypes ABI 실제 평가·실제 handler 결과·helper footprint·Windows race·native cleanup은 하나도 검증하지 않았다.

정적으로 검토한 Windows x64 기대값은 STARTUPINFOW104B, PROCESS_INFORMATION24B/PID offset16, stdin offset80이다. runtime에서 G1 ABI와 함께 맞는지 확인한 뒤에만 프로세스 생성하도록 작성했다. CreateProcess의 lpCommandLine은 mutable UTF-16 buffer, explicit lpApplicationName, inheritance=false다. ResumeThread의 반환값은 BOOL이 아니라 이전 suspend count이며 WAIT0도 성공값이므로 별도 처리했다. 근거: [CreateProcessW](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-createprocessw), [STARTUPINFOW](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/ns-processthreadsapi-startupinfow), [PROCESS_INFORMATION과 handle 책임](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/ns-processthreadsapi-process_information), [ResumeThread](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-resumethread).

## 별도 승인 이후만 사용하는 템플릿 — 이번 실행 금지

```powershell
# 위험·코드 리뷰와 G2 단1회 실행 승인이 별도로 있어야 한다.
python -B scripts/g2_single_helper.py --execute-g2 --accept-cooperative-timeout-risk `
  --parent <approved-canonical-local-parent> --run-id <new-32hex-id> `
  --source-commit <approved-clean-40hex-head> --expected-windows-build <approved-build> `
  --expected-python-sha256 <approved-controller-and-helper-image-hash>
```

source/clean/도구·Python·helper hash와 실행 목적/인자 manifest는 controller가 외부에서 먼저 고정해야 한다. flags가 사용자 승인을 대체하지 않는다. 다음 단계로 이동하거나 G2를 재실행하는 CLI는 없다. 최초 실패·불명·한도 초과에서 STOP/원본 보존/반복0이다. G2 실행 자체의 새 승인은 현재 없다.

이번 변경은 TEST-only 신규3파일·정적 원장·문서/README다. 제품 Worker/SourceSession/View/Capability/opener/Path·SHA·ACK·fencing/Gradle deps/DB/API/config와 기존 G1/FAIL/합성48/JUnit 관련 원장은 변경0이다. 최종 문서 commit은 위 코드 commit 뒤 docs-only다. #157/#159 OPEN, C1 HOLD/A 유지/B 비권고/D2 미착수 및 Draft #205 리뷰 대기를 유지한다.
