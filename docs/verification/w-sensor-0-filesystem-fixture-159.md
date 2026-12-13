# W-SENSOR-0 filesystem fixture 수정 후 새 단일 실행

## 기준·최소 diff

사용자 지정 기준 PR HEAD `07cbf80964067745f1073d08d0e4b08683c4fcd5`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.
고정 실행 소스 `55155d889c3602dc79226f378ba85ca110972552`. 기록 커밋은 실행 후 새 보고서/원장만 추가한다.

소스 변경은 `scripts/test_w_sensor0_filesystem.py` 하나다. setup에서 잘못된 한글 clockId 대입을 제거해 기존 context fixture의 ASCII `caller-clock`을 사용한다. UTF-8 검사는 normal case의 기존 Journal.secondary[*].phase 문자열 `한글 진단 fixture`로 분리했다. 기존 code/exceptionType 필드를 그대로 사용하며 새로운 schema 필드/상태 모델은 만들지 않았다. phase는 synthetic 진단 fixture이며 실제 Windows API phase 주장이나 운영 오류를 나타내지 않는다.

기존 adapter/caller/Journal/Binder/native gate/제품/G2/collector/config/Gradle 변경0. adapter와 caller SHA는 각각 `8ae975f05ed43193e75acf8dbd8071fd2f0ba3497570a60d10ab18ace75743e6`, `3d0874ec374bb295117f848daf42650fd6fee43d6b99a9d946037806987bb10c`로 유지됐다. sensor의 두 unconditional WINDOWS_SENSOR_BIND_BLOCKED raise 및 전체 파일 해시도 불변이다.

## 별도 승인된 단일 filesystem 실행

실행 전 직접 import/call closure를 source-only 재검토했다. 기존 fixture 정의만 재사용하고 optional _json 가속기 import를 차단한다. 새 callable/native/Git/프로세스 경로는 없으며 허용된 stdlib filesystem 동작만 새 UUID root로 제한했다. 별도 AST suite0.

명령: `python -B -S -E scripts/test_w_sensor0_filesystem.py <새 TEMP/UUID root>`.
runId/root UUID `31e7a8cc1d7a40f58d50d6e6e31a1353`.
root: `%TEMP%\rendergrid-wsensor0-fs-31e7a8cc1d7a40f58d50d6e6e31a1353`. 정확한 절대 parent 경로는 실행 직전 private tool 출력에서 고정하고 test에 전달했다. root가 없고 parent/ancestor가 reparse가 아닌 것을 사전 관측했다. adapter는 생성된 root와 ancestor의 identity를 반복 확인했고 초기 파일 목록은 []였다. 실제 운영 ACL/동일 SID 공격 배제나 handle-bound root lease 증거는 아니다.

**CASE17/PASS17/FAIL0/ERROR0/SKIP0/NOT_RUN0, suite1/retry0/exit0, PASS_FILESYSTEM_NARROW_ONLY**, controller 경과0.2247511초. 16개 직접 영향 case와 mandatory cleanup 1개다. 직전 실패의 자동 재시도가 아니라 새 사용자 승인·새 source·새 UUID의 독립 실행이다. 이전20/21/24/12/35/49/62/43/76/186/292 결과는 NOT_RUN/NOT_INHERITED다.

실제 관측(성공 반환 event 수): create13/write12/flush10/fsync9/close13/publish5/accept2. seed 파일 생성/정상 publish도 수치에 포함하므로 13번의 센서 실측이나 receipt 업무 성공으로 해석하지 않는다. 일부 failure case는 의도적으로 해당 동작을 건너뛰거나 오류를 주입했다.

- 정상 JSON의 UTF-8 실제 bytes와 decode된 context/firstFailure/secondary를 대조했다. threadCount=None/complete=false/NOT_ADMITTED/proof false를 유지했다.
- 기존 temp/final 충돌을 실제 xb/Windows rename으로 거부했고 자기 root에 seed한 `old` 내용은 그대로였다. overwrite/replace는 사용하지 않았다. 모든 기존 metadata 불변/동시 공격·공유 race/원자성·crash consistency까지 검증한 것은 아니다.
- 실제 payload를 1byte 변경한 자기 파일은 accept에서 거부됐다. readback은 길이 및 예상 payload 전체 bytes를 비교했다. 개별 receipt 파일 SHA는 별도로 기록하지 않았으며 raw/tool SHA와 혼동하지 않는다.
- short write는 짧은 payload를 실제 write하는 wrapper로, flush unknown/fsync exception/publish exception/receiver 거부/permission/root-change는 주입으로 재현했다. close failure case는 실제 close 성공 후 보고 예외를 주입했다. 실제 디스크 고장/실제 fsync 실패/실제 close 실패/ACL 변경/root 교체 공격은 하지 않았다.
- 모든 case의 원형 pre-owner firstFailure를 유지했다. 추가 오류는 RECEIPT_PREPARE/CREATE/WRITE/FLUSH/FSYNC/CLOSE/PUBLISH/ACCEPT 등 secondary로 남았다. 재시도는 추가 adapter I/O 없이 거부됐다.

