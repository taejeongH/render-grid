# SeaweedFS S3 독립 검증 사전 조사 (#145)

> 아래는 설치 승인 확대 **이전**의 사전 조사 기록이다. 이후 사용자가 공식 이미지·SDK 설치를 별도로 승인하여 검증을 재개했다. 최신 실제 결과는 [독립 S3 결과 보고서](seaweedfs-s3-145-result.md)를 따른다. 기존 사전 evidence와 비실행 계획 JSON은 당시 기록으로 보존한다.

## 현재 결과: 다운로드 전 BLOCKED

2026-11-27, 운영 통합 전에 공식 이미지와 자원 예산을 확인했다. 새 worktree와 브랜치만 만들었으며 이미지 pull, SDK 다운로드, 컨테이너 기동, S3 API 요청은 **실행하지 않았다**. 따라서 S3 기능 PASS는 0개다. 운영 Server/Worker/API/DB/설정과 기존 자료는 변경하지 않았다.

#145의 초기 추가 생성 상한512MiB 안에 설치와 실험을 모두 포함할 수 있는지 증명하지 못했다. 공식4.55의 Linux amd64 압축 레이어 합계만290,789,622바이트(약277.32MiB)다. 압축 해제 이미지, Docker 저장소의 압축 blob/스냅샷 중복 보관, SDK 의존성과 Gradle 캐시, 실행 중 데이터까지 합친 피크는 미확인이다. **총량이 초과했다고 실측한 것은 아니다. 안전 상한 충족을 확인할 수 없어 중단했다.**

디스크 여유가 충분한 것과 승인된 추가 생성 예산은 별개다. 기존 이미지를 지우거나, 다른 버전으로 내리거나, 비공식 이미지를 사용하거나, 직접 소형 이미지를 빌드해서 우회하지 않았다. 미검증 SDK CLI도 작성하지 않았다. 이 문서는 완료 보고가 아니라 재개 조건과 기능 검증 계획이다.

## 공식 근거와 고정 후보

