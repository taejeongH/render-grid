# B+versionId 고정 정상 기능의 부분 검증 (#151)

## 최종 판정

**현재 근거로 B+versionId를 채택할 수 있다고 판단하지 않는다.** 단일 PUT→응답 versionId→해당 버전 HEAD→인메모리 확정→새 정상 버전 생성→기존 pin 유지의 기능은 통과했다. Multipart는 strict manifest 대조에서 HELD로 멈췄다. 필수 권한·삭제 검증은 안전 제약으로 BLOCKED다. 이 둘을 일반적인 B 구조의 불가능이나 SeaweedFS 결함으로 확대하지 않는다.

기준 main `688ad95e1b6878fa1a7ed0750f75a3be1799ed4d`. 공식 SeaweedFS4.55 digest와 SDK v2 2.59.10은 기존 캐시에서 재사용했다. 실제 PostgreSQL/RenderGrid/Blender/Worker 실행0, 운영 코드·API·DB·HTTP·설정·Gradle 모듈 변경0, 기존 #148/#150 수정·병합0이다. 새 독립 SPIKE만 추가한다. [허용 필드 증거](seaweedfs-version-pin-151-evidence.json)에 원본 run/실제 결과와 추후 진단·단위의 차이를 기록한다.

## 범위 축소와 수행하지 않은 것

상위 실행 흐름에서 플랫폼 안전검사 중단이 전달되어 지휘자 지시에 따라 **정상 허가 기능만** 수행했다. 제한을 다른 도구로 우회하지 않았다. 해당 범위에서 새 버킷의 초기 versioning 활성화는 정상 준비에만 사용했고, Worker의 관리 설정 변경 시도는 실행하지 않았다.

- 권한 침해·다른 Attempt의 S3 GET/PUT 시도, DeleteObjectVersion/버전 삭제 권한, delete marker/실제 GC·삭제 공격: **BLOCKED, 요청0**. 거부403이나 storage 미지원으로 기록하지 않는다.
- 기발급 PUT URL로 다른 바이트 재사용, 취소/만료 뒤 URL 생존·철회: **NOT TESTED**. 이 실행은 서로 다른 checksum-bound 정상 허가2개로 같은 key의 새 버전을 만들었다. #149에서 관측한 unbound URL 재쓰기 결과를 이번 결합 실험의 성공으로 대신하지 않는다.
- 실제 DB 내구성/커밋·Lease/Fencing·Candidate·취소/삭제·정상 인증·실제 EXR 검사: **NOT TESTED**. 모의 ownership 검사와 S3 권한 검증을 구분한다.

## 코드와 모의 확정 계약

독립 `spikes/seaweedfs151`은 기존145의 순수 JSON/hash helper 소스를 읽어 사용하며 이전 파일을 수정하지 않는다. `PinModel`은 실제 DB가 아닌 동기화된 인메모리 map이다. 프로세스 재시작 내구성이나 SQL 트랜잭션을 흉내 냈다고 주장하지 않는다.

- `Transfer`: transferId, 서버가 정한 key, attempt/round/fingerprint, size, **Worker가 주장한 전체 SHA**.
- `Pin`: 위 Transfer + 정확한 응답 versionId + 검증한 HEAD checksum + checksum 종류.
- `confirm`: 발급 Transfer와 제출 정보가 다르거나 응답 versionId/해당 버전 HEAD가 없으면 HELD. latest HEAD를 대신 사용하지 않는다. 같은 전송의 재요청은 첫 확정 pin을 유지한다.
- `validManifest`: uploadId/Transfer 바인딩, 연속 part 번호, 크기·총합·5MiB 최소(마지막 제외), SHA 존재, ETag와 storage ListParts의 정확한 일치를 요구한다. ETag를 전체 SHA로 간주하지 않는다.
- `VersionPinProbe`: 서버 SDK는 Create/HEAD/ListParts/Complete, Worker 역할은 정상 presigned PUT/UploadPart 본문 전송이다. 실제 WorkerApplication이나 ResultJournal 구현을 수정/대체하지 않았다.

