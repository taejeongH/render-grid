# 여러 Scene의 Job 일괄 생성 검증 (#67)

## 변경과 판단

한 Project의 `.blend` 파일에서 선택한 Scene마다 프레임 범위를 입력하고 Job을 함께 만든다. 기존 단일 생성 API는 유지하며 새 `POST /api/v1/jobs/batch`를 사용한다. 별도 Batch 엔티티나 멱등키는 만들지 않는다.

- 요청은 Scene 1~10개이며 정확히 같은 Scene 이름의 중복을 거부한다.
- Job당 최대 10,000프레임과 프레임 번호 −1,048,574~1,048,574를 유지한다. 요청 전체 Task도 최대 10,000개다.
- 모든 입력의 정적 검증 후 Project에 Lock을 건다. 저장된 성공 분석 결과를 한 번 읽고 모든 Scene을 같은 결과로 검증한다. 재분석 중에도 이전 성공 결과를 사용하며 생성 때문에 Blender를 실행하지 않는다.
- Job과 Task는 하나의 트랜잭션으로 저장한다. 후반 저장 실패와 커밋 실패 모두 전체 롤백한다. 스케줄러의 기존 AFTER_COMMIT 이벤트 처리를 유지한다.
- 응답은 입력 순서다. 같은 요청의 재전송은 새 Job을 만든다. 화면은 중복 클릭을 막고 자동 재전송하지 않으며, 응답 유실 시 작업 목록을 먼저 확인하도록 안내한다.

10개와 10,000개는 사용자 확정 정책이며 성능 측정으로 구한 최적값이 아니다. 기존 삭제·배정 Lock 순서와 PULL/NONE 기본값을 변경하지 않았다. #68 출력 접두사와 #40은 구현하지 않았다.

## 검증 결과

| 구분 | 결과 | 확인 범위 |
|---|---|---|
| 서버 단위 테스트 | 267개 중 264개 통과, 기존 Windows 관련 3개 생략 | 기존 API 및 상태 전이 회귀 포함 |
| 실제 PostgreSQL 통합 테스트 | 169개 통과 | 기존 161개와 새 일괄 생성 8개 |
| Blender 테스트 | 8개 통과 | 기존 실제 Blender 회귀 |
| 웹 Vitest | 44개 통과 | 범위 합계, 선택 상한, 결과 순서, 재분석 선택 유지 |
| Playwright | 10개 통과 | 기존 흐름 및 데스크톱/390px 일괄 생성 |
| 웹 production build | 성공 | TypeScript 및 Vite |
| 실제 HTTP·PostgreSQL·Blender | 4개 확인 항목 통과 | 아래 별도 실험 |

통합 담당자가 소스 변경 없이 `BatchJobApiTest` 5개와 `BatchJobIntegrationTest` 8개를 독립 재실행했고 13개 모두 통과했다. 원본 전체 회귀 XML은 재실행 전에 별도 보존했다.

PostgreSQL 새 테스트는 10/11 Scene, 10,000/10,001 Task, 번호 양 끝, 중복 Scene, 동일 요청 동시 재전송을 검증한다. 뒤 Scene 오류와 Task 저장 오류에 부분 Job/Task가 남지 않는지 확인한다. 지연 제약 트리거로 **커밋 시점** 실패를 주입하고 AFTER_COMMIT 관찰자가 호출되지 않는지도 확인한다.

분석 결과 교체와 Project 삭제 경합은 DB 트리거·advisory Lock으로 생성 중간을 멈춘 뒤 경쟁 요청이 PostgreSQL에서 실제 Lock 대기 상태에 들어갔음을 확인한다. 결과 교체는 생성 후 진행하고, 삭제는 새로 생성된 Job까지 함께 처리한다. 삭제가 먼저 끝나면 생성은 거부된다.

최초 테스트 도구에서는 스키마가 붙은 INSERT를 문자열로 찾지 못하는 문제가 있었다. advisory Lock 대기로 판정을 바꾸고, assertion 실패 시에도 executor 종료 전에 반드시 Lock을 해제하도록 고쳤다. 수정된 8개 경합·경계 테스트와 전체 통합 테스트가 통과했다. 이는 검증 도구의 문제였으며 운영 코드 변경은 필요하지 않았다.

## 실제 Blender 입력의 HTTP 검증

독립 스크립트 `scripts/verify_batch_jobs.py`가 Blender **5.2.3 LTS**로 기존 3-Scene fixture를 만들고, 실제 서버에 ZIP을 올려 비동기 분석을 완료했다. 이후 `제품 Scene` 1~2와 `미리보기 Scene` 5~7을 한 요청으로 생성했다.

1. 첫 요청은 입력 순서대로 Job 2개와 Task 5개를 생성했다.
2. 동일 요청을 다시 보내면 다른 ID의 Job 2개와 Task 5개가 추가됐다.
3. 분석 시도 횟수는 계속 1이었다. 생성 시 재분석하지 않았다.
4. 뒤 Scene만 존재하지 않는 요청은 422였고 추가 행이 없었다.

이 검증은 실제 **분석 및 생성 API** 연결이다. 새 Job의 Worker 전체 렌더링이나 성능 측정을 수행했다는 의미는 아니다.

## 실행 환경과 증거

- Windows, Temurin 21, Blender 5.2.3 LTS.
- 검증 DB: PostgreSQL 18.6, 전용 컨테이너 `rendergrid-issue-67-postgres`, 프로젝트 `rendergrid-issue-67`, 호스트 포트 15468, CPU 1개/메모리 512MiB. 개발 DB 및 다른 프로젝트 자원은 사용하지 않았다.
- 실제 HTTP 검증은 별도 임시 스키마와 포트 15967을 사용했다.
- 로컬 원본 로그와 JUnit XML은 Git 제외 경로 `data/issue67/`에 보존한다. 실제 API 응답은 `actual-http-a/summary.json`에 있다. 대용량 로그나 생성 ZIP은 커밋하지 않는다.
- 실행 명령: `:server:test`, `:server:integrationTest :server:blenderTest`, `npm test -- --run`, `npm run build`, `npm run test:e2e`, `python scripts/verify_batch_jobs.py`(환경별 경로 인자 지정).

## 남은 한계

- 최대 10,000 Task의 일괄 생성은 기존 방식대로 Project Lock과 DB 트랜잭션을 유지한다. 이 변경에서 부하나 Lock 유지 시간을 측정하지 않았다.
- 응답 유실 후 수동 재전송의 중복 생성은 명시된 API 계약이다. 서버 멱등 처리는 추가하지 않았다.
- 실제 Worker 렌더링·장애 복구 정책은 변경하지 않았으며, 이번 실제 HTTP 실험도 그 전체 과정을 재검증하지 않는다.
