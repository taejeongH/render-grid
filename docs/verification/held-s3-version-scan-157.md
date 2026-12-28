# HELD 지연 도착 버전 탐색기 (#157 후속, #219)

[#217 쓰기 실험](seaweedfs-writers-217.md)에서는 서명이 만료된 뒤 이미 시작한 쓰기가 성공했다.
이 CLI는 실행할 때마다 일부 버전을 관측한다. 만료 시각이나 빈 목록, 404는 종료 근거가 아니다.
모든 JSONL 행은 `state=HELD`와 `canDelete=false`를 유지한다. 스케줄러와 GC는 없다.

## 실행 준비와 권한

아래는 승인된 별도 환경에서 실행할 때의 예시다. 이번 실측은 임시 의존성과 신규 격리 인스턴스만 사용했다.

- PostgreSQL 전용 계정에 연결과 해당 스키마 사용 권한을 부여한다. `result_transfer`와
  `held_result_transfer`, `render_output`에 대한 SELECT만 필요하다. 신뢰하는 스키마로 search_path를 제한한다.
  전송 행 전체를 JSON으로 읽으므로 일부 열만 허용하면 실패할 수 있다.
- S3에는 버킷의 `s3:ListBucketVersions`와 해당 객체의 `s3:GetObjectVersion`이 필요하다.
  가능한 경우 목록 prefix와 객체 범위를 `attempt-results/` 아래로 제한한다.
  버전 읽기 권한으로 본문 접근도 가능할 수 있다. 도구가 보내는 요청은 ListObjectVersions와
  VersionId를 지정한 HeadObject뿐이다. 암호화나 호환 저장소 제약으로 체크섬 조회가 거부될 수 있다.
  최신 버전으로 대체하거나 권한을 확대하지 않는다.
- 실행 프로세스에 전용 `HELD_DSN`, `HELD_ACCESS_KEY`, `HELD_SECRET_KEY`를 주입한다.
  임시 키이면 `HELD_SESSION_TOKEN`도 제공한다. 비밀값을 인자나 저장소에 기록하지 않는다.
  신뢰하는 endpoint와 TLS 설정을 사용한다. endpoint는 서버의 URI.normalize() 결과를 그대로 사용한다.
  경로의 중복 슬래시와 점 세그먼트는 거부한다. 끝 슬래시 유무는 fingerprint에 영향을 준다.
- 환경마다 고유한 `--environment`와 전용 로컬 파일 경로를 지정한다. 디렉터리를 미리 만들고
  해당 계정만 읽고 쓰도록 제한한다. SQLite에는 UUID와 키 및 버전 marker 원문이 들어간다.
  JSONL의 해시도 실행 간 연결이 가능하므로 보호한다.

```text
python -m pip install -r scripts/requirements-held-scan.txt
python -B scripts/scan_held_s3_versions.py --environment isolated-1 --state private/held.sqlite --endpoint https://storage.example.invalid/ --region test-1 --bucket example-results
```

같은 인자로 다시 실행하면 이어서 조회한다. 정상 종료는 0이다. 대상 오류가 있으면 1,
진행 파일이나 초기화 등 실행 자체의 오류는 2다. 표준 출력의 JSONL을 보관할 때는 파일을 덮어쓰지 않는다.
`SCAN`에서 `transferHash`로 전송을 구분한다. `observations`의 `locatorFingerprint`는
[기존 진단](held-s3-gc-readiness-159.md)과 같은 bucket/key/version 튜플의 SHA-256이다.
`inEvidence`는 기존 버전 근거에 등장했는지 나타낸다. false만으로 이번에 생성됐다고 판단할 수 없다.
원문 URL과 위치, 응답 본문, 오류 문자열은 출력하지 않는다. `SUMMARY`는 이번 실행의 대상 수와 실패 수,
전송 직전 차감한 LIST 및 HEAD 횟수를 표시한다. 같은 관측이 여러 번 출력될 수 있다.

## 조회와 보호 판단

1. psycopg의 읽기 전용 autocommit으로 원본 HELD와 삭제 인계 HELD를 UUID 순서로 각각 읽는다.
   두 목록의 다음 차례를 번갈아 저장한다. 끝에 도달하면 처음으로 돌아가 앞쪽에 삽입된 행을 찾는다.
   한 실행에서 같은 전송 ID는 한 번만 선택한다. 대기 행을 살피는 범위는 목록별 최대
   `max(100, 4 × targets)`개다. 모두 대기 중이면 다음 실행에서 그 뒤를 확인한다.
2. 원본과 인계가 충돌하거나 대상이 불명확하면 S3 요청을 생략한다.
   S3PutGateway와 같이 정규 endpoint, region, bucket을 줄바꿈 하나씩으로 연결한 UTF-8의 SHA-256을 대조한다.
   키는 `attempt-results/{attempt_id}/transfers/{전송 UUID}`와 완전히 같아야 한다.
3. DB 트랜잭션이 끝난 상태에서 해당 키를 Prefix로 조회한다. 접두사만 같은 다른 키는 제외한다.
   삭제 마커와 비어 있거나 `null`인 버전은 HEAD하지 않는다. HEAD 응답 버전도 대조한다.
   SHA-256 FULL_OBJECT와 COMPOSITE의 형식, 타입 미제공, 누락, 잘못된 값을 구별한다.
   형식 검사는 내용이나 소유권을 증명하지 않는다. COMPOSITE를 파일 전체 SHA로 해석하지 않는다.
4. 조회 묶음 뒤 새 읽기 전용 REPEATABLE READ 트랜잭션에서 인계와 참조를 다시 읽는다.
   관측한 버전과 조회 전후 기존 근거의 버전을 대상으로 별도 exact Output 조회를 한다.
   일치하면 소유권 충돌보다 먼저 PROTECTED로 표시한다. 다른 버전까지 일치한 것으로 표시하지 않는다.
   원본이 남아 있는 경우를 포함해 live transfer도 보수적으로 보호한다.
   이 판단은 조회 시점에만 유효하며 S3와 DB 사이의 원자성을 보장하지 않는다.
5. `existingEvidence`에는 유효한 삭제 인계의 기존 v1 projection에 대한 #215 결과만 넣는다.
   원본 HELD에 인계 행을 만들거나 새 HEAD를 receipt로 합성하지 않는다.
   COMPLETING 중 Complete 응답을 잃은 경우 버전이 보여도 성공이나 소유권을 확정하지 않는다.
   입력 256 KiB 또는 참조 목록별 256개를 넘으면 `PROJECTION_LIMIT`으로 분류를 생략한다.
   크기 범위 안에서 기존 진단기가 거부하는 손상 TEXT는 원문 그대로 진단한다.
   PostgreSQL이 거부한 TEXT를 Python이 객체로 읽는 경우에는 손상 근거 채택을 막기 위해
   `diagnosticSkipped=INVALID_MULTIPART_RECEIPT`로 표시한다. 두 경로 모두 live exact 보호를 유지한다.
   상한 확인용 257번째 행을 포함해 잘라낸 목록을 진단기에 넘기지 않는다.
   PostgreSQL에서 JSON 텍스트 자체가 너무 크면 탐색용 필드만 읽는다. 이 경우에도 exact 조회는 독립적이다.

## 예산과 재개

| 인자 | 기본값 | 의미 |
| --- | ---: | --- |
| --seconds | 60 | 실행 시간 목표(초) |
| --targets | 20 | 실행당 대상 수 |
| --lists / --heads | 20 / 100 | 실행당 전송 시도 상한 |
| --target-lists / --target-heads | 1 / 5 | 대상당 전송 시도 상한 |
| --page-size | 25 | LIST MaxKeys, 최대 1000 |
| --interval | 900 | 정상 대상의 다음 조회 가능 간격(초) |
| --max-mib | 64 | 로컬 SQLite 본체 상한(MiB) |

SDK 연결 제한은 2초, 응답 읽기 제한은 5초다. 표준 재시도는 최대 한 번이다.
전송 직전에 재시도도 같은 한도에서 차감하므로 기본 LIST 한도 1에서는 두 번째 전송이 차단된다.
DB 연결은 2초, 문장별 제한은 5초로 요청한다. 60초는 강제 종료 시각이 아니다.
DNS와 SDK 대기, 진행 중인 요청, 참조 재조회, 로컬 파일 동기화가 남아 있으면 초과할 수 있다.
15분은 실행 예약이나 발견 시간 보장이 아니다. 오류 대상은 1분부터 두 배씩 최대 1시간까지 지연한다.
HEAD 실패는 기록 후 다음 항목으로 넘어가며 다음 순회에서 다시 시도한다.

- 다음 키와 버전 marker를 미처리 목록과 같은 SQLite 트랜잭션에 저장한 뒤 HEAD를 시작한다.
  재조회와 출력이 끝나야 처리한 항목을 제거한다. 중단 시 일부 항목을 다시 관측할 수 있다.
  첫 페이지 다음에는 후속 페이지를 진행하고 이후 첫 페이지 재방문과 후속 페이지를 교대로 처리한다.
  재방문은 본 순회의 marker를 변경하지 않는다. 후속 LIST 실패 시에도 첫 페이지를 재시도한다.
  유한하고 안정된 목록과 유효한 marker, 반복 실행 및 조회 성공을 전제로 전체를 순회한다.
  목록이 계속 바뀌거나 marker가 영구 거부되면 모든 버전의 관측을 보장할 수 없다.
- 같은 파일을 SQLite 독점 잠금으로 보호한다. 다른 파일이나 다른 호스트에서의 중복 실행은 막지 못한다.
  환경과 저장 대상, DB 호스트와 포트, 데이터베이스와 사용자 식별을 확인한다.
  손상이나 환경 불일치, 공간 부족 시 자동 초기화나 기록 축출 없이 중단한다.
  실행을 멈추고 원본과 저널을 보존한 뒤 경로와 환경을 확인한다. 용량 부족은 여유 공간을 확보하고
  같은 파일의 상한을 늘려 재개할 수 있다. 복구할 수 없는 파일은 별도 보존하고 새 경로에서 처음부터 조회한다.
  64 MiB는 이 도구의 기본값이며 SQLite 저널과 출력 로그 공간은 별도로 필요하다.

## 비교 결과 해석

`observations[].comparison`은 HEAD 응답과 최신 소유 근거를 비교한 사유 목록이다.
HEAD할 수 없었거나 응답 버전이 다르면 null이다. 빈 배열은 수행한 비교에서 차이를 발견하지 못했다는 뜻이다.
파일 내용의 동일성이나 쓰기 종료를 증명하지 않는다. 기존 진단과 독립적이며 정확한 live 참조 보호가 우선한다.

- `NO_SAME_VERSION_EVIDENCE`이면 다른 버전의 크기와 SHA를 적용하지 않는다.
  같은 버전에 한해 expected_size와 PUT 관측 크기, 완료된 파트들의 크기 합 등을 확인한다.
  `SIZE_MISSING`은 HEAD 크기 누락, `SIZE_EVIDENCE_MISSING`은 저장된 근거 부족,
  `SIZE_CONFLICT`는 크기 차이다.
- `TYPE_UNSPECIFIED`는 SHA 상태와 독립적이다. `SHA_MISSING`, `SHA_EMPTY`,
  `SHA_ENCODING_INVALID`, `SHA_LENGTH_INVALID`를 구분한다.
  타입이 양쪽 모두 없는 PUT은 저장된 SHA 바이트만 대조하고 FULL_OBJECT로 승격하지 않는다.
  `TYPE_CONFLICT`, `SHA_CONFLICT`, `PART_COUNT_CONFLICT`는 서로 다른 충돌이다.
  `CHECKSUM_NOT_COMPARABLE`은 대조 불가다. COMPOSITE를 Worker whole SHA와 비교하지 않는다.
- 조회 도중 목적이나 입력 fingerprint가 달라지면 소유권을 UNRESOLVED로 표시한다.
  예상 크기, 형식, Worker whole SHA, 전송 모드, Multipart upload ID도 같은 기준을 적용한다.
  지연 receipt가 추가된 사실 자체는 충돌로 판단하지 않는다.
- 탐색용 축약 SQL에서 64 KiB를 넘는 Multipart receipt 본문은 제외한다. PostgreSQL에서
  COMPLETE 버전과 제한된 크기의 체크섬 필드, 파트 수와 유효한 크기 합계를 별도 추출한다.
  축약 결과를 receipt나 #215 입력으로 사용하지 않는다. 전체 인계 projection 상한은 그대로다.

## 순환 감지와 로컬 파일 복구

본 순회에서는 두 marker의 조합을 해시해 최근 64개를 보관한다. 더 긴 순환은 별도 기준 해시 하나를
1, 2, 4, 8, …개 간격으로 갱신하면서 감지한다. 이력과 진행 위치는 재시작 후에도 유지한다.
같은 위치가 반복되거나 잘린 페이지에서 진행하지 못하면 `MARKER_NO_PROGRESS`와
`walk=INCOMPLETE`를 기록하고 해당 실행을 실패로 집계한다. 이후 첫 페이지에서 새 순회를 시작한다.
`PREVIEW`는 첫 페이지 재방문이다. 본 순회의 이력에 섞지 않으며 후속 페이지의 오류 지연도 초기화하지 않는다.
`CONTINUING`은 남은 항목이나 후속 페이지가 있다는 뜻이다. `END`는 해당 키 구간의 끝에 도달했다는 뜻이다.
동시 변경이 있는 저장소에서 누락 없는 시점 스냅샷을 보장하지 않는다.

빈 경로와 `:memory:`, SQLite URI는 사용하지 않는다. 존재하지 않는 새 파일 경로를 지정한다.
초기화 중 공간이나 권한 문제로 빈 파일이나 테이블이 없는 파일이 남으면 기존 파일로 인식해 중단한다.
동일 파일을 사용하는 실행이 끝났는지 확인하고 파일과 저널을 함께 보존한다. 상위 디렉터리 권한과
여유 공간을 복구한 뒤 유효한 진행 파일은 그대로 재개한다. 초기화되지 않은 파일은 덮어쓰지 않고
다른 새 경로로 시작한다. 이때 이전 관측이 반복될 수 있다.

## 대역 및 SQLite 회귀

기준 HEAD `17076be03bb71e3d2cc8fa34a3ba1117a4de45b0`에서 Python 3.12.1로 실행했다.

```text
python -B -X utf8 -m unittest discover -s scripts -p "test_*held_s3*.py"
```

| 대상 | 통과/실행 | 실패 및 오류 | 건너뜀 |
| --- | ---: | ---: | ---: |
| 탐색기 기존 31개와 HOLD 회귀 11개 | 42/42 | 0 | 0 |
| 기존 진단기 전체 | 39/39 | 0 | 0 |
| 합계 | 81/81 | 0 | 0 |

111개 버전 순회와 후발 삽입, 잠금 충돌, 재시작, 손상, 공간 상한, 오류 편중과 예산을 검증했다.
추가 회귀는 크기와 체크섬 대조, 인계 충돌, A→B→A와 A→B→C→A, 100개 marker 순환,
진행 불능, 재방문 간 오류 지연, 비영속 경로와 초기화 실패를 포함한다.
첫 회귀에서 순환 대역이 LIST 예산을 차감하지 않아 1건 실패했다. 대역 수정 후 통과했다.

## 격리 실측

Python 3.14.8, boto3 1.45.8, botocore 1.45.8, psycopg 3.3.11을 사용했다.
아래 검증은 위 81개와 별개다. 전용 임시 Python 환경에 의존성을 설치하고 로컬 Docker 엔진에
아래 두 이미지 ID가 있는 상태에서 저장소 루트에서 한 번씩 순서대로 실행한다.

```text
python -m pip install "boto3==1.45.8" "botocore==1.45.8" "psycopg[binary]==3.3.11"
python -B -X utf8 scripts/verify_held_s3_scan_219.py http
python -B -X utf8 scripts/verify_held_s3_scan_219.py postgres
python -B -X utf8 scripts/verify_held_s3_scan_219.py weed
```

검증 스크립트는 로컬 루프백과 임시 키만 사용한다. Docker는 고정 ID와 `--pull=never`를 사용한다.
fixture 작성자와 탐색기 읽기 계정을 분리했다. 데이터는 tmpfs에 두고 호스트 볼륨은 연결하지 않았다.
탐색기에는 원격 쓰기 권한을 부여하지 않았다.

### 실제 SDK와 루프백 HTTP

서버 수신 횟수와 SDK 전송 직전 계수가 13개 시나리오 모두 일치했다. 오류 결과는 의도한 실패를 확인한 것이다.

| 주입 조건 | LIST 수 | HEAD 수 | 탐색기 결과 |
| --- | ---: | ---: | --- |
| LIST 503 후 200, 한도 1 / 2 | 1 / 2 | 0 / 1 | 실패 / 성공 |
| HEAD 503 후 200, 한도 1 / 2 | 1 / 1 | 1 / 2 | 실패 / 성공 |
| LIST 403, 404, 5.5초 지연, 연결 종료 | 각 1 | 각 0 | 실패 |
| HEAD 403, 404, 5.5초 지연, 연결 종료, 버전 불일치 | 각 1 | 각 1 | 실패 |

오류 본문과 요청 ID에 합성 비밀값을 넣었다. JSONL에 이 값과 키, 위치, 원문 버전이 없음을 확인했다.

### PostgreSQL 18.6

이미지 ID `sha256:3a4264520e121176619f54ff867d12774bc81e95e7b84db58d63bccdb6144b81`.
실제 V1~V21 SQL을 순차 적용했다. 읽기 전용 연결로 UUID 탐색과 JSONB, 빈 배열 및 다른 버전 제외를 확인했다.
400,000자 패딩이 있는 receipt를 넣고 원본과 인계 모두 탐색 결과가 4 KiB 미만임을 확인했다.
관측 버전 배열이 비어 있어도 저장된 COMPLETE 버전의 정확한 Output을 보호했다.
루프백 HEAD 응답을 기다리는 동안 별도 연결에서 인계했다. 두 경우 모두 pg_stat_activity에서
탐색기 연결은 idle이고 xact_start가 null이었다. 롤백하면 ORIGINAL과 liveExact=true,
커밋하면 MOVED와 liveExact=false였다. 큰 인계의 기존 진단은 PROJECTION_LIMIT으로 생략했다.

### SeaweedFS 4.55 a98c9e271 linux amd64

이미지 ID `sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`.
버전 활성화 확인 후 PUT과 단일 파트 Multipart 완료 객체를 생성했다. 유사 prefix도 추가했다.
fixture에서 VersionId 없이 삭제 마커만 생성했다. 실제 버전 삭제는 호출하지 않았다.
첫 조회 뒤 PUT을 추가하고 매번 SQLite와 SDK 클라이언트를 다시 열어 관측 버전 해시 집합을 대조했다.

| MaxKeys | 실행 | 두 marker를 보낸 요청 | 기대/관측 | 고유 HEAD |
| --- | ---: | ---: | ---: | ---: |
| 1 | 8 | 4 | 5/5 | 4 |
| 2 | 6 | 2 | 6/6 | 5 |

첫 실측은 MaxKeys 2에서 실행당 출력이 한 행이라는 검증 코드 가정 때문에 중단됐다.
미처리 항목과 새 페이지가 별도 행으로 나오는 경우를 포함해 전체 행을 합산한 뒤 새 인스턴스에서 통과했다.

### 자원 회수와 한계

`rendergrid-issue219-` 전용 컨테이너만 대상으로 생성 직후와 제거 전에 ID, 이미지, 이름, 라벨과
tmpfs 마운트를 검사했다. 각 실행을 끝낸 후 컨테이너를 중지하고 제거했다.

| 구분 | 이름 접미사 | 컨테이너 ID 앞 12자 |
| --- | --- | --- |
| PostgreSQL 최초 / 축약 SQL 보강 후 | 027de3cf2813 / 23aab2cd3e5d | 12a402af48a1 / 4c9ea403e6c6 |
| SeaweedFS 최초 / 검증 코드 수정 후 / 최종 | 25a6da2cac25 / 2ad3f70acc58 / d264ed736724 | a2ec91c6e81b / f2a107427fad / 815e8e5eda2f |

다섯 ID를 다시 확인한 결과 잔여 0개였다. 임시 SDK 설치 폴더도 제거하고 부재를 확인했다.
기존 이미지는 보존했다. 로컬 Docker Desktop은 검증을 위해 시작했으며 공용 엔진을 종료하지 않았다.

위 개별 검증에서 차단되거나 건너뛴 요청 항목은 없다. PostgreSQL 검증의 S3 응답은 루프백 대역이고
SeaweedFS 검증의 DB는 대역이다. 두 실제 서비스를 한꺼번에 연결한 실행과 운영 권한,
다중 호스트 잠금, 물리 디스크 고갈, 전원 장애는 검증하지 않았다. 회수된 인스턴스의 원본 데이터나
자격 증명은 보존하지 않았다. 삭제 허용이나 GC 정책은 변경하지 않았다.

## #219 P2 재검증과 두 서비스 동시 연결

기준 HEAD는 위와 같다. Python 3.12.1에서 위 실측과 같은 SDK 버전을 사용했다.
전용 임시 환경에 위 고정 버전을 설치한다. 위 두 로컬 이미지 ID를 확인하고 저장소 루트에서 실행한다.
검증기는 실행마다 새 이름과 라벨을 생성한다. 기존 DB나 버킷의 접속 정보는 입력하지 않는다.

```text
python -B -X utf8 -m unittest discover -s scripts -p "test_*held_s3*.py"
python -B -X utf8 scripts/verify_held_s3_scan_219.py http
python -B -X utf8 scripts/verify_held_s3_scan_219.py postgres
python -B -X utf8 scripts/verify_held_s3_scan_219.py joint
```

기존 81개와 신규 8개가 모두 통과했다. 실패와 오류, 건너뜀은 각각 0개다.
HTTP 오류 주입 13건은 별도로 기대한 종료 상태와 실제 전송 횟수가 일치했다.
신규 단위 테스트 중 3개는 축약 합계와 COMPOSITE 경계, 장주기 순환을 다룬다.
나머지 5개는 Docker 명령 대역으로 회수 실패 경로를 검사한다.

### 경계와 손상 근거

- 원본 TEXT를 JSONB로 변환할 수 있는지 `pg_input_is_valid`로 먼저 검사한다.
  그다음 중첩된 키까지 유일한 객체인지 확인한다. 축약 시 JSON으로 읽어 소수와 정수를 구분한다.
  유효하지 않은 영수증은 버전 근거에서 제외하고 LIST에서 확인한 버전의 live 조회를 계속한다.
- COMPLETE의 versionId가 HEAD와 같을 때만 합계를 비교한다. 기존 진단기의 파트 크기 기준을 적용한다.
  1~10,000개 파트가 모두 양의 정수 크기이고 각 5 GiB 이하일 때만 합산한다.
  계산할 수 없으면 expected_size가 있어도 `SIZE_EVIDENCE_MISSING`을 표시한다.
  축약 SQL은 전체 인계 진단의 256 KiB 상한을 바꾸지 않는다.
- 실제 PostgreSQL에서 65,535 / 65,536 / 65,537 / 300,000바이트 각각 7건을 확인했다.
  1+2바이트를 3바이트와 비교하면 충돌이 없고 1바이트와 비교하면 `SIZE_CONFLICT`였다.
  불리언, 0, 문자열, 소수, null, 상한 초과는 근거 부족이었다. 다른 버전에 합계를 적용하지 않았다.
  64 KiB를 넘은 원본의 축약 결과는 4 KiB 미만이었다. 300,000자 패딩이 있는 인계 원본과
  지연 영수증도 각각 4 KiB 미만으로 읽었고 합계 3과 충돌을 확인했다.
- 중첩 중복 키, 잘린 JSON, 이스케이프된 U+0000, JSONB 숫자 범위 초과를 각각 작은 TEXT와
  큰 TEXT로 검증했다. 8건 모두 손상 근거를 배제하고 정확한 출력 참조를 찾았다.
- COMPOSITE 접미사 1, 9999, 10000은 유효했다. 0, 00, 01, 10001, 99999, 100000은 거부했다.
  별도 PartsCount에도 정수 범위를 적용했다. 67개 marker 순환 도중 매 실행 SQLite를 닫고 다시 열었다.
  최근 이력 64개를 넘어도 `MARKER_NO_PROGRESS`와 `INCOMPLETE`를 기록하고 다음 순회에서 후발 버전을 찾았다.

### joint 결과

PostgreSQL 18.6에 V1~V21을 적용한 상태에서 SeaweedFS 4.55 버전 버킷을 함께 실행했다.
fixture는 postgres와 전용 작성자 키로 준비했다. 탐색기는 세 테이블 SELECT 역할과 Read/List 키를 사용했다.
각 CLI 프로세스가 psycopg와 boto3로 두 실제 서비스에 동시에 연결했다. 모든 출력에서 HELD와
`canDelete=false`를 확인했다. 이 실행에서는 삭제 마커도 생성하지 않았다.

| 상황 | 기대 | 관측 |
| --- | --- | --- |
| PUT 1바이트 | 크기와 SHA 일치 | 충돌 없음. HEAD 타입 미제공으로 TYPE_UNSPECIFIED와 TYPE_EVIDENCE_MISSING 유지 |
| PUT 저장 근거 변경 | 크기와 SHA 충돌 | SIZE_CONFLICT와 SHA_CONFLICT |
| Multipart 9바이트 한 파트 | SHA-256 COMPOSITE와 합계 일치 | COMPOSITE, 차이 없음 |
| 300,000바이트 영수증의 파트 크기와 SHA 변경 | expected_size가 맞아도 충돌 | SIZE_CONFLICT와 SHA_CONFLICT |
| 중첩 중복 키, 손상 JSON, U+0000 | 근거 불명이어도 live 우선 | 3건 모두 NO_SAME_VERSION_EVIDENCE와 PROTECTED, 사유 LIVE_EXACT_OUTPUT_REFERENCE |
| MaxKeys 1, 첫 실행 뒤 PUT 추가 | 새 프로세스에서 진행 파일 재사용 | CLI 6회, 기대한 버전 해시 3개 중 3개 관측 |
| 인계 롤백 | 기존 참조 보호 | ORIGINAL, liveExact=true, PROTECTED |
| 인계 커밋 | 참조 소멸 후 보류 | MOVED, liveExact=false, BLOCKED |

인계 두 건은 동일 프로세스에서 CLI 진입점에 실제 SDK의 after-call.s3.HeadObject 관측 훅을 연결했다.
응답을 수신하고 탐색기에 반환하기 전에 별도 DB 연결로 인계했다. 두 경우 모두 pg_stat_activity에서
탐색기 연결 하나가 idle이고 xact_start가 null이었다. 실제 네트워크 전송 도중의 경합은 재현하지 않았다.
앞의 개별 PostgreSQL 실측에서만 루프백 응답을 지연해 대기 중 인계를 검사했다.
실제 다중 파트 전송, 운영 권한, 강제 프로세스 종료 복구는 이번 합동 검증 범위에 포함하지 않았다.

### 회수 기록

생성 전부터 finally로 보호한다. 생성 응답이 유실되면 실행 이름과 라벨로 전체 ID를 다시 찾는다.
회수 전에는 전체 ID와 이미지, 이름, 라벨이 일치해야 한다. 마운트 부적합은 시작을 막지만 소유권 확인을
통과한 컨테이너는 회수한다. 대역에서 일시적 inspect 실패 후 재확인과 회수를 검증했다.
지속적인 검사 실패, 라벨 불일치, 중지 실패 시에는 강제 제거하지 않고 보존을 보고했다.
원래 오류와 정리 오류가 함께 발생하면 두 오류를 예외 그룹에 남겼다.

아래 이름의 공통 접두사는 `rendergrid-issue219-`다. ID는 앞 12자리다.

| 실행 | PostgreSQL 이름 뒷부분 / ID | SeaweedFS 이름 뒷부분 / ID | 결과 |
| --- | --- | --- | --- |
| PostgreSQL 1차 | 73d96fa4390d / d7331d20c0d1 | 해당 없음 | 통과 |
| 합동 1차 | 032b016fc5b2 / ba1c3edb7a34 | d35657ce4ab6 / 2f913355f8ed | fixture의 V21 제약 위반으로 중단 |
| 합동 2차 | b72598fa51d1 / 0dea5e941ff8 | ccc82d6a56c9 / 1c52bda850c8 | 통과 |
| PostgreSQL 최종 | 1d27ff0a550b / a1eb9dfd0605 | 해당 없음 | 통과 |
| 합동 최종 | e0a6c7b65953 / 01f10d09ecee | 0420b9153eb5 / 6904516a17c9 | 통과 |

첫 합동 실행의 COMPOSITE 출력에 PUT 증명 유형이 남아 있었다. fixture에서 V21의
`TRUSTED_WORKER_MULTIPART`를 지정한 뒤 새 환경에서 재검증했다. 실패한 실행을 포함해 전용 컨테이너
8개 모두 제거 후 각 ID의 부재를 확인했다. 데이터는 tmpfs만 사용했다. 기존 이미지와 공용 엔진은 유지했다.

## Draft PR #220 후속 인계 검증

기준 HEAD는 `5cebb1a7632ddce7cf1324ce79b2bcbc505472b2`다. 위 P2 재검증과 동일한 Python 및 SDK 버전과
고정 이미지 ID를 사용했다. 저장소 루트에서 아래 순서로 재현한다.

```text
python -B -X utf8 -m unittest discover -s scripts -p "test_*held_s3*.py"
python -B -X utf8 scripts/verify_held_s3_scan_219.py postgres
python -B -X utf8 scripts/verify_held_s3_scan_219.py joint
```

기존 89개와 추가 4개가 모두 통과했다. 실패와 오류 및 건너뜀은 0개다.
실제 PostgreSQL 18.6 V1~V21에서 아래 4종을 각각 live exact 유무로 나누어 8건을 확인했다.
참조가 없으면 최상위 분류는 BLOCKED였다. 참조가 있으면 모두 PROTECTED였고 사유는
LIVE_EXACT_OUTPUT_REFERENCE였다. 손상된 버전은 탐색 근거에 포함되지 않았다.

| 인계 영수증 | 참조가 없을 때 기존 진단 또는 생략 사유 |
| --- | --- |
| 잘린 JSON | STORED_MULTIPART_RECEIPT_MISSING_OR_INVALID |
| 중첩 중복 키 | STORED_MULTIPART_RECEIPT_MISSING_OR_INVALID |
| 이스케이프된 U+0000을 포함한 COMPLETE | INVALID_MULTIPART_RECEIPT |
| 정상 JSON에 400,000자 패딩 | PROJECTION_LIMIT |

앞의 두 경우에는 원문 스냅샷을 #215에 전달했다. 정확한 출력이 연결되면 #215도 보호를 우선했다.
나머지 두 경우에는 축약 정보로 영수증을 재구성하지 않았다.

인계 SQL은 JobDeletionRepository.retainResultTransfers의 순서를 따른다. 출력 삭제 전
전송 원본에 출력 전체 행을 confirmed_output으로 추가했다. 인계 직후와 커밋 후의 스냅샷을
인계 전 두 행으로 만든 기대값과 비교했다. 롤백 시에는 스냅샷이 없고 두 원본 행이 그대로 남았다.
PostgreSQL 개별 검증의 첫 실행에서 기존 두 파트 크기 검증이 한 파트 출력과 같은 버전을 사용해
파트 수 충돌도 발생했다. 두 파트 검증의 버전을 분리한 뒤 새 인스턴스에서 전체 통과했다.

실제 SeaweedFS 4.55와 PostgreSQL을 함께 연결한 CLI에서 PUT과 Multipart의 일치 및 충돌을 확인했다.
MaxKeys 1로 6회 실행해 후발 포함 3개 버전을 모두 관측했다. 실제 HEAD 응답 직후 열린 DB 트랜잭션은
0개였다. 롤백은 ORIGINAL과 PROTECTED였고 커밋은 MOVED와 BLOCKED였다. 소형 인계의 #215 결과는
NOT_ENOUGH_EVIDENCE였고 DETACHED_CONFIRMED_OUTPUT_REQUIRES_RETENTION_REVIEW를 포함했다.
모든 출력은 HELD와 canDelete=false를 유지했다. 서버 Java 메서드 직접 실행과 전체 Job 그래프 삭제는 검증하지 않았다.

전용 컨테이너 4개는 모두 제거 후 ID 부재를 확인했다. 아래 이름은 공통 접두사
`rendergrid-issue219-`를 생략했으며 ID는 앞 12자리다.

| 실행 | 이름 뒷부분 | ID |
| --- | --- | --- |
| PostgreSQL 첫 실행 | 717b89f7ab56 | b6c04da76f2d |
| PostgreSQL 재검증 | b0025b7c5318 | 5ddcf44a82ed |
| 합동 PostgreSQL | ce9a0e893514 | 205259d3bc72 |
| 합동 SeaweedFS | 3661ec8408f1 | 897b16941972 |