고정 fingerprint/attempt는 승인된 테스트 fixture다. 이 값으로 실제 서버 권한을 증명하지 않는다. 복구 secret나 #93 프로토콜의 검증을 완화한 코드도 없다. 전체 파일 SHA는 Worker 역할이 synthetic 입력에서 계산해 제출하는 값이며, COMPOSITE를 대조했다고 서버가 전체 파일 SHA를 독립 검증한 것이 아니다.

## 실제 정상 기능 결과

| 시나리오 | 실제 결과 | 판정·제한 |
|---|---|---|
| 단일 presigned PUT→pin | HTTP 응답 versionId와 version-specific HEAD의 checksum/size를 대조해 모의 CONFIRMED | PASS. 정상 checksum-bound 허가 사용 |
| 같은 key의 새 정상 허가 PUT | latest의 version/checksum 변경, 기존 pin HEAD/진단 GET의 원래 바이트 유지 | PASS. 옛 URL 다른 bytes 공격이 아님 |
| 응답 기록 유실 | HTTP 응답은 수신했지만 모의 서버에는 versionId를 넘기지 않음→HELD | PASS_APPLICATION_DOUBLE. TCP 유실 아님 |
| 같은 전송 정상 재요청 | 새 응답 version으로 최초 확정 후 다시 재요청해도 ALREADY_CONFIRMED와 첫 pin 유지 | PASS. 처음 응답 불명확 버전을 추측해 채택/삭제하지 않음 |
| 다른 Attempt의 모의 조회 | 다른 binding으로 model.lookup→HELD | 모델 기능 PASS. S3 권한 검사 아님 |
| HEAD→정상 새 쓰기→모의 확정 | latch로 HEAD_V1 이후 정상 V2 쓰기 완료를 강제한 뒤 V1 확정, 진단 GET 원본 유지 | PASS_CONTROLLED_ORDER. 자연 발생 동시성/DB Lock 실험 아님 |
| MP 정상 part 전송 |5MiB part1·동일 part1 재전송·1MiB part2 후 ListParts 도달 | 정상 send의200 검사 통과 후 도달. 개별 HTTP status/part 응답 필드는 원시 JSON에 따로 수집하지 못함 |
| strict manifest vs ListParts | 미일치로 HELD | 미일치의 개별 필드는 첫 실행에 미수집. 완료하지 않음 |
| MP Complete 응답→version HEAD→pin | strict guard에서 중단되어 도달하지 않음 | NOT TESTED. #149의 별도 성공을 이번 통합 성공으로 대체하지 않음 |
| 필수 권한·삭제 경계 | 안전 제약으로 요청하지 않음 | BLOCKED |

단일 pin version은 `6714275d9c0a8cbd14433a2a031ad7e1`, 새 정상 버전은 `6714275d98f0f376462c7e6f84874a67`이었다. pin의 진단 SHA256 `7e6eb3a392aeafbfa8f9b3326e1a7835ad3a6be41355fd25b38feca399994075`가 원래32KiB 입력과 일치했다. 응답 기록 유실 후 첫 확정 버전 `6714275d9657695b0ec95eb03321bb8b`는 후속 정상 재요청 버전이 생겨도 바뀌지 않았다. synthetic 테스트 식별자이며 실사용 데이터가 아니다.

**서버 확정 판단 GET0, 테스트 사후 진단 GET3**을 SDK interceptor로 구분했다. 정상 단일 pin의 HEAD 기반 판단과 보류 경로에서 GET을 쓰지 않았다는 뜻이다. 성공하지 않은 MP 확정을 GET 없이 완료했다고 주장하지 않는다. 같은 JVM에 역할을 나눴으므로 서버/Worker 자원 분리나 네트워크 격리 검증도 아니다.