| 항목 | 확인한 값·근거 |
|---|---|
| 릴리스 | [4.55](https://github.com/seaweedfs/seaweedfs/releases/tag/4.55), 공식 API의 published_at `2026-11-23T03:01:13Z` |
| 태그 객체 SHA | `a98c9e27185cf1003eca095761a39973c60734db` |
| 라이선스 | [4.55 LICENSE](https://github.com/seaweedfs/seaweedfs/blob/4.55/LICENSE): Apache License2.0 |
| 이미지 후보 | `docker.io/chrislusf/seaweedfs:4.55`, Linux amd64 manifest digest `sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352` |
| 이미지 확인 방식 | `docker manifest inspect --verbose`에서 amd64 Descriptor와 OCIManifest.layers만 확인. 레이어 blob은 받지 않음. digest는 플랫폼 manifest이며 multi-arch index와 구분 |
| 단일 인스턴스 | [4.55 Dockerfile](https://github.com/seaweedfs/seaweedfs/blob/4.55/docker/Dockerfile.go_build)의 기본 mini/dir 구성. 실제 옵션·기동은 아직 검증 안 함 |
| 공식 변형 | [4.55 배포 workflow](https://github.com/seaweedfs/seaweedfs/blob/4.55/.github/workflows/container_release_unified.yml): normal, large_disk, full, large_disk_full, rocksdb. 확인한 매트릭스에서 slim 전용 변형은 찾지 못함. 나머지 변형이 더 작다고 가정하지 않음 |
| 자격증명 예제 | [4.55 s3.json](https://github.com/seaweedfs/seaweedfs/blob/4.55/docker/compose/s3.json). 공식 예제의 고정 키를 복사해 쓰지 않고 재개 시 임시 키 생성 예정 |
| 이미지 서명 | [공식 Docker README](https://github.com/seaweedfs/seaweedfs/blob/4.55/docker/README.md)에 cosign 절차 존재. 이번에는 서명 검증 도구 다운로드/검증 미실행. digest 확인과 서명 검증은 다름 |

공식 [S3 API 표](https://github.com/seaweedfs/seaweedfs/wiki/Amazon-S3-API)는 Multipart create/upload/complete/abort/list를 지원한다고 설명한다. [조건부 연산 문서](https://github.com/seaweedfs/seaweedfs/wiki/S3-Conditional-Operations)는 If-Match/If-None-Match를 설명한다. Wiki는 변경 가능한 문서이므로 **4.55에서 직접 통과한 기능 목록으로 읽으면 안 된다**. 체크섬, 권한, 서명 만료, 조건부 경쟁은 고정 이미지 실측이 필요하다.

## 사전 자원 확인과 보존

읽기 전용 확인 당시 Docker29.1.2 Linux/amd64, 기존 컨테이너176개·볼륨139개·실행 중0개, 해당 SeaweedFS 로컬 이미지0개였다. 기존 자원은 기동/중단/삭제하지 않았다. C 여유23,101,513,728바이트, E 여유463,837,839,360바이트, 사용 가능 RAM 약38.2GiB였다. 이 값은 사전 표본이며 실행 시 다시 확인해야 한다.

| 비용 | 현재 근거 | 상태 |
|---|---|---|
| 이미지 네트워크 압축 레이어 | 290,789,622바이트 | manifest 관측, 실제 다운로드0 |
| 압축 해제 이미지·캐시 피크 | 알 수 없음 | 미측정 |
| SDK/Gradle 신규 의존성·캐시 | 버전/해결 전이라 알 수 없음 | 다운로드0 |
| 기능 입력·업로드 누적 제안 | 총64MiB 이내, Multipart5MiB+1MiB와 작은 객체 | 계획, 미생성 |
| 단일 인스턴스 저장소 제안 | 전용 tmpfs128MiB·컨테이너 RAM512MiB·CPU1 | 계획, 미기동 |
| 실제 검증 시간 | 0초 | 900초 상한 사용 전 중단 |

메타데이터 조회와 소형 문서 작성은 수행했지만 이미지/SDK 다운로드·실험 파일·버킷·자격증명·컨테이너는 생성하지 않았다. 원격 manifest JSON 전송과 실제 레이어 다운로드를 혼동하지 않는다. 새 실험 자원이 없어 회수할 컨테이너·볼륨도 없다.

## 재개 시 필요한 결정

1. **추천: 설치 예산과 실행 데이터 예산을 분리 승인.** 공식 이미지와 SDK 설치를 별도 상한으로 정하고, 실제 기능 데이터는512MiB·15분 이내로 유지한다. 예를 들어 설치2GiB는 *미측정 제안*일 뿐 충분함을 보장하지 않는다. 승인 후에도 다운로드/해제 피크를 확인하고 초과 전에 멈추는 절차가 필요하다.
2. 기존 총512MiB를 유지한다면 BLOCKED 유지. 동일 버전 공식 소형 배포가 확인되거나 설치 피크를 신뢰할 수 있게 산정한 뒤 다시 판단한다. 비공식/직접 빌드/버전 변경은 이번에 선택하지 않는다.

아래 계획과 [비실행 설정 초안](seaweedfs-s3-145-plan.json)은 새 자원 예산 승인 전 실행 허가나 실행 스크립트가 아니다.

## 최소 기능 검증 계획

독립 Java AWS SDK v2 CLI를 별도 디렉터리에 두고 운영 Gradle 모듈은 바꾸지 않는다. 정확한 SDK 버전은 공식 Maven 메타데이터 확인 후 고정한다. endpoint는 새 loopback 포트, region은 테스트용 고정값, path-style을 명시한다. 자격증명은 새 임시 파일/환경에만 두고 SDK 디버그 로그·URL 원문·전체 예외 응답을 공개하지 않는다. CLI는 응답코드/오류코드/크기/SHA/ETag 등 허용 필드만 기록한다.

| 검증 | 방법·기대 근거 | 지금 결과 |
|---|---|---|
| bucket/기본 객체 | 전용 버킷 생성·HEAD, 고유 key PUT→HEAD→GET SHA/길이 대조→DELETE·HEAD404 | BLOCKED |
| 같은 key/조건부 | 다른 바이트 덮어쓰기 관측, If-None-Match:* 재쓰기 및 작은 동시 create 비교, 실패 후 원본 SHA 재확인 | BLOCKED |
| presigned PUT | URL을 로그 없이 사용, GET SHA/길이 검증, wrong-secret·실제 만료 후 동일 URL 거부 확인 | BLOCKED |
| Multipart | create→5MiB part1+1MiB 최종part→complete→GET SHA, part ETag와 최종 ETag 보존 | BLOCKED |
| part 오류·재전송 | 존재하지 않는 uploadId 오류와 정상 part 재업로드를 구분. 같은 part 번호를 새 바이트로 교체하고 최종 조합 SHA 검증 | BLOCKED |
| abort/경쟁 | 작은 별도 upload의 abort→list 잔여 확인, complete/abort 경쟁1회 후 GET/list 상태 기록. 무한 retry 없음 | BLOCKED |
| 권한·key 경계 | 임시 read-only 계정 write 거부, 잘못된 secret, 허용된 key/prefix 밖 쓰기 거부가 실제 설정으로 가능한지 확인 | BLOCKED |
| checksum/metadata | 명시적 SHA256 checksum 정상/오류 요청, HEAD/GET의 checksum 필드 및 user metadata 비교. 저장된 문자열과 서버 검증을 구분 | BLOCKED |
| 동시성 | 독립 객체2~3개 PUT/GET SHA 검증. 성능 벤치마크 아님 | BLOCKED |

Multipart part 최소5MiB(마지막 제외)는 [AWS 공식 Multipart 한도](https://docs.aws.amazon.com/AmazonS3/latest/userguide/qfacts.html)를 따른다. API 규격을 줄여 억지 통과시키지 않는다. ETag는 전체 객체 SHA256이 아니며, metadata의 sha256 문자열만으로 서버 검증 또는 불변성을 주장하지 않는다.

검증 전에 새 UUID/run 라벨·정확한 컨테이너 ID·loopback 포트·독립 tmpfs/root와 전체 예산을 확인한다. cleanup은 해당 ID/라벨/마운트 소유권이 모두 맞는 자원에만 수행한다. 기존 자원은 손대지 않는다. 테스트 실패는 원본 상태와 최소 증거를 남기며 임의 반복하지 않는다. 기능 미지원은 UNSUPPORTED, 미실행은 BLOCKED/NOT TESTED로 구분한다.

## 운영 연결 전 남은 질문

- Attempt별 UUID key만으로 덮어쓰기가 금지되지는 않는다. Worker 권한 범위, 조건부 게시, 확정 후 쓰기 금지 수단을 먼저 결정해야 한다.
- S3 upload 완료와 RenderGrid Task 완료는 다르다. 기존 #93의 secret/fingerprint/round/stopped, Lease/Fencing·소유권·취소 검증과 DB 확정은 유지해야 한다. 파일/객체 존재만으로 완료하지 않는다.
- presigned 발급 주체·TTL·최대 크기, multipart uploadId 보관/재시도, SHA 검증 책임, 실패 객체 보존/GC와 삭제 정합성, 다운로드 인증 경로는 운영 통합 단계의 별도 설계다. 이번에는 결정하거나 구현하지 않았다.

이번 변경은 문서와 sanitized 사전 증거만 포함한다. Java 컴파일·단위/API/통합 테스트는 SDK와 실행 도구를 만들지 않아 미실행이다. JSON 구문 및 Git diff 검사는 수행한다. #145는 OPEN, PR은 Draft로 유지한다.
