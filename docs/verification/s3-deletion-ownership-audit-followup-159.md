# PR188 리뷰 보완: 감사 레코드 수집 뒤 참조 해제

`JobDeletionIntegrationTest.auditBeforeFixtureReset()`은 각 case의 남은 행 수를 기록한 뒤 `finally`에서 `activeAudit=null`로 해제한다. 조회 예외를 삼키지 않으며 기존 원인 그대로 전파한다. snapshot 이름/키/조회와 제품·스키마·정책은 바꾸지 않았다.

현재 클래스에는 PER_CLASS 지정이 없고 저장소의 JUnit 설정에도 해당 재정의가 없다. 기본 PER_METHOD이므로 과거 실행에서 인스턴스 필드가 다른 테스트로 넘어간 실제 오염은 확인되지 않았다. 이번 변경은 수집 실패나 인스턴스 재사용에도 참조를 남기지 않는 방어적 보완이다. 기존42개 통과 근거를 무효화하지 않는다.

## 검증

- 새 `JobDeletionAuditLifecycleTest`2개 PASS. 성공과 조회 예외 모두 참조를 해제하고, 같은 인스턴스의 두 번째 callback은 추가 DB 조회를 하지 않는다. 실패 원인 객체 동일성과 기존 source 근거 보존도 대역으로 확인했다.
- `compileTestJava` PASS. 이어 새 자기 PostgreSQL17에서 기존 suite를1회 실행해 **42개 PASS/실패0/생략0,47.844초**다. 이전42개와 합쳐84개 신규 검증으로 표현하지 않는다.
- 감사10키가 이전 원장과 같고, 각 sourceBefore/held snapshot의 id가 해당 transferId와 일치하는지 사후 비교했다. 각 case의 remainingDomainRows는 jobs/tasks/attempts/transfers 모두0이었다. 새 상태/증거 case는 추가하지 않았다.

run은 `752fd1c14a0d411485547bad1f98e65e`, 실행 clean 소스는 `587c16e0e857a50e7c8a60cc103a19079f972d06`다. runner SHA `48cebad740ebe5d0d2d31d50081292a25d21bc515a4098f8398c2e981e827c16`은 그대로다. 이후 문서 커밋은 실행 코드와 구분한다. [별도 sanitized 근거](s3-deletion-ownership-audit-followup-159-evidence.json)를 추가했으며 [원래 감사 보고서](s3-deletion-ownership-audit-159.md)/evidence는 수정하지 않았다.

기존 run `2bd14305930b4f7d942102200f62bafe`의 observed SHA `97bc5e441791f5bbc575a50260787195679a7fc295173da8e7f292369364cf68`와 다른 raw 해시도 불변이다.

## 자원과 한계

기존600초/호스트128MiB/Windows Job3GiB/PG512MiB+tmpfs192MiB/CPU1/테스트·Gradle512MiB 한도를 사용했다. 실제47.844초/51,908B, 자기 PG1개/Windows Job 회수, cleanup error0이다. 기존 사용자 DB/컨테이너/볼륨/파일은 변경하지 않았다.

PG/Flyway/JPA/삭제 서비스와 새 임시 루트의 작은 DISK fixture 정리는 실제다. Storage proof/논리6MiB plan/SHA/version은 기존과 같은 모델 fixture다. S3/Worker/Blender/실제 EXR은 기동·생성하지 않았다. PG suite에는 HTTP socket이 없으며 wire 센서도 없다. GC/권한·version DELETE 공격 요청0, 운영 활성화0, 기본 HTTP_DISK/PULL/S3 TEST OFF를 유지한다. 추가 실행/기능은 시작하지 않았고 같은 Draft PR188의 리뷰를 기다린다.
