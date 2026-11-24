# 사용자 출력 접두사 검증 (#68)

## 변경과 설계

Scene별 선택 입력 `outputPrefix`를 단일·일괄 Job 생성에 추가했다. 누락·null·빈 문자열은 기존 `frame-{frame}.{ext}` 이름을 유지한다. 공백만 있는 값은 거부하며 자동 trim이나 Scene 이름 대체를 하지 않는다. ASCII 영문·숫자·밑줄·하이픈 1~64자와 Windows 예약명 거부는 사용자 확정 정책이다. 여러 Job의 같은 접두사는 허용하고 웹에서 다운로드 폴더 충돌 가능성만 안내한다.

V14는 nullable `job.output_prefix`만 추가하며 기존 행을 변경하지 않는다. 출력 조회의 두 JPQL projection 모두 Job 접두사를 함께 읽으므로 프레임별 Job 조회를 추가하지 않는다. `ConfirmedOutput.fileName()`을 개별 다운로드와 ZIP 항목이 공유한다. 최소 4자리와 음수 부호 분리를 적용하며 ZIP 이름은 기존 `job-{id}.zip`을 유지한다. Worker, Attempt 저장 키, 결과 복구 fingerprint, Lease, 저널과 배정 정책은 변경하지 않았다.

기존 미리보기는 요청한 ConfirmedOutput과 DB 재조회 결과를 equals로 비교한다. 따라서 한쪽에만 접두사를 덧붙이지 않고 같은 repository projection을 사용한다. EXR 캐시 회귀 테스트의 확정 결과에도 접두사를 넣어 캐시 생성·재사용 경로를 검증했다.

## 검증 범위

| 구분 | 결과와 근거 |
|---|---|
| 서버 전체 단위 회귀 | 272개 중 269 통과, 기존 Windows 관련 3개 생략 (`server-regression.log`, 보존 JUnit) |
| Worker 전체 단위 회귀 | 79개 통과. Worker 운영 소스 변경 없음 |
| 실제 PostgreSQL 전체 통합 회귀 | 176개 통과 (`server-regression.log`) |
| 추가 단위 경계 | 같은 이름 Attempt 저장 독립성, prefix만 바뀐 Job의 복구 fingerprint 동일성, 파일명 패딩·원본 다운로드 테스트 통과 (`additional-tests.log`, `final-boundary-tests.log`) |
| 추가 PostgreSQL 경계 | V13 기존 Job을 만든 뒤 실제 V14 마이그레이션: 1개 통과. 서로 다른 Scene 접두사 추가 후 BatchJobIntegrationTest 10개 통과 |
| 실제 PostgreSQL 출력 조회 | 같은 prefix의 여러 Job 원본을 서로 다른 바이트로 저장하고 개별 조회·ZIP 원본 및 다른 Job 파일 보존을 확인 |
| 웹 Vitest | 46개 통과. 선택 입력·예약명·중복 안내·재분석 보존·빈 문자열/공백 구분 포함 |
| 웹 production build | TypeScript/Vite 성공 |
| Playwright | 전체 10개 통과, 접두사 시나리오 보강 후 관련 desktop/narrow 2개 추가 통과 |

272/176은 전체 회귀 실행 당시의 수다. 이후 추가한 테스트는 필요한 클래스만 재실행했으며 전체 회귀를 다시 실행했다고 표현하지 않는다. 중복 실행한 테스트를 더해 고유 테스트 개수로 보고하지 않는다.

MockMvc 검증은 실제 Controller·JSON·헤더 경계를 테스트하지만 실제 네트워크 서버 실행은 아니다. PostgreSQL 검증은 별도 실제 DB와 임시 스키마를 사용한다. 브라우저 E2E는 API route mock을 사용하므로 실제 Worker 렌더링 증거가 아니다. 이번에는 Blender/Worker 강제 종료, 네트워크 장애, 장시간 측정 또는 #128의 실제 시스템 검증을 실행하지 않았다.

지휘자의 독립 재검증은 핵심 30개(API 8, 출력 HTTP 11, PostgreSQL batch 10, V13→V14 업그레이드 1)가 모두 통과했다. 실패·오류·생략은 0개이며 `root-review-tests.log`와 별도 XML에 기록했다.

## 주요 반례

- prefix 문자열이 아닌 number/bool/array/object는 400, 공백·경로·한글·길이 초과·예약명은 422다. 잘못된 뒤 Scene 접두사는 첫 Job 저장 전에 거부한다.
- `COM0`, `COM10`, `CON_`는 합법 값이며 대소문자만 다른 예약명은 거부한다.
- prefix 없는 음수 `frame--1.exr`를 그대로 유지한다. prefix 있는 음수는 `EJD_001.-0001.exr`이며 최대 프레임 번호를 자르지 않는다.
- 같은 다운로드 이름을 쓰는 다른 Attempt는 서로 다른 내부 저장 키에 다른 바이트를 보존한다.
- 원본 바이트와 PNG/EXR 확장자 계약은 유지한다. 접두사는 렌더 입력이 아니므로 복구 fingerprint에 포함하지 않는다.

## 환경과 증거

Windows, Temurin 21.0.11, PostgreSQL 18.6. 이슈 전용 `rendergrid-issue-68-postgres`, 127.0.0.1:15468, CPU 1개, 메모리 512MiB를 사용했다. 공용·개인 DB는 사용하지 않았다. DB 생성·백업·종료는 지휘자가 관리한다.

원본 로그·보존 JUnit·evidence JSON은 Git 제외 경로 `data/issue68/`에 보존한다. 테스트 실패를 숨기거나 다른 DB로 대체하지 않았다.

## 한계

출력 이름은 Job 간 유일하지 않으므로 여러 ZIP을 같은 폴더에 풀면 사용자의 파일이 충돌할 수 있다. API와 웹에서 이를 안내하며 서버 내부 저장 충돌과 구분한다. 성능/대량 다운로드 비용이나 운영 초기값의 최적성은 측정하지 않았다. 기본 PULL 및 메모리 격리 NONE은 그대로다.