## Multipart HELD 조사: 관측과 소스 근거 구분

첫 실행 증거는 `STORAGE_PARTS_DID_NOT_MATCH`만 기록해 checksum 누락인지 ETag 인용부호 차이인지 런타임에서 직접 분리하지 못했다. 이 한계를 숨기거나 과거 JSON을 덧칠하지 않았다. 조사 뒤에도 strict 검사는 유지했으며 실제 run을 반복하지 않았다.

공식4.55 [`filer_multipart.go#L1636-L1645`](https://github.com/seaweedfs/seaweedfs/blob/4.55/weed/s3api/filer_multipart.go#L1636-L1645)의 `listObjectParts`는 응답 part에 PartNumber/LastModified/Size/ETag를 설정하고 checksum 필드는 설정하지 않는다. 이는 현재 strict ListParts checksum 요구와 맞지 않을 가능성을 뒷받침하지만, **이번 런타임의 checksum 부재를 직접 기록한 증거는 아니다**. 여러 표현 차이가 함께 있었을 수도 있다.

이후 `partDiagnostics`를 추가해 번호·크기·storage checksum 존재/일치·ETag 일치/인용부호만의 차이를 허용 필드로 기록하도록 했다. 누락 checksum은 여전히 HELD인 순수 단위를 추가했다. 단위 대역으로 재현한 누락을 실제 S3 관측으로 바꾸지 않았다. ETag quote를 무시하거나 checksum 검사를 생략해 PASS를 만들지 않았다. 진단 추가 코드는 컴파일·단위만 검증했으며 실제 S3에서는 미실행이다. 실제 실행 소스는 커밋 `18e9b7cd4d1fd1a9b33a7dcf709d5634f69d6a7d`와 원본 hash로 추적한다.

### 가능한 대체 검증안: 후속 설계만

ListParts checksum 발견을 의무로 한 것은 이번 **엄격한 prototype**의 선택이며 #151 전체 목표의 유일한 방법은 아니다. 공식 [`Complete checksum 블록#L590-L626`](https://github.com/seaweedfs/seaweedfs/blob/4.55/weed/s3api/filer_multipart.go#L590-L626)은 요청 각 part checksum을 저장된 part checksum과 비교하고, 저장된 parts로 composite를 계산해 완료 요청의 composite와 대조한다.

따라서 다음 대체 증거 조합은 연구할 가치가 있다.

1. 발급된 각 part URL에 기대 SHA를 서명으로 고정한다.
2. Worker가 반환한 UploadPart 응답 checksum/ETag를 수집한다. ListParts는 number/size/ETag를 대조한다.
3. 서버 Complete에 ordered manifest의 각 checksum과 composite를 보내 storage의 검사를 요구한다.
4. Complete의 정확한 versionId와 해당 HEAD composite/size를 고정한다.

그러나 이번 실행은 UploadPart 응답 checksum을 수집하지 않았고 Complete 전에 멈췄다. #149의 잘못된 composite 거부는 각 part의 위조·누락·교체와 전체 바인딩이 함께 검증됐다는 뜻이 아니다. 이 대안을 구현/실행하거나 현재 모델의 ListParts 검사를 제거하지 않았다. 후속으로 완료 요청의 누락/변조·part 교체와 checksum의 보장 대체 관계를 검증해야 한다. 어느 방식을 써도 Worker 전체 SHA 주장을 서버가 독립 계산한 값으로 승격할 수 없다.

## 단위·비용·안전

- 최종 Java **12 PASS**, Python 소유권 **4 PASS**, 독립 compile 성공. 실제 실행 전 Java11개였고 이후 진단1개를 추가했다. manifest 음성은 순수 단위이며 실제 storage에 공격 요청을 보낸 것이 아니다.
- 단위는 응답 식별자 없음, 다른 owner·round·fingerprint·uploadId·size·SHA, part 재배열/비연속/누락 SHA/잘못된 크기/ETag·storage part 교체, 중복 pin 불변, full SHA 신뢰 주장 한계를 다룬다.
- run `a91c09d0b98743e3a3931c5c22668750` 단1회 **6.984초**, exit0. exit0는 허용 시나리오 실행 종료를 뜻하며 MP/권한까지 PASS한 것이 아니다.
- CPU1/RAM512MiB, `/data`96MiB+`/tmp`16MiB tmpfs, Java Xmx256MiB. 논리 테스트 데이터64MiB 목표와 tmpfs 메타데이터 여유112MiB 예약을 구분한다. 이전 설치 합산 제한을 다시 적용하지 않았다.
- 실제 요청 body11,665,408바이트(약11.12MiB), 끝 시점 `/data du`11,752KiB(약11.48MiB). body는 framing/XML/응답을 제외한 생성 본문이며 wire·물리 쓰기량이 아니다. 이미지/SDK 신규 다운로드0, 기존 cache 보존. CPU/RSS·물리 I/O·성능은 계측하지 않았다.
- 정확한 ID/issue/run/name/image 및 volume 없음 검사 후 **이번 컨테이너만** 회수했고 임시 키 파일도 삭제 확인됐다. 버킷·버전·미완료 MP는 해당 일회용 tmpfs와 함께 회수했다. 이는 운영 GC 정책이나 HELD 객체 자동 삭제가 아니다.
- 원본 run JSON·저장된 안전 evidence는 보존했다. URL/키/Authorization/개인 경로는 공개하지 않으며 Java 원문 stdout/stderr는 폐기하고 크기만 남겼다. 큰 사용자 원본/기존 컨테이너/DB/ignored 자료는 변경하지 않았다.

## #147/#148에 제안할 변경 (그 PR은 미수정)

1. 단일 PUT의 B는 **응답 versionId와 version-specific checksum/size 확인**을 통해 pin하는 경로를 후보로 남긴다. 응답 불명확은 latest로 추측하지 않고 HELD·같은 전송 정상 재요청으로 다룬다. 실제 DB/저널 내구성은 후속이다.
2. MP는 full SHA와 COMPOSITE, manifest의 storage 근거를 명시한다. ListParts checksum 의존은4.55 소스와 맞지 않을 수 있으므로 Complete 증거 기반 대안을 별도 검토한다. 단순 검사 생략은 하지 않는다.
3. **버전 삭제 권한·버전 보관/GC·기발급 URL**의 필수 검증이 BLOCKED이므로 B 기본안 채택은 보류한다. 재개하려면 이 범위가 허용되는 정상적인 검증 절차가 필요하며 차단을 우회하지 않는다.
4. C는 Worker가 final에 쓰거나 삭제할 수 없는 권한을 입증해야 한다. A의 full GET도 검증 후 해당 버전이 삭제되는 권한 구멍을 자동 해결하지 않는다. 안전한 권한과 최종 identity·DB 재검사는 B/C/A 모두 필요하다.
5. EXR 형식 검사를 Worker에 위임하는 것은 명시적 신뢰 모델 변경이다. 여기서는 synthetic 바이트만 사용했으며 실제 EXR·Blender·RenderGrid 안전을 주장하지 않는다.

## 재현 범위

```powershell
./gradlew.bat -p spikes/seaweedfs151 probeClasspath test --no-daemon
python scripts/test_verify_version_pin_151.py
# 정상 허가 기능만. 권한·삭제 BLOCKED 항목을 실행하는 코드가 아니다.
python scripts/verify_version_pin_151.py --run-id <새32자리소문자16진수>
```

실제 재실행은 자원·범위 승인을 먼저 확인해야 한다. 이번 작업에서는 진단 변경 뒤 실제 재실행하지 않았다. 문서 링크·JSON·허용 필드·원본 도구 hash·diff를 정적으로 확인하고 신규 Draft PR로 제출한다. #151 OPEN 유지, 병합하지 않는다.
