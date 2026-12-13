# I3 실제 Windows 실행기 공급 후보 조사

## 1. 결론과 조사 범위

**현재 제약을 모두 충족하는 기존 실행기를 확인하지 못했다.** 실재 제품과 OS 기능은 찾았지만, 특정 배포물이 생성 전 containment·UNKNOWN/custody·S5·자원/증거 계약을 함께 충족한다는 근거가 없다. 이는 모든 제품이 원리상 불가능하다는 증명이 아니라 **현재 조사에서 적합성을 입증하지 못했다**는 판정이다. 유지보수·사용 실적·OS 공급자를 통합 안전성 인증으로 해석하지 않는다.

검토 source는 **`dffdc2f4a1c48359fdf566ce0f9c69a5b1775b91`**, main/base는 **`e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`**다. 시작 시 PR #205 OPEN Draft·소유 checkout clean·같은 native 대화의 현재 turn만 진행 중임을 확인했다. 공개 자료 조사일은 2026-12-10이다. 프로젝트 최신판/지원 정보는 그날 문서 관측값이며 설치된 버전이 아니다. 로컬 서비스·OS 기능·프로그램 설치 여부를 새로 probe하지 않았다.

이 문서는 [I0/I3 검토](g2-i0-i3-trust-feasibility-159.md)를 대체하지 않고 실제 공급자/배포물 근거를 보충한다. 신규 코드·runner·설정·테스트 구현0, suite/AST/합성0, actual collector/OS/native/서비스 실험0, 다운로드·설치·ACL 변경0이다. 웹 문서 조회는 실행기 검증이 아니다. G2 BLOCKED와 독립 native P1을 유지한다.

판정은 **적합/조건부/부적합/확인 불가**다. 조건부는 실행 승인이나 runtime PASS가 아니다. 현재 전체 적합 후보는0이다. `?`는 문서만으로 확인 불가이며 안전하다고 추정하지 않는다.

## 2. 실재 공급자와 배포 상태

