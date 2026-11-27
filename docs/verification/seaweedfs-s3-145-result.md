# SeaweedFS4.55 독립 S3 기능 검증 결과 (#145)

## 결론과 범위

2026-11-27 사용자가 공식 이미지와 SDK 설치를 승인하면서 종전 설치 포함512MiB 제한을 해제했다. 같은 브랜치·Draft PR에서 독립 Java SDK 검증을 추가했다. 테스트 데이터512MiB·실행15분 목표는 유지했다. 종전 [BLOCKED 사전 기록](seaweedfs-s3-145.md)과 evidence JSON은 실제 결과로 덮어쓰지 않았다.

**로컬 단일 SeaweedFS4.55에서 기본 S3·서명 PUT·Multipart·조건부 생성·체크섬 거부가 동작했다. 운영 RenderGrid에 통합할 가능성을 뒷받침하는 기능 smoke이며 통합/성능/보안 완성 검증은 아니다.** 운영 소스·Gradle 모듈·DB/API/Worker/Lease 정책은 변경하지 않았다. #145는 OPEN, PR은 Draft로 유지한다.

코드는 `spikes/seaweedfs145`의 독립 Gradle 프로젝트와 `scripts/verify_seaweedfs_s3_145.py`에 한정했다. 공식 이미지 외 S3 서버를 구현하거나 패치하지 않았다. SDK 재시도는0으로 명시해 수동 part 재전송과 구분했다. [sanitized 원시 결과](seaweedfs-s3-145-result.json)에 실제 코드·상태·해시를 보존한다.

## 환경과 비용

