# SeaweedFS 체크섬·객체 identity와 B/C/A 경로 검증 (#149)

## 결론

**서버 full GET 없이 검증할 수 있는 구성 요소는 확인됐지만, B 또는 C를 그대로 운영 기본안으로 확정하지 않는다.** 일반 단일 PUT의 SHA256과 HEAD 대조는 가능했다. Multipart의 HEAD SHA256은 전체 파일 SHA256이 아니라 **COMPOSITE**였다. key는 재사용한 PUT URL로 덮어쓸 수 있었다. 별도 버전 버킷에서는 이전 versionId의 HEAD/GET가 덮어쓰기 뒤에도 원래 바이트를 가리켰다.

- **B 단순안(버전 없는 key를 직접 확정): 보호 조건 FAIL.** HEAD 시점 이후 기발급 URL이 같은 key를 바꿀 수 있다.
- **B + versionId 고정: CONDITIONALLY POSSIBLE.** 단일 PUT의 storage 검증 SHA, 고정 version HEAD/GET, key별 권한 등 부품을 확인했다. presigned 재쓰기·버전 pin·DB 확정을 결합한 운영 프로토콜은 아직 검증하지 않았다.
- **C(서버 전용 final Copy + HEAD): CONDITIONALLY POSSIBLE.** Worker incoming prefix 쓰기는 가능하고 final 쓰기는403이었다. source 변경 뒤 기존 final은 유지됐다. 다만 Copy가 checksum을 새로 계산한다고 입증한 것은 아니다. Multipart Copy는 COMPOSITE를 유지했다. 소스 version/조건부 fencing, final key의 서버 멱등 게시와 DB 재검사가 필요하다.
- **엄격하게 기존 전체 SHA256을 서버가 독립 대조해야 하는 Multipart:** 이번4.55/API 조합의 HEAD만으로는 UNSUPPORTED. full GET을 유지하거나 검증한 part manifest/composite를 별도 무결성 계약으로 채택할지 결정해야 한다. 이것이 모든 GET 없는 무결성 방식의 불가능을 뜻하지는 않는다.
- **A(C + 전체 GET): 보수적 비교 경로.** 여기서는 synthetic 바이트의 GET/SHA만 실행했다. EXR 형식 검증·RenderGrid DB 확정까지 통과했다는 의미가 아니다.