| ID·실제 제품/공급자 | 지원·배포·라이선스·유지보수의 확인 근거 | 로컬 이용/추가 비용·미확인 |
|---|---|---|
| W0 Microsoft Windows **Job Objects + Service Control Manager** | Microsoft OS primitive/서비스 관리 기능. Job은 소속 process 한도·accounting 제공. 별도의 임의 Git executor 완성품이 아님. Windows OS 라이선스/지원 수명 적용 | primitive는 OS에 있지만 안전한 wrapper가 자동 존재하지 않음. 새 service 등록/계정/권한·코드 감사는 별도 작업. 기존 사내 supervisor 존재는 미확인 |
| W1 **WinSW (Windows Service Wrapper)** / WinSW contributors | [프로젝트](https://github.com/winsw/winsw), MIT. [공식 release](https://github.com/winsw/winsw/releases)에서 **v2.14.2, 2026-11-29** 관측. stable2.x와3.x prerelease를 구분. v3 문서는 .NET Framework4.6.1+ 또는 .NET7 기반 x64/x86 배포를 설명하나 이를2.14.2 runtime 요건으로 소급하지 않음 | 바이너리 다운로드/서비스 설정 필요. 관리 명령은 대체로 관리자 권한 필요. MIT는 별도 유료 사용료 요구 근거가 없으나 배포/OS/.NET 지원·운영 비용은 남음. 정확한 tag별 지원 Windows/runtime·보안 보증 재확인 필요 |
| W2 **Shawl** / mtkennerly | [공식 프로젝트](https://github.com/mtkennerly/shawl), MIT, Rust service wrapper. [release](https://github.com/mtkennerly/shawl/releases) **v1.9.0 (2026-05-03)** 관측. prebuilt portable 배포와 소스 빌드 경로 실재 | 다운로드와 서비스 등록 필요. [CLI](https://raw.githubusercontent.com/mtkennerly/shawl/master/docs/cli.md)는 Job 기반 `--kill-process-tree`를 문서화하나 exact x64 build별 최소 Windows 및 생성 전 membership은 확인 못함. portable은 설치 승인 불필요의 뜻이 아님 |
| W3 **Microsoft BuildXL** | [Microsoft 저장소](https://github.com/microsoft/BuildXL), MIT, README는 Windows10+ 지원. [Windows sandbox 설계](https://github.com/microsoft/BuildXL/blob/main/Documentation/Specs/Sandboxing.md)는 x64 engine/Detours 기반 감시·경로 제어 설명. 활동하는 main/공식 문서는 확인했지만 공개 최신 stable binary 버전은 확인 못함 | [설치 문서](https://github.com/microsoft/BuildXL/blob/main/Documentation/Wiki/Installation.md)에 prebuilt는 Microsoft 내부 배포, 외부는 main에서 직접 빌드한다고 명시. 빌드·native DLL·engine/cache/log가 추가돼 설치 없이 쓰는 작은 executor가 아님. 내부 사용 실적은 요청한 보안 인증 아님 |
| W4 **Sandboxie Plus / Classic** / sandboxie-plus contributors·Xanasoft | [공식 repo](https://github.com/sandboxie-plus/Sandboxie): GPL-3.0 및 추가 license notices. [공식 다운로드 목록](https://sandboxie-plus.com/downloads/)은 Plus **x64 v1.19.1**, Classic **x64 v5.74.1**, Windows7/10/11 표시. [release 페이지](https://github.com/sandboxie-plus/Sandboxie/releases) 실재. 이 버전을 모든 채널의 최신판으로 단정하지 않음 | sandbox core/서비스·driver/관리 UI 등 별도 설치·운영 검토 필요. 정확한 tag의 라이선스·premium/사업용 조건·서명/driver 의존/관리자 권한은 추가 확인. 무료 core와 모든 기능 무상·사용 허가를 동일시하지 않음 |
| W5 **Microsoft Windows Sandbox** | [공식 개요](https://learn.microsoft.com/en-us/windows/security/application-security/application-isolation/windows-sandbox/): Windows10/11의 지원 edition, hypervisor 기반 disposable guest. Windows 라이선스/지원 정책 적용 | [설치 요건](https://learn.microsoft.com/en-us/windows/security/application-security/application-isolation/windows-sandbox/windows-sandbox-install): RAM≥4GB·disk≥1GB·CPU≥2core, 가상화/OS 기능 활성화. 이는 host 최소 요건이지 guest 실측 소비량 아님. 이미 활성화됐는지 미확인. host 프로그램이 guest에 자동 설치되지 않음 |
| W6 **Windows containers + Hyper-V / Docker Desktop 또는 지원 container runtime** / Microsoft·runtime 공급자 | [공식 준비 문서](https://learn.microsoft.com/en-us/virtualization/windowscontainers/quick-start/set-up-environment): Windows10/11 Pro/Enterprise와 Hyper-V, Server2016/2019/2022/2025 지원 범위. [isolation](https://learn.microsoft.com/en-us/virtualization/windowscontainers/manage-containers/hyperv-container)에서 process/Hyper-V 구분 | runtime/image/OS feature와 host 자원 필요. OS 이미지·runtime 계약/구독 비용은 배포 선택에 따라 달라 확인 필요. 기존 Docker가 있다는 이유로 Windows container 가능/승인이라 하지 않음. 별도 Hyper-V VM도 guest image·라이선스·RAM/disk 필요 |
| W7 **Microsoft Task Scheduler 2.0 service** | [공식 문서](https://learn.microsoft.com/en-us/windows/win32/taskschd/about-the-task-scheduler): 지원 Windows에 기본 제공,2.0 API는 Vista+. [ExecutionTimeLimit](https://learn.microsoft.com/en-us/windows/win32/taskschd/tasksettings-executiontimelimit) 설정 실재 | 추가 wrapper 다운로드 없이 OS 서비스는 존재하지만 task 등록/credential·권한/로그 부작용 필요. 현재 task/서비스 상태는 조회하지 않음. 예약 실행 서비스이지 요청한 증거 executor API 아님 |
| W8 **Microsoft .NET System.Diagnostics.Process + 자체 Job wrapper** | [.NET Kill 계약](https://learn.microsoft.com/en-us/dotnet/api/system.diagnostics.process.kill), [redirect stdout](https://learn.microsoft.com/en-us/dotnet/api/system.diagnostics.processstartinfo.redirectstandardoutput). .NET 공개 API/런타임은 실재. 자체 wrapper의 배포/버전·보증은 없음 | framework/runtime 지원 OS는 사용할 정확 배포를 고른 뒤 검토. .NET 설치 여부 미확인. native Job P/Invoke와 생성·할당 수명 문제를 새로 검증해야 함 |
| W9 **Experimental_CreateProcessInSandbox / Experimental_CreateProcessAsUserInSandbox** / Microsoft | [공식 API 문서](https://learn.microsoft.com/en-us/windows/win32/secauthz/createprocessinsandbox): experimental, Windows11, `processmodel.dll`, 공개 header 없음/GetProcAddress, SandboxSpec0.1.0.2026-06-01 갱신 표시 | API 실재 문서는 확인했지만 안정 SDK 배포·정확 최소 build·현재 장비 export 존재는 **확인 불가**. 새로운 FlatBuffer/ABI/환경 호환·보안 검토 필요. preview를 production 신뢰 근거로 자동 채택 불가 |

WinSW v3와 stable2.x, Shawl master 문서와1.9.0 binary, Sandboxie 다운로드 목록과 release 채널은 구별했다. WinSW tag별 ProcessHelper 소스 URL과 일부 문서 URL 조회는 실패했다. 따라서 그 코드에서 생성→Assign 경로를 확인했다고 쓰지 않는다. BuildXL의 외부 배포 한계는 공식 설치 문서에 근거한다. 공급자 페이지의 기능 주장을 independent security audit로 부르지 않으며 binary 다운로드/해시 검증·서명 검증은 이번에 하지 않았다.

## 3. HARD 요구별 적합성 매트릭스

열은 **C=생성 전 containment**, **R=UNKNOWN/creator death/hang/OOM·handle·완전 종료 근거**, **B=현재 process/memory/CPU/time budget**, **E=bounded raw I/O·image/config/증거 binding**, **S=S5 issuer/동일 SID writer/identity**다. 부분 기능은 있어도 전체 계약의 적합 판정은 아니다. 모든 후보는 기존 G2 코드를 사용하지 않고 검토했지만, 그 독립성이 통합 안전성의 충분조건은 아니다.

| 후보 | C | R | B | E | S | 전체 판정/탈락 원인 |
|---|---|---|---|---|---|---|
| W0 Job/SCM | primitive만으로 실행 순서 미정 | last handle·소속 조건만; wrapper UNKNOWN 미해결 | Job 설정 가능, controller 밖/creation 전 불명 | 원장/stream 자체 없음 | 서비스 principal 설계 별도 | **부적합(단독 솔루션)**. 신뢰 공급자 부재 |
| W1 WinSW | exact tag의 생성 전 Job 연결 근거? | service 종료 기능≠전 boundary 회수 증명 | wrapper+Git process를 모두 세면 peak≥2.512MiB/affinity1 지원/집행 근거? | service logging은 raw cap+source lease 원장 아님 | private root issuer 없음 | **부적합(현 제약)**. wrapper를 검증된 executor로 승격 불가 |
| W2 Shawl | Job tree 기능은 문서화, 생성 경계? | kill tree 옵션만으로 UNKNOWN/마지막 handle 보증? | service wrapper+Git≥2, 제한된 stop timeout≠hard120초 | rotation/로그와 hard bounded stream 다름 | 별도 | **부적합(현 제약)**. default nonzero 재시작은 no-rerun과 충돌; 옵션 변경만으로 나머지 충족 못함 |
| W3 BuildXL | suspended Detours 시작 설명, 모든 failure boundary/Job membership은? | build sandbox 운영 경험은 있으나 요청한 native proof 미확인 | engine+child/native DLL/cache·build 비용. 전체 peak1 충족 못함 | 파일 감시 기능은 관련 있지만 global16MiB/6argv lease 계약 없음 | pip 경로 정책≠host 동일 SID writer 배제 | **부적합(현 예산/배포)**. 연구 자료 가치와 adoption 구분 |
| W4 Sandboxie | kernel sandbox 기능과 정확 start-before-containment 경계는 추가 감사 필요 | driver/service 회수·UNKNOWN 보증 자료? | 서비스/UI/driver와 child, 파일 가상화·copy overhead, 현재 cap 적합성? | 제한·로그 있어도 요청 envelope/byte cap 증명? | sandbox 안→밖 제한과 밖 writer→root 보호는 다름 | **부적합(현재 도입 범위)**. 별도 플랫폼 승인/감사 필요 |
| W5 Sandbox | guest isolation은 공식 기능 | host VM·guest/creator 종료와 evidence custody는 별도 | host VM/runtime·최소 요건과 현16MiB/peak1/512MiB의 통합 근거 없음 | guest Git/host source mapping 및 byte evidence 별도 | host mapped folder writer 수명 미해결 | **부적합(현 예산)**. VM 격리 자체는 조건부 플랫폼 후보 |
| W6 container/Hyper-V | namespace/kernel 경계 기능 | runtime/daemon/VM 사망·host handle 회수 별도 | runtime/image/layer/host graph가 추가, 현 상한내 승인 근거 없음 | guest/container source와 host 실제 checkout binding 별도 | host bind mount·동일 사용자 writer 문제 남음 | **부적합(현 예산)**. 관리자/feature/runtime 도입 승인 필요 |
| W7 Scheduler | service가 실행하지만 요구 limit의 선적용 계약? | task 종료 정책≠완전 process graph·cleanup provenance | active1/512MiB/affinity 및 common100+20 집행 증거 없음 | raw byte stream/envelope/identity 제공 안 함 | 등록/credential와 root lease 다름 | **부적합(단독 실행기)** |
| W8 .NET wrapper | Start→Assign이면 gap; 생성 시 Job 연결은 추가 native 코드 | Kill 비동기/root exit≠자손 exit. UNKNOWN은 자체 코드 책임 | managed controller+Git 비용/graph·native 한도 새 검증 필요 | raw reader 구현 가능하지만 이번에 없음 | 별도 principal/owner 필요 | **부적합(독립 신뢰 대체)**. G2 P1과 같은 종류의 선행 문제 |
| W9 experimental OS API | spec 기반 creation containment 문서 있음 | process info/return contract가 UNKNOWN/creator death 회수 전체를 명시하지 않음 | system Job 설명은 있지만 문서화 spec에서 exact active1/512MiB/affinity와 stream cap·clock 계약 입증 못함 | 새로운 identity/spec, source hash·stream/lease 원장 미제공 | AppContainer가 host 같은 SID writer의 evidence 변조를 자동 배제하지 않음 | **확인 불가/보류**. public 지원·build/API 안정성부터 필요 |

**조건부 적합성이 아닌 조건부 조사 후보**는 W9의 공식 지원 진전과 기존 운영 T1 공급자 여부 확인 정도다. W9를 호출해 feature probe하지 않는다. 어떤 row에도 actual PASS를 부여하지 않았다. 추가 manager를 Job 밖에 놓아 peak1을 충족했다고 쓰는 회계 우회는 허용하지 않는다. 이미 존재하는 서비스라도 host 추가 비용과 policy scope를 명시해야 한다.

## 4. 공급자 문서가 해결하지 않는 P1

### 4.1 생성과 마지막 handle

Job은 소속 process 관리 수단이고 breakaway·생성 방법·handle 상속/복제에 조건이 있다. KILL_ON_JOB_CLOSE는 마지막 handle 조건에 의존한다. 이 문서 계약이 특정 wrapper의 native 반환 직후/Python 기록 전 중단·persistent OOM·attribute backing 수명 전체를 보증하지 않는다. [Microsoft Job Objects](https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects)

WinSW/Shawl의 service 운영 기능과 BuildXL의 build monitoring은 **그 특정 경계에 대해 필요한 fault matrix/독립 감사 자료를 이번에 확보한 것과 다르다**. 이름난 공급자가 있다는 이유로 G2의 P1을 옮겨 해결됐다고 하지 않는다. native API 성공/FALSE/UNKNOWN, PI incomplete, creator 사망, 마지막 handle, 자손 생존, cleanup receipt 실패를 별도 evidence로 확인해야 한다.

W9는 OS가 sandbox spec으로 process를 생성하는 유의미한 primitive지만 experimental API다. processmodel.dll과 header 미공개 상태, 정확 build 미상, AppContainer/spec/default 차이 및 반환 UNKNOWN 처분이 남는다. 문서의 system Job 생성 설명만으로 controller 사망 시 모든 자원 회수·hard120초가 입증됐다고 주장하지 않는다. 이 API는 기존 CreateProcess→Assign fallback을 허용하는 근거도 아니다.

### 4.2 process/I/O·증거·S5는 독립 gate

Shawl의 CLI에는 Job tree 종료가 있지만 기본 실패 재시작과 별도 log policy도 있다. 이것을 no-rerun·bounded raw stdout/stderr·global file reservation의 대체물로 볼 수 없다. WinSW의 service logging/stop 정책도 마찬가지다. 일반 .NET redirect는 byte/RAM cap과 양쪽 stream drain·EOF·완전 graph 회수의 통합 계약이 아니다.

고정 Git argv6개를 exact image·DLL/config/environment/attributes/index·source lease와 결합해야 한다. filter/fsmonitor/submodule이 간접 child를 요구하면 active1에서 지원 불가이며 의미를 바꿔 CLEAN으로 승인하지 않는다. bounded stdout이 Git 내부 file read 상한이나 controller RAM 상한은 아니다. M1(explicit file API)/M2(Git metadata)/M3(loader/worktree 포함 전체 I/O) 중 정책 범위는 미결정이고16MiB를 측정했다고 추정하지 않는다. fresh source30초와 run normal100+cleanup20초도 별도다.

모든 후보에서 S5는 별도 P1이다. sandbox가 **실행 프로그램의 host 쓰기**를 제한해도 **host의 같은 SID 비협조 writer가 source/evidence를 바꾸는 것**을 막았다는 뜻은 아니다. 운영자 private parent·동일 SID ACL·marker만으로 agent별 독점 권한을 인증할 수 없다. 신뢰 principal/권한이 분리된 issuer와 ancestor/root object identity·열린 writer·handoff·cleanup 증거가 필요하다. guest copy의 clean과 host 원본 checkout의 clean은 동등하지 않다.

## 5. 가장 현실적인 선택지와 최소 사용자 결정

지금 추천할 실행 제품은 없다. **현실적인 기본 선택은 G2와 collector 실행을 계속 BLOCKED로 두는 것**이다. 외부 Git 조건부 허용 방향을 철회하거나 안전 요건을 낮출 필요는 없지만, 현재 존재하지 않는 신뢰 기반을 모델 코드로 대신할 수 없다.

| 분기 | 비용/장점 | 위험/필요 승인 | 권고 |
|---|---|---|---|
| A 신규 독립 executor 개발·검증 | 정확한 argv·reservation·schema를 좁힐 수 있음 | creation/UNKNOWN/last handle/서비스 보안·OOM·S5 등 별도 시스템 개발. G2와 코드가 다르다는 이유만으로 독립 검증 아님. 비용·native 감사·Windows 시험 승인 필요 | 현재 자동 착수 비권고 |
| B 실행 BLOCKED, 필요하면 pure I1/I2 계약 설계/검증만 | OS 위험 없이 owner/budget/증거의 fail-closed 조건을 정리 가능. 신규 설치 없음 | 실행 신뢰 기반은 계속 없음. pure PASS를 실제 준비 완료로 오인할 위험. 이번에는 그 구현도 미승인 | **가장 작은 기본 선택**. 추가 설계/모델이 필요한지 사용자 리뷰 후 별도 범위 결정 |
| C 별도 승인된 검증 플랫폼 도입 | VM/서비스 등 실제 공급자의 운영 경계 활용 가능 | 새 host/process/RAM/disk·identity/지원/라이선스 계획, 독립 회수 증거, 기존 cap 충족 또는 명시적 정책 재검토 필요. 현재 cap 임의 완화 금지 | 조직에 이미 검증된 플랫폼이 있을 때만 먼저 문서 확인. 설치·실행은 별도 승인 |

사용자에게 필요한 최소 결정은 **(1) 실행 차단 상태에서 pure 계약 작업만 계속할지, (2) 이미 운영 중인 검증 플랫폼의 공급자 자료를 제시하거나 새 플랫폼 평가 범위를 별도 승인할지**다. 지금 모든 후보 제품별 설치를 승인받을 필요는 없다. 신규 executor 개발은 제3의 명시적 큰 범위로 분리해야 한다. 어느 분기도 자동 선택·실행하지 않는다.

후속 acceptance는 공급자의 정확한 배포 버전/지원 Windows·FS·서명/라이선스, 생성 전 containment 및 custody/unknown failure 자료, manager를 포함한 process/RAM/CPU 회계, source/owner identity와 S5 issuer, bounded raw streams·global16MiB reservation, M1/M2/M3 정책·센서, clock/freshness·cleanup의 증거 표가 먼저다. 부족하면 계속 NO-GO다. 문서 적합성이 생겨도 실제 실행은 별도 승인·소유 자원 계획·새 run/source SHA·원시 증거 보존·첫 실패 STOP/재실행0 조건이 필요하다.

## 6. 정적 원장과 완료 상태

새 [정적 조사 원장](g2-executor-survey-dffdc2f4a1c4-static.json)은 reviewId `EXECUTOR_PRODUCT_SURVEY_DFFDC2F4A1C4`, 상태 **NO_EXISTING_SOLUTION_VERIFIED_UNDER_CURRENT_CONSTRAINTS**다. SHA256은 `27915c7e5c5a089d7d514607d9f0be03bd4e57f069e67f7495c4effb675436a1`다. source byte와 과거 원장18개·보고서4개의 hash 보존을 기록한다. 웹 근거는 URL·관측 version으로 기록하며 페이지 전체 raw를 보존한 것처럼 hash를 만들지 않는다. 본문은 출처를 요약했고 binary/웹 파일 다운로드·실행은 하지 않았다.

신규 suite/AST/합성/OS/native 실행0, 코드·TEST runner·제품·config·README 변경0이다. 보고서와 정적 원장 두 파일만 추가했다. 과거292/G1/PID2/FAIL 및 모든 기존 raw/receipt/summary 불변, PR #205 Draft·미병합, G2 entrypoint/owner/native adapter BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고 유지다. UNKNOWN native 반환·creator death/hang/persistent OOM/Attribute List backing·Job handle 미회수 P1은 미해결이며 실제 실행/ready/merge/issue close/후속 구현 없이 리뷰를 기다린다.