- SeaweedFS 공식 [4.55](https://github.com/seaweedfs/seaweedfs/releases/tag/4.55), Linux/amd64 digest `sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`. Apache2.0. digest 확인은 서명 검증을 뜻하지 않는다.
- AWS SDK v2 **2.59.10**: [공식 Maven 메타데이터](https://repo.maven.apache.org/maven2/software/amazon/awssdk/s3/maven-metadata.xml) 확인 후 BOM 고정. JDK21, 기존 Gradle9.8.2 wrapper 사용. UrlConnectionHttpClient, path-style, us-east-1, endpoint는 loopback 새 포트다.
- 새 UUID 컨테이너마다 CPU1, RAM768MiB, pids128, `/data` tmpfs256MiB와 `/tmp`16MiB, 새 버킷·임시 admin/reader 키를 사용했다. 공식 `mini`에서 volume.max1·volumeSizeLimit64MiB를 지정했다. 내부 관리 포트는 host에 게시하지 않았다. TLS·외부 공개 구성은 아니다.
- 이미지 pull12.140초, 압축 레이어290,789,622바이트, Docker image inspect reportedSize290,807,607바이트. reportedSize는 물리 디스크의 압축+해제+중복 캐시 총량이 아니다. runtime 의존성47개 jar 합15,618,152바이트도 신규 네트워크 다운로드/Gradle 전체 캐시 피크와 다르다. 실제 설치 피크는 미측정이다. 공식 이미지·SDK 캐시는 보존했다.
- 설치/개발은 실행 시간과 분리했다. 첫 Gradle compile13초에 아래 SDK builder 오류가 발생했고 수정 후9초 빌드 성공. null 진단 단위 재현6초·수정 빌드5초도 실제 S3 실험 시간이 아니다. 초 단위는 각 Gradle 출력이며 외부 stopwatch가 아니다.
- 실제 첫 run9.859초, 수정 후 run9.812초로 **누적19.671초**다. 성공 run의 논리 요청 body13,785,088바이트, `/data du`12,748KiB. body는 클라이언트가 생성한 요청 본문 합계이며 wire/재전송/디스크 쓰기량이 아니다. GET 응답과 SDK chunk framing은 포함하지 않는다. 두 run 누적 body 카운터13,887,488바이트이며 첫 counter의 서명 재요청8,192바이트 누락을 보수적으로 더하면13,895,680바이트다. 첫 증거는 수정하지 않았다.
- 실험 데이터는 메모리의32KiB 등 작은 랜덤 바이트와 Multipart5MiB+1MiB다. EXR/PNG 유효성이나 Blender 렌더를 검증한 실험이 아니다. 새 데이터 저장은 bounded tmpfs272MiB 및 작은 증거/argfile로 제한했다. 실제 물리 RAM·RSS·파일시스템 내구성·성능은 계측하지 않았다.

## 실제 API 결과

수정 후 한 run의 기록은 PASS18개, OBSERVED1개, NOT_TESTED1개다. 이는 API 호출 건수나 모든 S3 규격의 지원 범위가 아니다. 각 거부의 raw status/code는 JSON에 있으며 HEAD처럼 오류코드 없는 응답은 UNKNOWN으로 기록한다.

| 항목 | 실제 관측 | 판정 |
|---|---|---|
| bucket 생성/HEAD | SDK 요청 성공, HEAD200 | PASS |
| PUT→HEAD→GET | 32,768바이트·HEAD 길이/metadata와 GET SHA 대조 | PASS |
| 동일 key 덮어쓰기 | 다른 바이트 PUT 후 GET SHA 변경 | PASS 동작 관측, **불변성은 없음** |
| 기존 key 조건부 생성 | If-None-Match:* PUT412 PreconditionFailed, 이전 SHA 유지 | PASS |
| 삭제/HEAD | Delete 후 HEAD404 NoSuchKey | PASS |
| presigned PUT | 실제 HTTP200, GET SHA 대조 | PASS |
| 서명 key 변조 | URL 경로만 바꾼 요청403 | PASS. IAM prefix 정책과는 다름 |
| 서명 만료 | TTL2초, 약3.1초 후 요청403 | PASS. TTL 전 범위/clock skew 검증 아님 |
| wrong secret | HEAD403, SDK errorCode없음(UNKNOWN) | PASS 거부 |
| read-only 계정 쓰기 | 정상 HEAD 후 PUT403 AccessDenied | PASS. admin/reader 구분만 검증 |
| Multipart part 인증 실패 | wrong secret UploadPart403 SignatureDoesNotMatch | PASS. 실제 TCP 중단/전송 실패는 아님 |
| part 교체·완료 | part1 5MiB 후 바이트를 바꿔 같은 번호 재업로드, part2 1MiB 후 complete/GET SHA 일치 | PASS 수동 재전송 |
| abort/목록 | abort 후 ListMultipartUploads에서 없음, ListParts404 NoSuchUpload | PASS |
| 작은 동시 객체3개 | 각각 PUT/GET SHA 일치 | PASS. 성능 측정 아님 |
| 조건부 생성 경쟁2개 | 같은 key에서200 한 개·412 한 개 | PASS N=1 경쟁 |
| 정상 SHA256 checksum | 명시적 checksum PUT200, 응답/HEAD checksum 필드 존재, 별도 GET SHA 일치 | PASS |
| 잘못된 checksum | PUT400 BadDigest | PASS 거부. 모든 checksum 알고리즘/Multipart checksum 지원 주장은 아님 |
| abort/complete 경쟁 | abort204, complete404, GET없음, multipart 목록잔여없음 | OBSERVED N=1. 항상 abort가 이긴다는 보장 아님 |
| IAM prefix 정책 | 미구현·미실행 | NOT TESTED |

Multipart6,291,456바이트 SHA256은 `fb86fe8681ccdbd9f002664532e135fab15e4c69921859580e660506deaaf5af`, ETag는 `"5199ef2592eb1363968aa26ae351f315-2"`였다. **ETag와 SHA256은 다르다.** ETag를 MD5나 내용 무결성 증거로 일괄 취급하지 않는다. HEAD의 사용자 metadata 문자열도 자체로 서버 검증 증거가 아니다. 이번 정상 체크섬/BadDigest 결과와 GET SHA를 각각 구분했다.

## 개발 실패와 수정

1. presigner의 `serviceConfiguration`에 builder lambda를 쓴 첫 컴파일이 실패했다. 실제 SDK는 `S3Configuration` 객체를 요구해 수정했다. SDK 호환 실패와 서버 기능 미지원은 구분한다.
2. 첫 실제 run `a45090e08f914c1fbd48c5442c22dd7f`는 앞8개 결과를 기록한 뒤 Java exit1로 중단됐다. 원문 출력은 서명 URL/예외 내 비밀값 노출을 막기 위해 저장하지 않았고 정확한 최초 예외 타입은 **모른다**. 이를 서버 bug나 NPE 실측으로 단정하지 않는다.
3. 진단 코드가 null errorCode에서 NPE를 낼 수 있음을 순수 단위로 실패 재현했다. UNKNOWN 처리와 이후 exceptionType만의 진단을 추가했다. 수정 후 run `7fc87294c06d4817b181f485fd1c91da`는 HEAD403 UNKNOWN을 기록하며 전체 유한 시나리오를 완료했다. 재시도는 딱 한 번이며 처음 비용을 합산했다. 원본 run/evidence는 보존했다.

## 안전과 보존

기존 컨테이너·볼륨·DB·원본·다른 worktree는 사용/변경하지 않았다. 새 컨테이너의 정확한 ID·이름·run/issue/disposable 라벨·고정 이미지와 volume 없음 검사를 통과한 것만 회수했다. 두 run 모두 회수 성공, 임시 키 파일 삭제 성공이다. 이미지/SDK 캐시는 이후 공용 의존성이 될 수 있어 자동 삭제하지 않았다. 새 버킷과 객체는 해당 일회용 tmpfs 인스턴스와 함께 사라졌으며 **운영 객체 GC/삭제 정책을 만든 것이 아니다**.

공개 JSON에는 URL·키·토큰·개인 경로를 넣지 않았다. Java stdout/stderr 원문은 메모리 수신 후 폐기하며 크기만 기록한다. 이 방식의 진단 한계가 첫 run에 실제 나타났고, 다음 실패에는 안전한 예외 타입만 남기도록 했다. 증거는 선택한 허용 필드이며 네트워크 패킷 캡처나 원시 로그가 아니다.

## 검증·재현

독립 Java 안전4개와 Python 소유권4개 PASS. JSON 구문/허용 필드 검사, Git diff 검사 통과. RenderGrid 운영 테스트는 운영 코드를 바꾸지 않아 불필요하게 반복하지 않았다. 임의 endpoint/버킷은 CLI가 거부하며 SDK의 자동 retry는0이다. 실제 실험을 반복하려면 먼저 물리 여유와 Docker 준비 및 새 UUID를 확인한다.

```powershell
./gradlew.bat -p spikes/seaweedfs145 probeClasspath test --no-daemon
python scripts/test_verify_seaweedfs_s3_145.py
# 명시적으로 승인된 공식 이미지 한 개만 설치. 기존 자원 삭제/재기동은 하지 않는다.
docker pull --platform linux/amd64 chrislusf/seaweedfs@sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352
python scripts/verify_seaweedfs_s3_145.py --run-id <새32자리소문자16진수>
```

## 운영 연결 전에 결정할 사항

1. Attempt UUID key와 완료 후 쓰기 권한을 설계해야 한다. 조건부 생성은 관측됐지만 일반 admin PUT은 덮어쓸 수 있다. 이번 테스트가 객체 immutability를 보장하지 않는다.
2. presigned 발급 주체·TTL·허용 key/크기·Multipart uploadId의 복구 기록·권한과 중단/GC를 결정해야 한다. presigned key 변조 거부를 IAM prefix 검증으로 대체할 수 없다.
3. upload 완료와 DB Task 완료를 분리한다. 기존 #93의 candidate/check/adopt/stopped와 secret/fingerprint/round, Lease/Fencing·취소·소유권 검증을 유지해야 한다. 객체 존재나 HEAD metadata만으로 DB 완료하지 않는다. 업로드 뒤 DB 실패·중복 제출·기존 성공 우선·다운로드 인증을 후속 통합 설계에서 다룬다.
4. 프로세스/노드 재시작 내구성, 다중 노드, 외부 네트워크/TLS, 실제 전송 중 장애, 디스크 full, 큰 EXR 및 성능은 NOT TESTED다. 이번 기능 성공으로 공유 스토리지 성능이나 운영 신뢰성 우위를 주장하지 않는다.
