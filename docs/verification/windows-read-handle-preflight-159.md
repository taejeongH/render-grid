# C1 Windows read handle: 최초 BLOCKED와 승인된 Temurin 한정 실측

아래 최초 run의 BLOCKED 기록은 그대로 보존한다. 그 뒤 사용자가 Temurin21.0.11+10-LTS를 명시 승인하여 수행한 **단일 후속 실측 결과는 이 문서 끝의 ‘Temurin 후속 실측’ 절**에 별도로 추가했다. 최초 결과를 PASS로 재분류하지 않는다.

## 결론

**공유 제한 handle의 실제 보호 suite는 실행하지 않았다.** 사전 확인에서 선택된 Java는 Microsoft JDK21이 아니라 **Eclipse Adoptium Temurin 21.0.11+10-LTS**였다. 사용자가 지정한 정확한 배포판에서 검증한다는 전제를 충족하지 못해 `BLOCKED`로 종료했다. Temurin이 NOSHARE 옵션을 지원하지 않는다는 판정도, Temurin에서 보호가 실패했다는 결과도 아니다. 해당 기능은 **NOT_TESTED**다.

기준 main은 PR [#196](https://github.com/taejeongH/render-grid/pull/196) 병합 `5fa5ea067fb9228aa6578fabec7d3e8f7e86c44b`다. 제품은 A의 전체 SHA 검증을 유지하고 B 비권고/S_proven=0, C 제품 적용 HOLD를 유지한다. 제품 src/DB/API/config/Gradle 의존성 변경0이며 새 snapshot/JNA/검증 감축을 만들지 않았다. 실험 환경을 맞추려고 JDK를 설치하거나 PATH/OS 설정을 변경하지 않았다.

## 실제 확인한 환경과 미확인 범위

| 항목 | 읽기 전용 관측 | 의미 |
|---|---|---|
| OS | Microsoft Windows 11 Home,10.0.26300/build26300 | 호스트 메타데이터다. Windows 파일 동작 TEST가 아니다. |
| 실행 루트 FS | NTFS | read-only volume 정보이며 링크/권한 실험은 하지 않았다. |
| PATH Java | `openjdk 21.0.11`, Temurin21.0.11+10-LTS | `java -version` 메타데이터 조회와 선택된 JDK의 release를 대조했다. Microsoft라고 표기하지 않는다. |
| release vendor | `IMPLEMENTOR=Eclipse Adoptium`, x86_64 | 선택된 home의 명시 정보다. |
| Microsoft JDK21 | 확인한 기본 설치 위치, 사용자 JDK/toolchain 목록, 관련 설치 등록정보에서 식별하지 못함 | 머신 전체 부재를 증명한 exhaustive scan은 아니다. 특정 Microsoft home을 확인하지 못한 상태다. |
| runtime provider | null / NOT_PROBED | OpenJDK 소스로 예상되는 provider를 런타임 관측값으로 채우지 않았다. |
| NOSHARE_WRITE / NOSHARE_DELETE | NOT_TESTED / NOT_TESTED | 옵션 지원 여부 probe도 지정 런타임 게이트 뒤로 미뤘다. UNSUPPORTED라고 오기하지 않는다. |
| 여유 RAM / 디스크 |42,866,061,312B /462,591,238,144B | 사전검사 시 관측값. suite 최고 RSS나512MiB 준수 실측이 아니다. |
| 기존 자원 | 실행 중 Docker container0. 읽기 전용 목록에서 비소유 Java 관측 | 기존 Java가 조사 사이 종료/변경될 수 있다. 이를 죽이거나 소유를 추정하지 않았다. 이전 worktree/컨테이너/원본은 수정하지 않았다. |

현재 옵션의 공식 근거와 표준 FileLock의 한계는 [#196 감사](immutable-source-feasibility-159.md)의 고정 OpenJDK21 tag 및 Java/Windows 공식 링크에 있다. 그 근거가 로컬 동작 검증을 대신하지 않는다. 현재 텍스트의 **Microsoft Windows**와 요구한 **Microsoft JDK vendor**는 서로 다른 항목이다.

## 수행 순서와 실행 원장

1. 원격 main과 #196 MERGED, 이전 소유 worktree clean, 다른 담당 agent 비실행을 확인했다. 루트 stale main/untracked 연구자료는 전환/정리하지 않았다. 새 `codex/test-159-windows-read-handle` worktree를 생성했다.
2. 제한된 설치 위치와 등록정보를 읽고 선택된 Java의 version/release를 확인했다. 관리자 ACL 조작/파일 writer 실험/feature probe는 하지 않았다. 최초 sandbox의 CIM·네트워크 접근 제한은 읽기 전용 조회 승인 후 확인했으며 OS 보호 오류를 우회한 실험이 아니다.
3. TEST-only [사전검사 도구](../../scripts/preflight_windows_read_handle.py)를 추가했다. Python AST 구문 확인만 통과했고 테스트 suite를 실행한 것으로 세지 않았다. 제품 코드나 기존 Windows Job 도구는 수정하지 않았다.
4. clean source **`994dfbc007c60c08a766c753bfb77a0dd9b05ae9`**에서 도구를 **1회 실행**했다. 도구 SHA256은 `fe01e72e1c897e289dac57e3589d7142860442b8bf40f6f98f4b28db163b84bc`다. 도구는 JDK release/OS/FS/가용량만 읽고 자기 UUID 디렉터리에 메타데이터를 기록했다. suite를 내장하거나 `--java-home`을 지정하면 자동으로 실험을 시작하는 도구가 아니다.
5. run **`1450c5efe3bf4cd09b6c5c15047fbe8f`**는 `BLOCKED / SELECTED_JDK_IS_NOT_MICROSOFT_21`로 정상 중단했다. 새 fixture/helper/실험 JVM/Windows Job/네트워크 서비스는0개다. 후속 suite/다른 JDK로 재시도0이다.

[sanitized evidence JSON](windows-read-handle-preflight-159-evidence.json)은 개인 경로/stack/credential 없이 원시 사전검사 JSON과 동일한 bytes를 보존한다. SHA256은 **`5eb81389ece76a8185d9853c0e7b5a784eacaac1196d796235cb72044e5296a2`**다. 예상 밖 TEST FAIL 원장은 발생하지 않았다. 이것은 보호 테스트 PASS가 아니라 지정 런타임 불일치 원장이다. 도구에 기록된0.047초는 root 생성부터 환경 계측/JSON 조립 직전까지의 사전검사 부분 시간이며 전체 shell/JDK 확인 시간이나 성능값이 아니다. 최종 문서 HEAD는 실행 소스와 달라도 그 뒤 변경은 보고서/JSON/README뿐이다.

## matrix 판정: 요청한 보호 동작은 전부 미실행

| 요청 사례 | 현재 상태 | 다음에 필요한 정확한 관측 |
|---|---|---|
| 보호 획득 전 열린 writer | NOT_TESTED | 별도 소유 helper의 writer READY→보호 open 결과. 예상 거부도 정상 관측이며 충돌을 해제해 통과시키지 않음 |
| 보호 획득 후 새 write handle | NOT_TESTED | 성공한 보호 handle 유지→helper write 요청→예외 종류/변경 여부→같은 handle byte/hash |
| rename/delete/atomic path replace | NOT_TESTED | 자기 path에서 요청별 허용/거부와 old handle byte, Path 재open의 다른 object 여부를 분리 |
| writable mapping+원래 writer 유지 | NOT_TESTED | helper READY/매핑 수명/공유 제한 획득과 변경 여부 |
| writer close 뒤 mapping만 유지 | NOT_TESTED | writer close ACK와 mapping 생존을 구분. 이 gate 미확정인 현재 **제품 C1 HOLD** |
| hardlink를 통한 in-place write | NOT_TESTED | 자기 volume/file/link만. 미지원은 SKIP. 관리자 권한/우회 요청 금지 |
| positional range+동시 write | NOT_TESTED | 같은 handle의 offset cursor별 실제 bytes, writer 요청과 결정적 handshake, stream close/parent 수명 |
| handle close 뒤 접근/token 폐기 | NOT_TESTED | closed channel 거부와 신규 process token 무효화. 같은 path metadata를 증거로 승계하지 않음 |
| 작은 파일과 기존 A verify 비교 | NOT_TESTED | 기존 ResultJournal 검증 유지. size/mtime 복원/같은size 변조를 새 성공으로 숨기지 않음 |
| symlink/reparse/상위 경로 교체 | SKIP | 이번에는 권한/소유권을 확인한 실험 root가 없어 미실행. 지원을 가정하지 않음 |
| receipt/crash/restart/실제 Worker | NOT_TESTED | 이번 범위에서 실행하지 않음. 기존 #193~#196 결과를 새 PASS에 합산하지 않음 |

**PASS(expect rejection)=0, FAIL(expect corruption)=0, focused suite 실행0.** 어느 사례에서든 보호 후 writer가 성공한다면 불리한 데이터를 제거하지 않고 NO-GO로 남기며, 보호를 전제로 한 다음 실험은 STOP해야 한다. 이번에는 실제 거부/변조 어느 쪽도 관측하지 않았다. 따라서 “모든 writer 차단”, “같은 handle은 snapshot”, “기존 전체 hash 제거 가능”이라는 결론은 낼 수 없다.

## 자원 예산과 회수

사전 합의 예산은 host 추가16MiB, payload 논리 read16MiB, 각TEST/helper heap128MiB, 소유 Windows Job process tree512MiB/CPU1, 전체120초/handshake5초다. 이것은 **실행할 경우의 hard gate**이며 이번에 Job 적용/상한 검증이 PASS했다고 표기하지 않는다. 빌드 툴은 별도 범위다. Gradle/javac/Java suite/helper를 기동하지 않았으므로 빌드 overhead나 Job peak를 측정한 값도 없다. AST 확인과 Python 사전검사만 사용했다. 읽기 전용 `java -version` 확인은 실험 JVM/빌드/보호 suite와 별개다.

새 fixture0/실험payload read0/실험프로세스0/서비스0/credential0이다. 자기 UUID의 marker와 사전검사 JSON만 원장으로 보존한다. 해당 두 파일 합계는 **1,559B**다. handle/helper 종료·임시fixture 삭제 실증은 자원이 만들어지지 않아 NOT_APPLICABLE이며, 이를 실행된 cleanup PASS로 부풀리지 않는다. 개인 경로·stack 원문과 signed URL은 공개하지 않는다. 기존 #193~#196 evidence를 읽어 SHA를 대조했으며 수정하지 않았다.

## 다음 결정: 환경 선택 전 재실행하지 않음

다음 좁은 선택지는 둘이다. 확인된 Microsoft JDK21 home을 제공·승인한 뒤 그 vendor/patch/provider에서 작은 suite를 구현·실행하거나, **별도 승인으로 Temurin21.0.11+10/NTFS를 연구 대상으로 명시적으로 선택**한다. 어느 경우에도 이 PR의 BLOCKED를 PASS로 바꾸지 않고 새 run/evidence를 추가해야 한다. 이번에는 설치·전환·실험 범위 변경을 진행하지 않는다.

런타임을 확인한 뒤에만 기존 [#196 matrix와 Go/No-Go](immutable-source-feasibility-159.md)를 적용한다. TEST-only Java source+helper와 Python Job launcher가 필요하며, 앞서 읽은 기존 WindowsScope의3GiB 기본값을 그대로 재사용하면 안 된다. 첫 spawn 이전512MiB/CPU1을 실제 설정하고 child membership/PID+start를 확인해야 한다. 부분 실패/메모리매핑 미확정/권한 부족/상한 초과에서 STOP하며 새 원장 없이 재실행하지 않는다. 플랫폼 실험을 몇 건 통과하더라도 관리 Worker의 승인된 작은 위협 모델에 대한 근거일 뿐이다. 관리자/커널/외부 공격자/다른OS/네트워크FS까지의 불변 보증이 아니다.

원본 검증 횟수, receipt/save 동작, SHA/checksum 신뢰, 서버 fencing/Lease/round/cancel, HTTP_DISK/PULL/S3 TEST OFF, exact version pin, GC/권한·버전 보존 BLOCKED는 그대로다. #157/#159 OPEN과 새 Draft 하나만 유지하며 ready/merge/이슈 종료/다음 자동 착수 없이 리뷰를 기다린다.

### 보존 근거 SHA256

- #193 followup evidence: `09fc7290845b990d5fa5c72828bdcd4132683bae4315892456cd14a4a8291007`
- #194 안전 설계: `8e669ec100b27bea6110255b1dbd983ab9d9944f8c753be5bf689e9732ab50e5`
- #195 evidence: `7295f3230495d0870d2270fad465ab06a6c19f80e873bb4824cf1ef306458fa2`
- #196 감사: `c43879db9e5bdaa1b6f1e3f2d958c0007d3c072a960496a20fb29cd23d7e7973`

재현 명령은 다음과 같다. 기존 root 재사용은 거부하며 현재 도구는 보호 suite를 기동하지 않는다.

```powershell
python scripts/preflight_windows_read_handle.py --parent <새소유절대부모경로> --run-id <새UUIDhex> --java-home <확인할JDKhome>
```

## Temurin 후속 실측 — 새 승인, 새 원장

### 범위와 결론

사용자는 최초 Microsoft vendor 불일치 후 **Windows11 NTFS + Eclipse Adoptium Temurin21.0.11+10-LTS/x86_64**를 별도로 승인했다. 같은 #197 브랜치에서 [TEST actor](../../scripts/c1/ReadHandleActor.java), [소유 Job 실행기](../../scripts/test_windows_read_handle.py)를 추가하고 사전검사의 vendor 하드코딩을 명시적 CLI 기대값으로 바꿨다. 자동 PATH fallback, JDK 설치/변경, JNA, 제품 의존성 변경은 없다.

**feature probe1회 성공, focused suite1회에서10case가 기대한 결과를 보였고1case는 NOT_TESTED다. 판정은 PASS_NARROW_ONLY이며 제품 C1 채택은 계속 HOLD다.** 이번에 보호가 성립한 것은 아래 자기3B 파일의 특정 요청 순서뿐이다. 기존 writer/mapping이 남은 세 경우에는 보호 open 자체가 거부됐으므로, 그 경우에 “보호를 획득하고 내용을 고정했다”거나 “mapping의 write를 막았다”고 주장할 수 없다. 보호 성공 뒤 내용 변경 반례는 이번에 관측되지 않았다.

### 실행 소스와 런타임 결합

- clean 실행 source: **`146784477b3da040d43557e046bbab86fa7ec21e`**. runId **`8c42fad002d7444fac045ac99880b1c1`**. 실행 뒤 코드는 수정하지 않고 보고서/JSON/README만 추가했다.
- 새 [원시와 동일한 sanitized evidence](windows-read-handle-temurin-159-evidence.json)의 SHA256: **`11a03709715b34057644dd56f286beee63c28b31342f9b96fbc0ac0ec774b342`**. 최초 BLOCKED JSON/SHA `5eb81389…`는 불변이다.
- release vendor `Eclipse Adoptium`, Java21.0.11/runtime21.0.11+10-LTS, x86_64를 CLI 기대값과 대조했다. 정확한 home의 java.exe/javac.exe를 절대경로로 기동했고 image/PID/creation time을 확인했다. Java의 실제 java.home 일치, java.vendor/runtime.version, os.arch=amd64를 다시 대조했다. Microsoft 결과로 표시하지 않는다.
- 실제 provider **`sun.nio.fs.WindowsFileSystemProvider`**, FS **NTFS**, Windows build26300이다. `READ+NOSHARE_WRITE+NOSHARE_DELETE` open 성공을 별도 feature gate로 확인했다. Java SE 표준 FileLock이나 native/JNA wrapper로 대체하지 않았다.
- javac1회 exit0. 확장 옵션에 대한 `internal proprietary API` 경고3개는 원문 private log에 보존했다. warning을 API 안정성 보장으로 무시하지 않는다. 컴파일 실패나 suite 재실행은0이다.

### 실제 matrix와 byte 관측

| 사례 | 실제 관측 | 판정/해석 |
|---|---|---|
| 이미 열린 writer | 별도 writer JVM이 READ/WRITE channel을 연 뒤 guard의 PROTECT가 FileSystemException | **PASS_EXPECT_REJECTION**, 보호 미획득. writer 소급 취소나 immutable 성공이 아님 |
| 보호 후 새 writer | 별도 JVM의 open+3B write 시퀀스가 FileSystemException. guard의 동일 channel에서010203 유지 | **PASS_EXPECT_REJECTION**. 응답은 open/write 전체 시퀀스의 거부이며 어느 syscall에서 실패했는지 분리 계측하지 않았음 |
| rename | 보호 중 별도 JVM의 move 요청 FileSystemException. 같은 channel 및 Path 재open에서010203 | **PASS_EXPECT_REJECTION** |
| delete | 자기3B 파일 delete 요청 FileSystemException, 같은 channel/Path byte 유지 | **PASS_EXPECT_REJECTION**. 저장소 객체/version DELETE 요청이 아님 |
| atomic replace | 자기 replacement 파일의 ATOMIC_MOVE/REPLACE_EXISTING이 AccessDeniedException. 같은 channel/Path byte 유지 | **PASS_EXPECT_REJECTION**. 경로 교체 성공 후 서로 다른 object를 읽는 branch는 NOT_TESTED |
| positional range | 동일 guard generation2에서 offset0/1B=01→다른 JVM write 요청 거부→offset1/2B=0203 | **PASS**. 보호 handle 수명 중 범위 사이에 handshake로 writer를 끼웠음. OS read syscall 내부의 동시 쓰기 시점까지 입증한 것은 아님 |
| close/token | CLOSE 응답 tokenValid=false(소유 raw seq13), 이어 READ는 ClosedChannelException. close 뒤 별도 writer 성공, Path bytes090909 | **PASS**, 보호 수명 종료 후 변경 가능. token은 TEST 모델이며 제품 검증 cache를 구현한 것이 아님 |
| hardlink in-place write | 자기 link와 원본 Files.isSameFile=true 확인 뒤 원본 보호. alias write 요청 FileSystemException, 같은 handle010203 | **PASS_EXPECT_REJECTION**, 이 로컬 alias 요청1건만의 결과 |
| writable mapping+writer channel 유지 | helper가 실제 READ_WRITE MappedByteBuffer를 보유한 상태에서 guard PROTECT 거부 | **PASS_EXPECT_REJECTION**, 보호 미획득. mapping 쓰기 차단 검증이 아님 |
| writer channel close+mapping만 유지 | 새 helper가 mapping을 강하게 참조하고 writerChannelOpen=false를 보고. guard PROTECT FileSystemException | **PASS_EXPECT_REJECTION**, 보호 미획득. mapping만 남았다고 성공을 추정하지 않음. 이 branch에서는 MAP_WRITE를 호출하지 않았음 |
| symlink/reparse/상위 경로 교체 | 지원/소유권 미확인 범위라 실행하지 않음 | **NOT_TESTED**, 보장 확장 금지 |

합계는 **기대 거부8 + 범위/close2 =10**, FAIL0, NO-GO0, NOT_TESTED1이다. mapping의 수정 성공/실패, 기존 A `ResultJournal.verify`와의 대조, 같은size+mtime 복원, raw read 도중 변경, OS crash/restart, torn receipt, 실제 Worker/전송 통합은 이번에 실행하지 않았다. 기존 #195 테스트 PASS를 더하지 않는다.

최초 내용은 hex010203, SHA256 **`039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81`**다. close 이후 변경된090909의 SHA는 `e740a6faf2db65f5853148d75d9a335d7c4b94ab106fe5f237bc34fdcfc74584`다. range별 SHA와 반환 bytes는 JSON에 있다. `handleGeneration`은 actor 안에서 같은 FileChannel을 식별하는 TEST 순서값이지 OS의 영구 file ID가 아니다. Path BasicFileAttributes.fileKey는 실제 null이어서 **NO_SENSOR**로 남겼다. 메타데이터 동일성이나 handle 번호만으로 byte 불변을 증명하지 않는다.

### handshake, 자원과 회수 실증

Python이 고유 파일 명령→Java가 응답 JSON을 atomic 게시하는 양방향 handshake로 순서를 고정했다. 각 대기는5초다. 모든 actor는 Job membership 확인 후 permit을 받고 fixture 명령을 수행했다. PID와 Windows creationFileTime, Java startEpochMillis를 대조했다. guard23316, writer5164, mapping-only34188은 순차 총3개 actor이며 동시 최대2개다. 컴파일러26864도 같은 소유 Job에 있었고 actor보다 먼저 종료했다. 이 PID들은 사후 조회에서도 남아 있지 않았다.

Job512MiB, CPU affinity1개, active process 최대2를 **첫 spawn 전에 설정·재조회**했다. 기존 WindowsScope의3GiB 기본값을 실험 전에512MiB로 내렸으며 제품 도구는 수정하지 않았다. javac heap128MiB, actor 각64MiB다. Gradle은 실행하지 않았다. 이번 빌드 비용은 같은 Job의 최고값에 포함되지만 Python 제어 프로세스와 이전의 비소유 Java는 그 수치에 포함되지 않는다. Python 메모리 peak는 NO_SENSOR다.

| 측정/한도 | 실제 값 | 의미 |
|---|---:|---|
| 실행 시간 |2.859초 /120초|compile+feature+suite부터 finally 진입까지. 전체 shell/preflight 시간과 다름 |
| Job peak commit |90,828,800B /536,870,912B|빌드 및 actor의 Windows Job 계측. RSS와 구분 |
| sampled Job RSS peak |107,667,456B|20ms compile/10ms handshake polling에 의한 표본. 순간 최고 RSS 완전 포착 보장 아님 |
| payload read |42B /16MiB|TEST channel의 실제 read 반환을 계수. metadata/code/JSON/cache/물리 디스크량은 아님 |
| fixture |각3B, 생성 entry8개|hardlink는 별도 물리 복사가 아니라 디렉터리 entry임.64KiB/13MiB 입력은 사용하지 않음 |
| 원장/로그/classes 등 최종 보존 |29,231B|종료 후 실사. raw JSON의 hostBytesAtEnd29203은 마지막 evidence 갱신 직전 값으로28B 차이가 있음. peak 파일량 센서는 별도 없음 |

guard/writer/mapping-only 모두 EXIT handshake 뒤 exit0, compiler exit0, Job close 성공, 소유 프로세스 종료 확인 true다. 원래 생성한 fixture와 alias의8개 `.bin` entry를 소유 marker 확인 뒤 제거했고 잔여 `.bin`은0이다. 로그/원장/명령·응답/컴파일classes는 재현 근거로 자기 UUID root에 보존했다. 강제 kill을 정상 EXIT로 오기한 사례는 없다. 비소유 Java와 기존 containers/worktree/원본에는 변경0이다.

원시 실행 원장 SHA는 `3ba30327993527b0808ecf2351175373c611bc44e704f2dca134abfaec11b957`, private compile log SHA는 `9590ab2d4210014956958944e45966f5c20cd8a23c49ee91554057575572ff15`다. compile log의 개인 절대경로/원문은 공개하지 않는다. 새 evidence에는 credential/서명URL/개인 경로/stack이 없다. 예기치 못한 FAIL은 발생하지 않았고 자동 반복0이다.

### 남은 gate와 제품 판단

이번 결과는 **선택한 Temurin/NTFS의 작은 일반 파일 요청에서 공유 제한을 획득하거나 안전하게 획득을 거부했다는 근거**다. 모든 writer·메모리 매핑·권한 변경·관리자/커널·다른OS/FS까지 차단하는 절대 immutable 보장은 아니다. 기존 mapping이 있을 때 보호 미획득을 인식하고 보존해야 하며, 원래 code의 Path 재open을 같은 handle byte identity로 연결하는 설계도 아직 미구현이다. parser/hash/range/publisher 수명, current auth/fencing, 재시작 token 무효화, HELD/ACK/정리의 동등성 검증은 별도다.

**제품 C1 적용 HOLD, A 유지, B 비권고/S_proven0**를 유지한다. 제품 SHA 횟수 변경·receipt shortcut·snapshot·runtime 의존성 추가는0이다. 서버/DB/S3/Blender/WorkerApplication/네트워크 서비스/GC/remote Delete/Abort/권한 변경도0이다. 다음 단계는 이 PR 리뷰 뒤 별도 결정이며 자동 진행하지 않는다.

재현은 실행 source1467844에서 아래 명령1회다. 이번 승인에 따른 실제 실행은 이미 종료했으며 추가 실행 허가로 읽지 않는다.

```powershell
python -B scripts/test_windows_read_handle.py --parent <새소유절대부모경로> --run-id <새UUIDhex> --java-home <확인된Temurin21.0.11+10home> --expected-vendor "Eclipse Adoptium" --expected-runtime-version "21.0.11+10-LTS"
```

현재 standalone preflight에도 `--expected-vendor`/`--expected-runtime-version`을 명시해야 한다. 최초 source994dfbc의 인자 없는 vendor 하드코딩 기록은 역사이며, 새 도구는 그 하드코딩을 유지하지 않는다. 실제 runtime 결합은 standalone release 읽기만으로 PASS시키지 않고 위 actor READY 대조에서 수행한다.

## 실측 이후 보완: 실패 종료 코드와 정리 순서

리뷰에서 `test_windows_read_handle.py`가 예외를 evidence의 FAIL로만 저장한 뒤 shell exit0으로 끝날 수 있음을 확인했다. 이번 보완은 **위 C1 실제 run 이후의 코드 변경**이다. 기존 run `8c42fad002d7444fac045ac99880b1c1`의10 expected+1 NOT_TESTED/2.859초/Job peak를 새 실행 결과로 취급하지 않는다. 기존 두 evidence JSON과 raw SHA는 불변이다. 수정된 실행기로 **Windows 보호 suite를 다시 실행하지 않았다.**

### 명시한 종료 계약

| 최종 전체 상태 | CLI exit code | 의미 |
|---|---:|---|
| PASS_NARROW_ONLY |0|전체 정리/최종 evidence 기록도 성공한 좁은 완료만 성공 |
| FAIL |1|예상 밖 실행 오류, 중단, 정리/기록/요약 출력 실패, 정의하지 않은 상태 |
| NO_GO |2|안전 반례로 중단 |
| HOLD |3|보류 |
| BLOCKED |4|선행 gate 미충족 |
| UNSUPPORTED |5|지원하지 않는 기능 |
| NOT_RUN |6|전체 실행 미완료 |

개별 case의 `PASS_EXPECT_REJECTION`은 그대로다. 예상된 writer 거부를 전체 FAIL로 바꾸지 않는다. 정리 전에 결정된 전체 결과는 새 `executionStatus`에 남기며, 정리 오류가 생기면 최종 `status`만 FAIL로 바꿔 원인을 구분한다. KeyboardInterrupt/SystemExit도 성공으로 삼키지 않고 FAIL/1로 처리한다. CLI 인자/초기 preflight 오류처럼 실행 원장을 만들기 전의 예외도 타입만 요약하여1로 끝낸다.

정리 순서는 최종 자원 확인→소유 Job close→각 로그 close→소유 프로세스 종료 확인→소유 fixture 정리→마지막 관측이다. 각 단계가 실패해도 후속 단계를 시도한다. 프로세스 미종료/소유 marker 불일치/fixture 제거 실패도 성공으로 두지 않는다. 모든 정리 시도 뒤 최종 status/exitCode를 포함한 evidence를 임시파일에서 원자 교체하고, 해당 bytes의 SHA와 동일 status/exitCode를 summary에 출력한다. 그 뒤 반환된 코드를 `raise SystemExit(cli())`에 적용한다. 기존 제품의 저널 정책을 변경한 것이 아니라 TEST 실행기의 결과 저장이다.

예외 원문/traceback은 생성된 자기 run의 `controller-private.log`에만 보존한다. 공개 JSON에는 phase와 예외 타입만 기록한다. 최종 evidence를 쓸 수 없으면 nonzero/FAIL, `finalEvidenceWritten=false`, `rawSha256=null`로 요약해 이전 부분 원장을 최종 근거로 승인하지 않는다. 파일시스템 자체가 쓰기를 거부하면 그 파일에 FAIL을 저장할 수 없다는 한계도 숨기지 않는다. summary 출력이 실패하면 nonzero로 끝내고 FAIL 원장 갱신을 시도한다. 이것은 결과 기록 처리이며 C1 시험 재실행이 아니다.

### 이번에 실제로 검증한 것

실행 소스는 **`2ab783dcf833c9162ab81a8edb160d0f1d27c533`**이고, unit runId는 **`08b7b4b2dd9b4920896a4c213a3a27f5`**다. 새 [Python 단위](../../scripts/test_windows_read_handle_exit.py)만 **1회/9 PASS/0 FAIL,0.099초**, unittest command exit0이다. 원시 unit log SHA256은 `d4cf03bf2b1e64f557af88f60bd0a26ca698c8ce61b07e750c9cbc8f87544d05`다. runner SHA는 `1fb5ddfbae2b5d7a07bf916c4cf2e7a245db657dd9c32f728354feb1c805b9da`, test SHA는 `fbd37e3460f222faa23282c55d68358df0fade11ac0d123a63f71fea1d9b5266`다. 이후는 문서만 추가한다.

- 전체7상태의 exit mapping과 저장 JSON/summary status·exitCode·SHA 일치
- 정리→evidence→summary→return 순서
- 정리 실패가 PASS를 FAIL로 바꾸고 뒤 정리도 시도함
- KeyboardInterrupt/SystemExit(0)를 성공으로 취급하지 않음
- final evidence 실패 시 기존 부분 원장에 최종 SHA를 부여하지 않음
- 출력 실패 시 nonzero 및 가능한 FAIL 기록
- unknown status와 초기 preflight 예외의 nonzero/개인 원문 비노출
- 스크립트 진입점이 CLI 반환값을 SystemExit에 전달하는 AST 구조

검증은 자기 Python TemporaryDirectory의 작은 JSON/private log와 mock callback만 사용했다. Java/컴파일러/NOSHARE/Windows Job/서비스/DB/S3/실제 file sharing 실험은0이다. 임시파일은 unittest cleanup에 맡겼으며 자기 unit log와 실행 전 SHA 원장만 별도 보존했다. Python AST 구문/문서 링크/diff 정적 확인도 수행했다. 실제 OS 강제중단, Job close 실패, 실제 디스크 write/rename 장애, process exit code의 별도 subprocess 관측은 **NOT_TESTED**다. 테스트는 반환 코드와 SystemExit AST를 검증하며 OS 보호 suite의 종료를 새로 실측한 것이 아니다.

```powershell
python -B -m unittest discover -s scripts -p test_windows_read_handle_exit.py -v -f
```

이번 보완은 실행기/소규모 단위/이 문서뿐이다. 제품 A/B/C 판단, SHA 횟수, Worker/Server/DB/API/설정/의존성과 원래 보호 실측은 변경하지 않는다. #197 Draft와 #157/#159 OPEN을 유지하고 추가 보호 시험/ready/merge/후속 착수 없이 리뷰를 기다린다.
