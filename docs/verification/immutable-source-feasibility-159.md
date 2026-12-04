# C안: 검증된 원본 handle·snapshot의 플랫폼 실현 가능성

## 결론과 이번 작업의 경계

기준 main은 PR [#195](https://github.com/taejeongH/render-grid/pull/195) 병합 `a47a6aee2a4d798674adf2398ff3b74c1d04a18e`다. **현재 제품은 A(기존 전체 SHA 검증)를 유지한다. B의 제품 적용 비권고와 S_proven=0도 유지한다. C의 제품 적용은 HOLD다.** 다음 하나의 TEST-only PR 후보로는 **C1의 복사 없는 단일 read handle과 Windows 공유 제한**을 먼저 좁게 조사하는 것을 권고한다. 이 권고는 제품 검증 감축이나 실험 실행 승인이 아니다.

핵심 질문은 “이미 해시를 계산했는가”가 아니라 **그 해시를 계산한 byte열이 모든 part를 읽는 동안 바뀌지 않는가**다. 같은 경로·size·mtime·fileKey, read-only 속성, content-addressed 이름만으로는 이 질문에 답할 수 없다. 현재 full SHA도 검사 사이 변조와 복원(ABA), 검사 후 사용까지의 시간차(TOCTOU)를 완전히 제거하지 않는다. C가 그 한계를 해결했다고 가정하지 않는다.

이번 산출물은 이 문서와 README 링크뿐이다. **제품/도구/테스트/DB/API/config/검증 정책 변경0, 새 테스트0, 실험0, 서비스 기동0**이다. OS 파일 공유·권한·링크 동작은 실행하지 않았다. 공식 문서의 계약, 공개 구현의 단서, 현재 제품 코드, 향후 검증 가설을 구분한다. 모든 플랫폼 동작의 로컬 판정은 **UNVERIFIED**다.

선행 근거:

- [#193 후속 측정](multipart-journal-hash-cost-followup-159.md): 자기 소유 13,685,571B 실제 Cycles EXR의 로컬 TEST에서 READY1+verify19=20F=273,711,420B, receipt save11/write10. JFR FileRead duration 합155.488ms와 inclusive verify 합567.027ms는 다른 범위다. WorkerApplication E2E 또는 비계측 순수 hash 비용이 아니다.
- [#194 안전 설계](repeated-sha-safety-design-159.md): fresh transfer→SERVER_VERIFIED의 source-derived verify는2n+7이며, 관측용 probe의2n+13 verify와 다르다.
- [#195 B 반례](receipt-view-equivalence-159.md): 일시적 변조를 복원한 경우 A는 조회 시 거부하지만 B는 행동 직전 검증을 통과할 수 있었다. 5개 테스트 PASS는 B 동등성 PASS가 아니다. C도 기존 실패 검출 시점을 바꿀 수 있어 별도 증명이 필요하다.
- [#192 capacity gate](transfer-256mib-capacity-gate-159.md): 256MiB 생성/전송 BLOCKED 유지. host2GiB와 S3 tmpfs1536MiB 등의 대안은 미승인이다.

## 현재 원본 byte의 실제 수명

아래 경로는 위 main을 읽은 근거이며 새 실행 trace가 아니다. “렌더 후 파일 rename으로 불변 게시한다”는 전제는 현재 코드와 맞지 않는다.

| 경계와 실제 source | 관측 가능한 동작 | 불변성이 성립하지 않는 이유 |
|---|---|---|
| [render.py](../../worker/src/main/resources/render/render.py) `render` | `scene.render.filepath`를 output/result로 정하고 `bpy.ops.render.render(write_still=True)` 호출 | 제품의 별도 result.exr snapshot 복사·atomic publish 단계는 없다. Blender 내부 write/close 구현을 이번에 검증한 것도 아니다. |
| [BlenderExecution](../../worker/src/main/java/io/rendergrid/worker/BlenderExecution.java) `run` | `process.waitFor`, 종료/진단 처리 후 성공 시 `journal.ready` 호출. 실패·중단은 기존 물리 종료 프로토콜 사용 | Blender 프로세스 종료는 그 프로세스의 handle 수명과 관련된 사실이다. 다른 프로세스의 열린 writer/매핑이나 이후 외부 쓰기를 배제하지 않는다. |
| [ResultJournal.ready L98](../../worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L98) | 결과 경로의 size와 whole SHA를 읽어 PENDING submission.json 게시 | 원본 파일 자체를 봉인하지 않는다. JSON의 force/rename은 EXR 불변성이나 EXR 데이터 fsync 증명이 아니다. |
| [outputFile L187 / verify L157 / hash L235](../../worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L157) | 링크 검사, 현재 size, 새 InputStream의 전체 SHA 대조 | 경로 검사와 open은 분리돼 있다. 상위 경로 교체·hardlink·동시 in-place write를 항상 차단하는 열린 handle은 없다. |
| [MultipartReceipt.prepare L49](../../worker/src/main/java/io/rendergrid/worker/MultipartReceipt.java#L49) | 새 FileChannel 하나로 offset/size/part SHA 목록 계산. whole claim은 entry에서 가져옴 | 이 handle은 prepare 후 닫힌다. whole hash부터 part 송신까지 같은 file object가 유지된다는 증명이 아니다. |
| [MultipartSubmission.transfer](../../worker/src/main/java/io/rendergrid/worker/MultipartSubmission.java) | 초기 검증/형식검사, prepare/save, part 전 verify, 성공 ETag save, Complete 전후 save | part 전/후 검증은 서로 다른 시점이다. 제거 가능한 동일 시점 중복이라고 볼 수 없다. |
| [WorkerApiClient.partStream L308](../../worker/src/main/java/io/rendergrid/worker/WorkerApiClient.java#L308) | part마다 size 확인 후 경로를 재open하고 offset을 건너뛰어 size만 공급 | prepare의 handle과 다르다. skip은 범위 이전 payload를 송신한다는 뜻도 물리 read 증거도 아니다. 현재 streaming이며 전체 part/file heap 적재는 아니다. |
| [MultipartReceiptStore.load/save](../../worker/src/main/java/io/rendergrid/worker/MultipartReceiptStore.java) | load가 원본 verify, save가 load/상태·고정 결합 대조 후 receipt force/rename | synchronized는 그 store 인스턴스에만 적용된다. 외부 writer, 다른 store, 파일 경로 교체를 봉인하지 않는다. 동일 ACK save도 검증 후 noop이다. |
| [SubmissionRecovery.submit/finishMultipart/recover](../../worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java) | 기존 receipt로 목적/상태 판단. NORMAL Complete 불명은 인증 status, finish intent 뒤 서버 재검사, ACK 뒤 discard. 일반 복구 오류는 원본 보존/claim 차단이며 종료·대상 삭제 확인 뒤의 특별 보류는 별도 처분 | receipt가 파일 불변 token은 아니다. 새 Worker 등록 ID와 journal의 과거 owner를 섞지 않으며 HELD/만료를 로컬 hash로 해제할 수 없다. |
| [WorkerWorkspace](../../worker/src/main/java/io/rendergrid/worker/WorkerWorkspace.java) | `.worker.lock`에 FileLock을 보유 | 협력 Worker의 같은 workdir 중복 사용을 막는 장치다. EXR의 외부 writer/별칭/hardlink를 독점하는 잠금이 아니다. |

[ResultJournal.writeDocument](../../worker/src/main/java/io/rendergrid/worker/ResultJournal.java#L217)는 각 JSON을 임시 쓰기→파일 force→atomic replace 순서로 저장한다. Linux 디렉터리 force와 Windows 한계는 기존 그대로다. submission과 목적별 receipt가 하나의 원자 TX는 아니다. `discard`는 서버 확정 처분 뒤 전용 디렉터리를 정리한다. C의 복사본을 추가하면 이 생명주기와 보존 압력 계산도 바뀌므로 독립적인 “임시파일 최적화”로 볼 수 없다.

## 공식 계약과 구현 단서: 무엇이 보장되고 무엇이 남는가

자료 확인일은 2026-12-04다. 링크의 API 설명은 계약 근거이며 현재 PC의 동작 측정이 아니다. OpenJDK 구현은 `jdk-21+35` tag로 고정했다. 배포판의 정확한21.x patch/FS/보안 프로그램에서 같은 동작인지는 별도 gate다.

| 근거 | 확인한 좁은 사실 | 설계상 판단과 한계 |
|---|---|---|
| [Java21 FileLock](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/channels/FileLock.html) | 강제성은 플랫폼 의존이며 이식 가능한 사용은 협력 잠금으로 취급하도록 권고. 채널 종료/JVM 종료 시 유효성 상실 | 표준 lock 하나로 외부 내용 불변을 선언하는 **C1-standard는 No-Go**. 같은 JVM thread 제어도 별도로 필요하다. |
| [Java21 FileChannel](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/channels/FileChannel.html) | 열린 채널의 위치 지정 read를 제공하지만 외부 프로세스와의 view 일관성은 플랫폼 의존 | handle을 계속 열어두는 것 자체가 snapshot은 아니다. 같은 handle의 range read는 후보 수단일 뿐이다. |
| [OpenJDK ExtendedOpenOption](https://github.com/openjdk/jdk/blob/jdk-21%2B35/src/jdk.unsupported/share/classes/com/sun/nio/file/ExtendedOpenOption.java), [WindowsChannelFactory](https://github.com/openjdk/jdk/blob/jdk-21%2B35/src/java.base/windows/classes/sun/nio/fs/WindowsChannelFactory.java) | 공개된 JDK 확장 enum의 `NOSHARE_WRITE`/`NOSHARE_DELETE`를 Windows provider가 CreateFile 공유 flag에 반영한다. 기본 shareWrite/shareDelete는 true | **Java SE 표준 옵션은 아니지만 JNA가 무조건 필요한 것도 아니다.** jdk.unsupported/provider 의존 TEST 후보로 먼저 확인한다. 실제 vendor/patch/provider 지원은 UNVERIFIED. unsupported이면 우회/reflective 내부 호출 없이 No-Go다. |
| [Windows CreateFileW 공유 모드](https://learn.microsoft.com/en-us/windows/win32/api/fileapi/nf-fileapi-createfilew) | share restriction은 handle 종료까지 적용되며 기존 접근과 충돌하면 open 실패. write/delete 공유를 허용하지 않는 선택지가 있음 | 기존 writer를 소급 취소하는 방식이 아니다. 보호 handle 획득 실패를 성공으로 바꾸면 안 된다. write mapping, writer 종료 뒤 남은 mapping, 별칭의 모든 조합은 로컬 미검증이다. |
| [Windows LockFileEx](https://learn.microsoft.com/en-us/windows/win32/api/fileapi/nf-fileapi-lockfileex) | byte-range lock이 mapped view의 읽기/쓰기를 차단하지 않는다고 명시 | FileLock/LockFileEx와 CreateFile 공유 제한은 다른 수단이다. 잠금 성공만으로 매핑 반례를 통과했다고 간주하지 않는다. |
| [Windows hard links](https://learn.microsoft.com/en-us/windows/win32/fileio/hard-links-and-junctions) | 여러 경로가 한 파일을 가리키며 변경은 다른 링크에서도 보임 | 별칭은 snapshot이 아니다. hardlink를 통한 in-place write와 handle 공유 제한의 조합은 TEST 대상이다. |
| [Java21 Files.copy/move](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/file/Files.html) | copy는 원자 작업이 아니며 실패하면 부분 대상이 남을 수 있음. atomic move는 지원 여부와 기존 대상 교체 의미가 조건부 | 원자 rename은 이름 게시의 경계이지 내용 불변/내구성 증명이 아니다. 복사 도중 원본 변경을 막는 규약도 별도다. |
| [DOS 속성](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/file/attribute/DosFileAttributeView.html), [Windows 파일 접근 권한](https://learn.microsoft.com/en-us/windows/win32/fileio/file-security-and-access-rights) | read-only flag와 ACL/handle 접근 허가는 구분됨. 새 파일의 기본 보안은 부모에서 상속되고 단순 move 때 새로 부여되지 않음 | read-only/name/private라는 표식만으로 immutable이라 하지 않는다. ACL 변경이 기존 handle을 무효화한다는 가정도 두지 않는다. 권한 설정/관리자 차단 실험은 이번 범위 밖이다. |
| [SecureDirectoryStream](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/file/SecureDirectoryStream.html) | 열린 디렉터리 상대 연산으로 경로 경합 완화를 제공하지만 OS/provider 지원 필요 | 현재 Windows에서 지원된다고 가정하지 않는다. NOFOLLOW_LINKS 하나가 모든 조상 junction/reparse 경합을 해결한다는 주장도 금지한다. |

일반적인 로컬 파일 접근을 하는 관리 Worker/동일 PC의 일반 writer를 검토 대상으로 삼는다. 관리자·커널·raw-volume 쓰기, 권한 탈취, 강제 ACL 변경, 외부 저장장치 조작까지 보호하는 보안 경계는 승인하지 않았다. 그런 공격자까지 포함한 절대 불변성은 이 후보들이 보장하지 않는다. 동일 사용자 권한의 다른 프로세스가 허용되는지, 쓰기 가능한 매핑이 남을 수 있는지조차 gate 없이 배제하지 않는다. SMB/NFS/네트워크 드라이브, Linux, 다른 provider로 보장을 확장하지 않는다.

## C1/C2/C3 선택

| 안 | 최소 작동 원리 | 비용/장점 | 현재 판정 |
|---|---|---|---|
| A | 지금처럼 매 행동 경계 full verify와 현재 서버 권한 검사 | 기존 실패 검출 의미 유지. TOCTOU 완전 차단은 아님 | **현재 유지** |
| B | 미검증 receipt view 뒤 행동 전 verify | 가상 조회1회 감축은 실제 안전 절감으로 입증되지 않음 | **#195 비권고 유지**, S_proven=0 |
| C1-standard | 일반 READ FileChannel + FileLock | 복사 없이 동일 object를 읽을 가능성 | Java SE 이식 가능 불변성은 **No-Go** |
| C1-Windows 제한 후보 | 보호된 단일 READ handle을 최초 hash 전에 획득하고 쓰기·삭제 공유를 제한. 같은 handle로 hash/range/전송 | 추가 원본 복사0. provider 옵션과 handle 수명 설계 필요 | **작은 TEST 연구만 Go**, 제품 적용 HOLD/UNVERIFIED |
| C2 | 새 전용 파일에 copy+digest, force, 원자 게시 후 writer-free snapshot을 보호 | 원본과 다른 file object로 분리할 수 있지만 추가F 공간/실패보존/정리 책임 | **보류**. private dir/ACL/read-only 단독 No-Go. 보호를 입증하려면 결국 C1류 gate 또는 별도 writer 격리가 필요 |
| C3 | part SHA/S3 검증+드문 whole checkpoint | 반복 논리 read 감소 가능성은 있지만 검출 시점을 줄임 | **D 정책안**으로 분류. C 불변성의 증명으로 대체하지 않음 |

가장 단순한 다음 선택은 **C1-Windows의 실제 지원/실패 경계를 작은 독립 TEST로 판정**하는 것이다. 현재 Worker에는 JNA 의존성이 없다(`worker/build.gradle.kts`). 처음부터 native/JNA·새 서비스·ACL 체계를 추가하지 않는다. 확장 옵션으로 gate를 충족하지 못하면 그 실행은 No-Go로 끝낸다. native CreateFile wrapper는 정확한 share flags를 제어하는 별도 선택지지만 새 의존성/배포/핸들 정리 검토 없이는 자동 후속으로 삼지 않는다.

## 동일 byte identity를 결합할 최소 설계 가설 — 미구현

### C1: 한 프로세스의 짧은 보호 수명

1. 실제 Blender 및 관리 대상 자식의 물리 종료를 확인한 뒤, **최초 whole hash보다 먼저** 보호 read handle 획득을 시도한다. 이미 writer가 있어 보호 open이 실패하면 A의 기존 검증/보존 경로를 유지한다. 자동으로 공유 제한을 풀지 않는다.
2. 보호 handle에서 size와 whole SHA를 구하고 PNG/EXR 형식검사도 **그 byte identity**에 결합해야 한다. 신규 READY라면 이 digest가 처음 기록되는 값이다. 기존 PENDING 재개라면 기존 entry SHA와 먼저 전체 대조한다. 기존 READY hash 후 다른 path를 열어 그 digest를 새 handle에 무검증 이식하면 안 된다.
3. 같은 handle에서 순서대로 part digest를 계산하고 `(offset,size,partSHA)` 계획에 결합한다. whole SHA와 part digest를 한 순회에서 함께 계산하는 것은 미래 구현 대안일 뿐 이번에 적용하지 않는다. 기존 part 계획이 있으면 전부 일치해야 한다.
4. 업로드 range는 그 handle의 위치 지정 read로만 공급한다. shared mutable position/매 part Path reopen은 금지 가설이다. publisher 재구독/파트 재시도마다 독립 offset cursor와 정확한 size 제한이 필요하다. range stream close가 parent handle을 닫지 않게 해야 하며 취소/예외/HTTP 완료까지 수명을 추적해야 한다. 여기의 upload는 설계만이며 이번에 네트워크를 실행하지 않는다.
5. 내용 불변 gate가 입증된 **그 handle 수명 안에서만** 행동 경계 반복 hash를 대체할 수 있는지 다음 단계에서 검토한다. receipt의 parse/binding/상태 비교, force/atomic rename, current authorization/fencing은 생략하지 않는다. handle 유효성 상실·예외·예상 밖 writer 관측 시 token 폐기 후 보존한다. 고정 `alreadyVerified=true` boolean을 다른 thread/파일/회차로 전달하지 않는다.
6. 완료·취소/HELD/예산 종료 때 소유 handle을 닫는다. 보호 종료와 source discard 사이 경로 변경 위험을 별도로 검토해야 한다. discard 대상이 같은 소유 파일인지 확인하지 않고 “handle에서 읽었으니 path를 지워도 된다”고 결론내리지 않는다. 현재 ACK/claim/cleanup 계약은 그대로 둔다.

현재 `LocalResultValidator`와 저널 hash는 Path를 받고, `MultipartReceipt.prepare`는 별도 channel을 열며, `partStream`은 매번 재open한다. **guard handle만 하나 추가하고 나머지를 그대로 두는 것은 동일 byte identity 통합이 아니다.** 원본 path/상위 경로가 바뀌어도 실제 parser/hash/range가 같은 object를 읽는지 해결해야 한다. 이는 다음 플랫폼 TEST가 통과한 뒤 별도 제품 설계의 gate이며 이번 PR에서는 어떤 호출도 줄이지 않는다.

### C2: 새 snapshot을 쓰는 경우의 추가 함정

`CREATE_NEW`인 전용 파일에 source를 streaming copy하면서 digest를 구하고, writer 종료/force/보호 획득 후 snapshot handle의 digest를 기존 journal SHA와 다시 대조하는 보수안을 비교한다. **copy 중 source가 바뀌면 copy 결과는 단일 시점 source snapshot이라고 보장되지 않는다.** copy digest가 기존 기록과 다르면 보존/거부한다. source를 대체한 새 digest로 entry를 조용히 덮지 않는다.

copy writer close→보호 read open의 틈, rename 게시 경로와 실제 file object, 이전 writer/매핑/별칭을 모두 검토해야 한다. content-addressed 이름은 충돌 검사/관측용이지 봉인 인증서가 아니다. hardlink를 copy 대용으로 쓰면 같은 파일이어서 snapshot 분리가 되지 않는다. directory ACL과 읽기 전용 속성은 보조 방어이며 이미 열린 writer를 없애는 증거가 아니다. source와 snapshot은 인증 ACK 전 둘 다 보존될 수 있다. copy 실패·부분 게시·디스크 부족·정리 실패도 기존 원본을 희생해 해결하지 않는다.

### crash·receipt·서버 소유권은 별도 불변식

| 경계 | 반드시 유지할 정보/검사 | C token의 취급 |
|---|---|---|
| PREPARED/AUTHORIZED | owner/Attempt/round/fingerprint, 목적, whole SHA/format/size, ordered part offset/size/SHA, 고정 transfer/uploadId/target | 세션 내부 handle에만 결합. 파일명이나 fileKey가 같은 새 handle로 자동 승계 금지 |
| UPLOADING/응답 유실 | 성공 ETag만 원자 영속화. 재시작 시 같은 plan과 허가된 part만 재개 | 새 프로세스에서 **메모리 token 무조건 무효**. 보호 재획득+full verify 뒤 기존 상태 판단. 새 Create/다른 upload로 전환 금지 |
| COMPLETE_STARTED/HELD | 원본·receipt·ETag 보존, 기존 인증 status로 durable exact version/COMPOSITE 확인 가능한 경우만 재개 | content token이 HELD 해제나 Complete 성공 추정을 허가하지 않음. latest HEAD/무조건 재Complete 금지 |
| SERVER_VERIFIED/FINISH_STARTED | intent 영속화, Project→Job lock 아래 현재 Attempt/Lease/round/fingerprint·취소/삭제 재검사 | hash/token은 서버 권한 예약이 아님. status 성공 뒤 권한 변경도 finalizer가 별도 거부 |
| FINAL_ACKNOWLEDGED/late ACK | 인증된 동일 Output/transfer/exact version 처분 후 ACK 저장·기존 cleanup/claim | 다른 Output 성공, 늦은 응답, 새 Worker ID를 근거로 원본 폐기 금지 |
| receipt torn write/OS handle loss | 이전 유효 JSON, source, immutable plan 보존. 두 파일의 공동 commit으로 오인하지 않음 | 영속 `verified` flag만으로 생략 금지. runtime/provider/FS 식별은 진단 정보이지 byte 증명 아님 |

향후 snapshot을 영속화한다면 상대 소유 snapshot ID, schema version, byte size/digest, format, 기존 attempt/purpose/plan/transfer binding과 게시 intent/완료 상태가 필요하다. raw OS handle은 영속 증거가 아니다. receipt에 추가된 ID/fileKey/mtime은 재시작 후 **전체 hash를 요구하는 위치를 찾는 진단값**일 뿐이다. 새 schema/API를 이번에 정하지 않는다.

[requireTransferSource](../../server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferPutService.java#L81)와 [ResultTransferFinalizeService](../../server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferFinalizeService.java)의 서버 fencing은 C와 독립적으로 유지한다. COMPOSITE/ETag는 Worker whole SHA가 아니다. exact S3 version Reader와 HELD/confirmed_output 삭제 소유권 인계도 로컬 handle로 대체하지 않는다. CANDIDATE Multipart 미지원, HTTP_DISK/PULL 기본, S3 TEST OFF, 운영 GC/권한·버전 보존 BLOCKED를 유지한다.

## 비용: 측정값과 산식의 경계

F=13,685,571B(약13.052MiB), n=3을 기준으로 계산한다. 이 절에서는 파일을 새로 열거나 복사하지 않았다. READ는 파일 내용의 **논리 읽기**, WRITE는 논리 쓰기/점유 가정이다. metadata·EXR 구조검사·JSON/fsync·재시도·preflight와 물리 장치/NIC 비용은 별도다.

| 비교 범위 | 논리량 또는 공간 | 해석 |
|---|---:|---|
| 현재 part 전 verify+성공 receipt save 검증 지배항 |2nF=6F=82,113,426B read|source-derived 부분 항. 전체 Worker 비용이 아님 |
| fresh transfer의 verify 전부 |(2n+7)F=13F=177,912,423B read|READY/바깥 recovery/finish 제외. #193의20F와 다른 경로 |
| #193 기존 로컬 probe whole hash |20F=273,711,420B read|기존 관측. range prepare F/형식검사는 별도 |
| C1 가상 once whole hash+range plan+payload 순회 |F+F+F=3F=41,056,713B read|보호 입증·통합 후 이상화한 부분 경로. 기존 검증 상수 전부를 제거한다는 뜻 아님. 측정/제품 절감 S 입증 아님 |
| C2 추가 snapshot copy |F read+F write, 추가 점유F=13,685,571B|한 번 복사가 성공한다는 가정. source까지2F=27,371,142B이며 원본을 먼저 삭제하지 않음 |
| C2 copy 중 digest+보수적 snapshot 재hash+range plan+payload |copy read F와 snapshot read3F, write F|digest 계산 자체를 별도 파일 read로 중복 합산하지 않음. copy 중 digest와 보호 획득 뒤 재hash는 다른 시점 |
| host128MiB에서 source+snapshot만 차감 |106,846,586B 잔여|다른 fixture/로그/부분 copy/실패보존/빌드 공간을 제외한 산술 잔여. capacity 실행 승인 아님 |

현재 F 크기에서 C2는 최소 추가F의 보존/정리 책임을 만든다. copy 도중 digest만1회 계산하고 재hash를 생략한 가상 하한은 copy/range/upload read3F+write F다. 그러나 writer에서 보호 handle로 넘기는 틈까지 불변이 입증돼야 하므로 이 하한을 안전한 구현 비용으로 채택하지 않는다. atomic move가 지원되면 게시 그 자체에 F copy를 추가 계상하지 않지만 cross-filesystem에서는 성공을 가정하지 않는다. 취소·HELD·부분 copy 잔재의 누적은 F 하나로 끝난다는 보장도 없다. C1은 snapshot 추가F는 없으나 보호 handle·OS cache·JVM/통신 buffer 자원은0이 아니다.

53part/263.25MiB는 미생성 계획이다. 해당 지배항106F=27,904.5MiB≈27.250GiB는 **투영**일 뿐이다. C1 가상3F는789.75MiB이고 C2 copy 추가 점유는263.25MiB다. 둘 다 기존host128MiB에 실제 입력부터 들어가지 않는다. #192의host2GiB/S3 tmpfs 증설 제안은 미승인으로 남는다. 이 산식으로 CPU/물리 I/O/elapsed/전송 성능 개선율을 예측하지 않는다. Windows cache가 개입하므로 논리 read 감소를 디스크 read 감소와 같게 취급할 수 없다([Windows File Caching](https://learn.microsoft.com/en-us/windows/win32/fileio/file-caching)).

## 다음 하나의 TEST-only PR 제안과 Go/No-Go

**제안 범위는 Windows 로컬 FS에서 작은 파일의 C1 handle 보호를 확인하는 독립 TEST와 보고서뿐이다.** production journal/store/client를 바꾸거나 verify를 skip하지 않는다. 실제 upload/서비스/DB/S3/Blender/13MiB probe/성능 벤치마크는 제외한다. 표의 모든 항목은 이번에 실행0/UNVERIFIED다. 기존 테스트 이름은 출발 근거일 뿐 새 PASS로 합산하지 않는다.

| 다음 TEST matrix | 수단/필수 관측 | 판정 |
|---|---|---|
| 같은size 교체+mtime 복원 | 자기3B 파일, 기존 A verify와 보호 획득 전후를 분리. #195 `transient_mutation_restore_is_expected_counterexample_not_equivalence` 재사용 가능성 검토 | 보호 전에 변한 원본은 기존 SHA 거부. 보호 중 writer 차단 또는 관측 가능한 실패. 예외를 감추지 않음 |
| 이미 열린 writer/새 writer | 자기 별도 helper JVM의 handle과 latch. 보호 open 전 writer/보호 후 writer를 각각1회 | 보호 획득 실패는 안전 No-Go이며 성공으로 세지 않음. 획득 성공 후 외부 내용 변경이면 제품 채택 No-Go |
| 기존 writable mapped view | helper의 mapping 유지/원래 write handle close 여부를 분리 | 이 조합의 동작이 미확정이면 전체 C1 gate HOLD. FileLock만으로 PASS 금지 |
| atomic path replace/rename/delete | 자기 파일/별칭만 사용해 handle 유지 중 요청과 read identity 기록 | 차단/old handle 유지/새 path의 차이를 별도로 판정. path 재open으로 새 bytes가 섞이면 No-Go |
| hardlink/in-place write | 자기 임시파일의 링크에서 같은 contents 변경 시도. OS가 지원하지 않으면 SKIP | 같은 file object의 별칭 쓰기가 보호를 우회하면 No-Go. 권한 우회/관리자 실행 금지 |
| symlink/상위 경로 교체 | 지원·소유권을 먼저 확인하고 자기 temp tree만. 미지원이면 NOT_TESTED | NOFOLLOW만으로 전체 보호를 주장하지 않음. 다른 byte identity 허용이면 No-Go |
| part read 중 변경/다중 cursor | byte range를 latch로 나누고 writer 시도. positional read가 정확한 같은 bytes/범위만 반환하는지 확인 | partial read/예상 밖 write/채널 조기 close 시 실패. 전체 snapshot이라고 추정하지 않음 |
| handle close/crash/restart | 자기 helper PID/start와 종료 확인, 새 인스턴스에서 기존 journal full verify | 이전 메모리 token 재사용0. 새 보호+full hash 없이 resume하면 No-Go. OS crash/power loss는 NOT_TESTED |
| receipt torn write/rename 실패 | 기존 `MultipartReceiptTest.failed_atomic_receipt_replace_preserves_prior_document`와 교체 거부 사례를 참고 | 기존 문서/원본 보존, 동일 ACK 검증 유지. 새 hash 감축 없음 |
| ACL/옵션/권한 실패 | 우선 unsupported/IOException 실패 처리만 TEST. 관리자 ACL 설정/변경 실험은 제외 | 기본 A/보존으로 종료. 명시적 permission mutation은 별도 승인 없이는 NOT_TESTED |
| cleanup | 자기 UUID marker/해당 helper PID/start/열린 handle 종료를 확인한 뒤 자기 temp만 정리 | 실패 원장 보존. 다른 worktree·기존 source·권한/저장소 객체는 정리 금지 |

기존 `MultipartReceiptTest`의 `modified_local_source_is_rejected_without_changing_receipt`, `restart_preserves_fixed_plan_and_never_stores_secret_or_url`, `MultipartSubmissionTest`의 part 재개/Complete 불명/status/다른 Output 보호와 #195 대조 테스트를 근거로 사용한다. 이것들만으로 OS 불변성이 입증되지는 않는다. 다음 PR도 실제 wire/S3/OS crash/전체 Worker 성능 성공을 주장할 수 없다.

수용 gate:

1. **Go(TEST 연구)**: 정확한 OS/FS/JDK vendor·patch/provider/module을 기록하고 확장 옵션을 지원함을 확인한다. helper 모두 자기 UUID/권한이며 관리자 권한이 필요 없어야 한다. unsupported 또는 환경 불명은 BLOCKED/NOT_TESTED로 끝낸다.
2. **Go(별도 제품 설계 검토)**: 초기 whole SHA와 모든 range가 같은 보호 handle byte에 결합되고, 기존 writer/매핑/링크/경로/종료 반례를 포함한 승인된 위협 모델에서 불변성 근거가 충족돼야 한다. TEST 몇 건 PASS만으로 universal proof나 현재 검증 동등성을 선언하지 않는다. #195의 오류 의미/변조 검출 보존도 다시 확인한다.
3. **No-Go/HOLD**: 표준 FileLock만으로 대체, read-only/mtime/fileKey cache, 미지원 옵션을 조용히 무시, 기존 writer/매핑을 배제할 근거 없음, path 재open 필요 미해결, 새 프로세스 token 재사용, 실패 때 원본 정리, 권한 우회가 필요하면 A 유지다. C2로 무조건 갈아타거나 native dependency를 자동 추가하지 않는다.

다음 실행은 별도 승인 후에만: 소형3B~64KiB 자기 fixture, host 추가16MiB 상한(기존128MiB보다 작음), 논리 read16MiB, JVM heap128MiB, 소유 helper 포함Windows Job512MiB/CPU1, 전체120초/각latch5초를 제안한다. 빌드 도구 메모리는 이 Job에 포함됐다고 주장하지 않고 사전 가용량/별도 프로세스 범위를 확인한다. 기존 process tree3GiB/15분을 늘리지 않는다. 최초 예상 밖 FAIL/상한 초과에서 즉시 STOP하고 원시 evidence 보존, 자동 재실행0이다. 부정사례의 예상된 open 거부는 명시 assertion으로 구분한다. 추가 서비스·credential·네트워크·S3 mutation을 만들지 않는다.

사용자 승인 체크리스트는 **C1 TEST-only 범위, 해당 플랫폼/위협 모델, 기존 writer·매핑 실패의 No-Go 기준, 자기파일 링크/rename/read 실험의 소유권, 상한과 1회 실행·실패중단, 원시 로그 비공개/숫자와 hash만 공개**다. 정책이나 테스트 목적의 보호 완화를 승인받은 것으로 해석하지 않는다. C2/C3 구현 및 제품 part 전/후 verify 감축은 다음 TEST 결과 후에도 별도 리뷰 대상이다.

## 정적 감사 원장과 종료 상태

- 원격 main과 #195 MERGED를 확인했고 이전 #195 worktree는 clean이었다. 루트는 오래된 main과 기존 untracked 연구파일이 있어 전환/정리하지 않았다. 새 `codex/docs-159-immutable-source-feasibility`에서만 문서를 작성했다. 병렬 담당 에이전트는 실행 중이 아니었다.
- Docker 목록은 읽기 전용으로 확인했다. 기존 컨테이너는 모두 종료 상태였으며 삭제/시작0이다. 기존 Java 프로세스2개는 소유권을 추정하지 않고 그대로 보존했다. 새 프로세스/DB/스토리지/실험 root/credential 생성0이므로 실험 자원 회수 대상도0이다.
- 새 Java/Python 테스트, OS writer/링크/ACL/handle 동작 실험, EXR 재읽기/렌더링, JFR/서비스/DB/S3 기동을 수행하지 않았다. **테스트 결과는 NOT_RUN(문서만 변경), 플랫폼 불변성 UNVERIFIED, 제품 C 채택 HOLD**다. 링크/소스 대조와 diff 정적 확인만 수행한다.
- 기존 근거 SHA256: #193 followup evidence `09fc7290845b990d5fa5c72828bdcd4132683bae4315892456cd14a4a8291007`; #194 설계 `8e669ec100b27bea6110255b1dbd983ab9d9944f8c753be5bf689e9732ab50e5`; #195 evidence `7295f3230495d0870d2270fad465ab06a6c19f80e873bb4824cf1ef306458fa2`. 원본을 수정하지 않는다.
- 재현은 기준 SHA에서 위 source/문서/공식 링크를 읽어 대조하는 정적 절차다. 이번에는 실행 runner/script를 만들지 않았으므로 실행 tool SHA나 새 raw 실험JSON도 없다. 문서 commit을 기준으로 리뷰하며 #157/#159 OPEN, Draft PR 하나, no ready/no merge/no issue close/no 다음 자동 착수를 유지한다.