adapter write23,016B/read6,960B, test 추가 read2,380B/write1B. 정리 직전 논리 파일 크기 합23,016B/파일13개. raw15,494B/evidence29,607B는 별도 새 검증 artifact이며 actual receipt 파일이 아니다. 이 관측은 공유 전체16MiB reservation ledger 구현/모든 runtime source·metadata I/O 계측이 아니다.

## 신규 cleanup과 과거 root 분리

신규 root는 cleanup 전에 inventory/identity/확정 file 객체 close를 확인한 뒤 자신이 만든 알려진 파일13개만 삭제하고 빈 root 자체를 제거했다. test의 rootAbsent=true 및 controller의 실행 직후 부재 확인이 일치한다. 미확인 파일이나 재귀 삭제는 없다. 의도된 실패 case의 부분 파일은 검증 동안 inventory에 보존한 후 동일 소유 fixture cleanup에서만 제거했다.

이전 실패 root UUID `4bb5254e7f904a578325a5541772cefb`의 정확한 이전 sandbox 경로는 이번 실행 view에서 존재하지 않는 것으로 관측됐다. root identity의 이전 영속 provenance도 없으므로 다른 TEMP 위치를 검색/추정하거나 삭제하지 않았다. 삭제 시도0이며 현재 실행이 과거 root를 정리했다고 주장하지 않는다. 과거 원장의 root 보존/NOT_RUN 기록은 원문 그대로다.

## 독립 원장과 남은 gate

raw SHA256 `9e725f2d5c1fec0e806e9e7975e4028dfc57add49087e3952e1bcc43a2eb6062`.
evidence SHA256 `eae8bff69a035c91e609165cf79d8aaeca133a3f167007394f3ed8a541be7e5d`.
source/tool/runtime byte SHA와 case별 단계/목록/cleanup은 새 evidence/raw에 보존했다. 과거 보존 목록39/20/11/5개와 직전 FAIL raw `4099bb0b...`/evidence `bcc37413...`가 모두 해시 일치했다. 이전 usageLimitExceeded failed와 후속 recovery completed는 별도 이력으로 유지했다. 같은 bridge의 현재 요청만 확인했고 다른 활성 agent는 없었다.

이번 native/WinAPI/DLL 직접 binding/센서/Windows Job/G1/G2/helper/collector/프로세스 실험/네트워크/ACL 변경0. 허용된 Python filesystem 테스트 interpreter만1회다. 내부 filesystem OS 호출과 직접 sensor API 호출을 구분한다. filesystem format/NTFS는 별도 probe하지 않았다. fsync 성공 반환은 directory metadata/전원장애 후 전체 durability proof가 아니며 concurrent rename atomicity와 hostile root replacement는 NOT_TESTED다.

실제 operator/receiver 신뢰·root lease/동일 SID writer·global byte reservation·runtime/source/DLL attestation·관리 비용·OOM/creator death/native hang 회수는 미해결이다. 모든 native/source/attestation proof false/complete=false/NOT_ADMITTED/threadCount unsupported를 유지한다. workload/시간/byte 정책과 미채택 관리 caps 변경0.

다음 최소 단계 제안은 **별도 승인으로 W-SENSOR-0 실제 단일 호출의 기존 caller→Journal→이 filesystem receipt 인수 흐름을 source-only로 점검해 남은 실행 책임과 정확한 gate 변경 diff를 확정하는 것**이다. 새 범용 실행기는 필요하지 않다. 이번 결과만으로 두 native gate를 열거나 실제 센서를 실행할 수 없다. 실제 sensor 1회 실행은 그 이후에도 별도 명시 승인이 필요하다.

sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA/B 비권고, PR205 OPEN Draft·미병합을 유지한다. 추가 구현/실측/병합 없이 사용자 리뷰를 기다린다.