기준 main `688ad95e1b6878fa1a7ed0750f75a3be1799ed4d`. [#145](seaweedfs-s3-145-result.md)의 공식 SeaweedFS4.55 digest와 AWS SDK v2 2.59.10을 재사용했다. #147/PR #148 문서는 수정하지 않았다. 운영 코드/DB/API/설정/HTTP·EXR 저장 경로 변경0, 실제 RenderGrid/Blender 실행0이다.

## 실험 구성과 증거

독립 `spikes/seaweedfs149`에서 이전145의 순수 JSON/hash/임시입력 helper 소스를 읽어 사용했다. 이전 파일과 다른 worktree는 수정하거나 실행하지 않았다. [sanitized evidence](seaweedfs-integrity-149-evidence.json)에 실제 응답·해시·각 비용9개 표본·SDK 허용 헤더를 보존한다. 키·URL·Authorization·저널 원문은 포함하지 않는다.

새 run `42d5736933a248c6af2ec32c79a7e9cb`에서 새 계정·loopback 포트·버킷과 버전 버킷을 사용했다. 공식 이미지 `chrislusf/seaweedfs@sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`, CPU1, RAM1GiB, `/data`448MiB와 `/tmp`16MiB tmpfs, mini volume.max6/volumeSizeLimit64MiB. JVM Xmx384MiB/ActiveProcessorCount2(후자는 OS CPU quota 아님). 이 테스트 저장 예산은512MiB 목표이며 **해제된 옛 설치 포함512MiB 제한을 다시 적용한 것이 아니다**. 이미지/SDK 캐시는 추가 다운로드 없이 재사용했다.

사전 C22,706,102,272바이트/E463,821,938,688바이트 여유, free RAM38,022,632KiB, 실행 중 컨테이너0을 확인했다. 비교 객체 논리240MiB와 기능/잔여 약40MiB, 임시·메타데이터 여유를448MiB 안에 예약했다. 실제 run은 **15.718초**, exit0, `/data du`281,560KiB(약274.96MiB), 클라이언트 생성 body214,474,752바이트(약204.54MiB)였다. body는 실패 요청을 포함하며 SDK chunk/XML·응답·실제 네트워크 재전송량은 아니다. du는 끝 시점 사용량이며 물리 쓰기량/피크 계측이 아니다. hard tmpfs 합464MiB와 작은 로컬 JSON/argfile 외 대형 파일을 생성하지 않았다.

정확한 ID·이름·issue/run/disposable 라벨·고정 이미지와 기존 volume 없음 검사를 통과한 **이번 컨테이너만** 회수했다. 임시 키 파일도 삭제 확인됐다. 기존 컨테이너·볼륨·이미지·자료를 정리하지 않았고 공유 이미지/SDK 캐시는 보존했다. 반복 재실행 없이1회로 끝냈다.

## 1. checksum: 무엇을 검증했는가

SDK 설정은 `requestChecksumCalculation=WHEN_REQUIRED`, `responseChecksumValidation=WHEN_REQUIRED`, 자동 retry0이다. 명시적 SHA256은 요청에 직접 넣었다. 옵션만으로 서버 바이트 검증을 주장하지 않고 잘못된 값에 대한 응답을 함께 확인했다.

| 요청 | 실제 결과 | 해석 |
|---|---|---|
| 단일 PUT, 잘못된 SHA256 |400 BadDigest | storage가 잘못된 checksum을 거부 |
| checksum 없는 PUT + 거짓 `x-amz-meta-sha256` | 성공, 사용자 metadata 그대로, HEAD SHA 없음 | metadata는 검증 결과가 아니며 checksum 필수 정책도 자동이 아님 |
| MP Create SHA256/COMPOSITE, 잘못된 part checksum |400 BadDigest | part 단위 검증 |
| 정상5MiB+1MiB parts와 올바른 composite 완료 |200, HEAD/응답의 COMPOSITE 일치, 진단 GET 전체 SHA 일치 | 전체 파일 SHA와 구분 |
| 잘못된 composite Complete |400 BadDigest | checksum-of-checksums도 검증됨 |
| SHA256/FULL_OBJECT Create |400 InvalidRequest | full-object SHA256 조합은 이번 API에서 미지원. parts/완료에 도달하지 않았음 |

MP의 전체 바이트 SHA256은 `80115a344807bd3f4cfc1e9e7862afb35ded077f392a4913e68a13cbc876c64a`다. Base64 `gBFaNEgHvT9M/B6eeGKvs13tB385KkkT5ooTy8h2xko=`와 달리, HEAD 값은 `pE0OBzGL0j1DAKs7r4Ra2nTDE4n13jPGNorHIf4qvDk=-2`, checksumType은 `COMPOSITE`였다. 로컬에서도 `SHA256(SHA256(part1)의 binary + SHA256(part2)의 binary)`와 `-2`를 계산해 대조했다. ETag `"6dd7b2121895cb5aee4cad82d1735b4b-2"` 역시 전체 SHA가 아니다.

[AWS 공식 규격](https://docs.aws.amazon.com/AmazonS3/latest/userguide/checking-object-integrity-upload.html)은 Multipart SHA256을 COMPOSITE로, full-object checksum은 CRC 계열로 구분한다. 따라서 FULL_OBJECT+SHA256 거부를 SeaweedFS의 비정상 결함이라고 부르지 않는다. AWS 문서는 SeaweedFS 구현 보장이 아니므로 실제 코드/값은 따로 기록했다. 이 PoC에서 CRC full-object는 검증하지 않았다.

**GET 없는 MP 대안:** 신뢰 Worker가 파일을 읽으며 ordered part size/hash와 composite를 계산하고, 서버가 그 manifest·uploadId·완료 parts·storage composite/size를 고정해 대조하는 방식은 가능성을 갖는다. SHA256 기반 composite가 약한 문자열이라는 뜻은 아니다. 다만 그것은 기존 `ResultCandidateRequest.sha256`의 **전체 파일 SHA를 독립 검증한 것과 다른 계약**이다. 전체 SHA와 composite는 서로 변환할 수 없으며, manifest/파트 경계와 입력 fingerprint를 함께 바인딩해야 한다. EXR 구조 검사를 Worker에 위임하는 신뢰 모델 변경은 별도 승인 대상이다.

### 실제 SDK 헤더 관측

`beforeTransmission`에서 Authorization/URL을 제외한 allowlist만 수집했다. SDK 요청81개 관측이며 presigned URL을 사용하는 Java HttpClient 요청은 이 수에 포함하지 않는다. 전체 wire 요청/재전송 전수 계수는 아니다.

- Create: `x-amz-checksum-algorithm: SHA256`, `x-amz-checksum-type: COMPOSITE`.
- UploadPart: `x-amz-checksum-sha256`, `content-encoding: aws-chunked`;5MiB part의 SDK content-length5,246,566바이트. body 카운터와 실제 framing 크기가 다르다.
- Complete: `x-amz-checksum-sha256: ...-2`, `x-amz-checksum-type: COMPOSITE`.
- HEAD: `x-amz-checksum-mode: ENABLED`.
- 일부 SDK 제어 요청에는 CRC32 헤더도 있었다. WHEN_REQUIRED가 모든 SDK 계산을 끈다는 뜻은 아니다. 이번 allowlist 관측에 x-amz-trailer는 없었으며 trailer 지원 전체를 검증한 것은 아니다.

## 2. presigned Multipart와 중단

Create/Complete/Abort는 서버 SDK가 수행하고 Worker 역할은 발급된 UploadPart URL로만 본문을 보냈다. 별도의 제한 Worker key는 아래 prefix 권한 실험에서만 사용했다.

| 항목 | 응답 |
|---|---|
| 유효 part URL / 동일 URL 같은 바이트 재사용 |200 /200 |
| signed checksum 헤더 누락 / 변경 |403 /403 |
| key / part 번호 / uploadId만 변조 |403 /403 /403 |
| 서버 Complete 후 기존 URL UploadPart |404, 확정 객체 진단 GET SHA 유지 |
| 서버 Abort 후 기존 URL UploadPart |404 |
| 아직 abort하지 않은 별도 upload의 TTL2초 URL을 약3.1초 뒤 사용 |403 |

signed header 이름은 `host`, `x-amz-checksum-sha256`이었다. 이것은 **발급한 checksum에 결합된 URL**의 누락/변조 거부다. 모든 MP 업로드에 checksum이 필수라는 전역 정책을 입증하지 않는다. MP checksum 없는 Complete는 이번에 미검증이다. URL은 완료/abort 또는 만료 전 재사용 가능하며, 독립적인 즉시 revoke API는 검증하지 않았다. 같은 part 번호 재전송은 이전 #145에서 교체를 확인했고 여기서는 같은 URL 같은 part의 반복 성공을 확인했다. 실제 전송 중 TCP 실패/Worker 런타임/렌더 retry는 실험하지 않았다.

## 3. key 권한, Copy와 version identity

임시 Worker 설정은 **SeaweedFS 정적 action `Write:<전용bucket>/incoming/*`**였다. incoming PUT 성공, final 및 other prefix PUT403 AccessDenied, 이미 게시한 final의 Worker overwrite도403이었다. 이는 실제 prefix 범위 검증이며 단순 URL 변조 결과로 대체하지 않았다. 다만 IAM JSON bucket policy/STS·role refresh·모든 S3 operation/인코딩 변형은 미검증이다.

| 경계 | 실제 관측·한계 |
|---|---|
| 기존 presigned PUT 재사용 | 다른 bytes로 두 번200, GET SHA 변경. 버전 없는 B의 검증 후 쓰기 보호 FAIL |
| 서버 final Copy | 작은 원본과 final 진단 GET SHA 일치. HEAD는 원본의 단일 checksum과 일치, Copy 응답의 checksum 필드는 없음 |
| source overwrite **이후** | 기존 final SHA 유지 |
| 오래된 source ETag의 CopySourceIfMatch |412 PreconditionFailed. 이는 소스 조건이며 대상 no-replace와 다름 |
| 기존 final 대상 If-None-Match:* Copy |412 PreconditionFailed, 기존 final 유지. **동시 대상 Copy 경쟁의 원자성은 미검증** |
| source overwrite와 Copy 동시 시작1회 | 둘 다200, final은 old 전체 SHA. 혼합 바이트는 이1회에서 안 나옴. 모든 경쟁의 snapshot 보장은 아님 |
| MP source Copy + checksumAlgorithm SHA256 | final HEAD는 원래 COMPOSITE 유지. full SHA로 변환하지 않음 |
| 버전 활성화·동일 key 새 PUT | 서로 다른 versionId, 이전 versionId HEAD/GET는 원래 size/checksum/SHA 유지 |

CopyObject에 SHA256을 요청했다고 서버가 새로 전체 bytes를 해시했다고 단정하지 않는다. 원본에 저장된 검증 checksum을 보존한 관측과 copy 내부의 추가 checksum 재계산은 다르다. S3 내부 copy의 신뢰성과 object identity 보장은 서버 전체 GET의 형식 검사를 대신하지도 않는다.

**B의 가능 조건:** 단일 PUT의 storage checksum이 예상 전체 SHA와 같고, 서버가 그 응답 versionId를 고정한 HEAD로 검증하고 DB에도 같은 version을 기록해 이후 읽기/삭제를 version-specific으로 수행한다. Worker에게 해당 version 삭제 권한을 주지 않아야 한다. 이번에는 version pin 부품을 확인했지만 presigned 재쓰기→pin→DB 커밋 경합까지 결합하지 않았으므로 CONDITIONALLY POSSIBLE이다.

**C의 가능 조건:** incoming에만 Worker 권한을 주고 서버 전용 새 final에 조건부 게시한다. 검증한 source version을 CopySource version으로 지정하거나 source ETag 조건으로 stale copy를 거부하는 설계가 필요하다. 이번 stale IfMatch와 별도 unconditional race 관측을 합쳐 동시 IfMatch fencing을 입증했다고 하지 않는다. final은 Worker가 쓸 수 없으나 서버 관리자까지 막는 WORM은 아니다. final key를 서버 코드가 무조건 덮지 않는 멱등/권한 계약과 DB 최종 재검사가 여전히 필요하다.

## 4. B/C/A 비용 관측: 16MiB N=3

synthetic 랜덤 바이트16MiB 한 입력을 같은 heap에서 재사용했다. Worker 역할의 전체 SHA 계산→업로드→(C/A만 Copy)→HEAD→(A만 GET/진단 SHA) 순서다. **실제 EXR/PNG 또는 Blender 출력이 아니며 형식 검사는 안 했다.** A의 helper는 기대 bytes SHA도 다시 계산하므로 GET+hash 구간은 순수 GET 시간이나 최적화된 validator 비용과 다르다. 이 대조군을 #148 전체 EXR 검증 구현이라고 부르지 않는다.

순서는 **BCA / CAB / ABC**, 각 path3개다. 기존 기능 호출 뒤 실행돼 SDK/JIT/cache가 이미 일부 warm 상태다. 같은 host·tmpfs·Docker loopback이며 cache flush/독립 host/원격 S3를 재현하지 않았다. 첫16MiB B/C 결과도 제외하지 않았다.

| path | total 중앙값 [최소~최대] ms | upload 중앙값 ms | Copy 중앙값 [최소~최대] ms | HEAD 중앙값 ms | GET+hash 중앙값 ms |
|---|---:|---:|---:|---:|---:|
| B: PUT+HEAD |184.307 [130.741~299.186] |175.001 |미수행 |2.714 |미수행 |
| C: PUT+Copy+HEAD |1209.500 [387.880~1235.368] |164.858 |1041.690 [213.609~1043.081] |2.806 |미수행 |
| A: C+GET/진단 SHA |343.939 [337.751~385.316] |161.926 |73.891 [25.874~88.517] |2.667 |95.816 |

C가 A보다 훨씬 큰 것은 이 표본의 Copy 소요가 달랐기 때문이다. GC·cache·storage 내부 대기 등 **정확한 원인은 미측정**이며 어느 하나로 단정하지 않는다. C가 본질적으로 A보다 느리다거나 B가 운영에서 몇 배 빠르다고 결론내리지 않는다. N3로 P95/통계적 우열을 주장하지 않는다.

각 path 업로드 본문16MiB, C/A는 논리 Copy 대상16MiB, A는 GET 응답16MiB를 읽었다. 비교9회 업로드 총144MiB, Copy 논리 대상96MiB, A의 GET48MiB다. **Copy 요청이 클라이언트에16MiB를 보내는 것은 아니며 실제 저장소 복사·네트워크·디스크 쓰기량은 계측하지 않았다.** metadata 참조 재사용인지 물리 복제인지도 단정하지 않는다. Server/SeaweedFS CPU·RSS와 물리 I/O는 미측정이다.

B/C 비용 표본에서 HEAD checksum은9회 모두 입력 전체 SHA와 같았다. 하지만 이는 단일 PUT의 결과이고, 표본의 B는 version 없는 key이므로 그 시간은 안전한 B의 완성 비용이 아니다. object 존재/HEAD 일치만으로 RenderGrid Task COMPLETED 처리하는 코드나 DB는 이번에 만들지 않았다.

## 5. 다음 설계 판단과 미검증 범위

권고는 #148을 곧바로 수정/병합하는 것이 아니라 다음을 사용자와 결정하는 것이다.

1. **신뢰 Worker의 형식 검사 위임을 허용할지.** SHA는 올바른 씬의 렌더나 EXR 구조를 보장하지 않는다. 기존 서버 형식 검사를 유지하면 A의 전체 GET 또는 제한된 validator 읽기 설계가 필요하다.
2. **MP 무결성 식별자를 전체 SHA만 유지할지, ordered part manifest + 검증 COMPOSITE도 채택할지.** 후자는 GET 없는 전송 무결성 후보지만 기존 #93 계약·DB/저널 필드 변경 설계가 필요하다. part size/order/count, uploadId, task/attempt/round/fingerprint를 묶어야 한다.
3. **B는 version 고정, C는 서버 전용 final을 기본으로 삼을지.** 이번 기능 근거는 둘을 조건부 후보로 남긴다. 비용 표본만으로 C를 기각하지 않는다. version-specific Copy와 concurrent 조건부 게시·late writer·version 삭제 권한은 선행 검증 대상이다.
4. **DB 확정과 정리:** storage 검증 후 짧은 Job Lock에서 Lease/currentAttempt/round/cancel/기존 결과를 재검사하고, commit unknown은 객체 보존한다. #93 stopped는 렌더 중단이며 MP/URL 권한 소멸과 다르다. 이 통합과 TTL/정리 정책은 아직 구현·확정하지 않았다.

그 외 NOT TESTED: 실제 RenderGrid Candidate·Lease·Task 소유권/DB 완료, 다운로드 권한, 프로세스 crash/내구성, 운영 키 회수, source version을 지정한 Copy와 버전 삭제 보호, IAM bucket policy, 큰 파일·다중 Worker 부하, 네트워크 단절/디스크 full, 멀티노드/TLS/외부 노출. 새 운영 정책이나 storage 소스 패치로 실험을 통과시키지 않았다.

## 재현과 정적 검증

독립 Java 안전3개(허용 헤더·composite 구분·endpoint), Python4개(정확한 ID/run/issue/image/name/volume 소유권) PASS. 컴파일 성공, JSON 구문/비밀 필드 제외·diff 검사 수행. 실행 뒤 staged diff 검사에서 Python 파일의 EOF 빈 줄2개를 정리했다. 동작 변경/재실행은 없으며 실제 도구 hash는 실행 버전(`19e17ee`) 기준으로 증거에 보존했다. 기존145 파일은 수정하지 않았고148의 설계 문서도 건드리지 않았다.

```powershell
./gradlew.bat -p spikes/seaweedfs149 probeClasspath test --no-daemon
python scripts/test_verify_seaweedfs_integrity_149.py
# 새 UUID·자원 여유·기존 자원 보호를 확인한 승인 범위에서만 실제 실행한다.
python scripts/verify_seaweedfs_integrity_149.py --run-id <새32자리소문자16진수>
```

공식 근거: [AWS checksum 유형](https://docs.aws.amazon.com/AmazonS3/latest/userguide/checking-object-integrity-upload.html), [SeaweedFS 조건부 요청](https://github.com/seaweedfs/seaweedfs/wiki/S3-Conditional-Operations), [bucket 정책](https://github.com/seaweedfs/seaweedfs/wiki/S3-Bucket-Policies), [4.55 정적 인증 구현](https://github.com/seaweedfs/seaweedfs/blob/4.55/weed/s3api/auth_credentials.go). 변경 가능한 공식 Wiki의 지원 주장과 위 실제 응답을 구분한다. #149 OPEN, 신규 Draft PR로 제출하며 자동 병합하지 않는다.
