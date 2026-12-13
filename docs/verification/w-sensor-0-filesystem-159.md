# W-SENSOR-0 실제 임시 filesystem adapter — 최초 실행 FAIL 보존

기준 PR HEAD `49c9ac01dcfb63d25beea4568a9691dea69d6ef5`, base/main `e4a21dbcc9a4eb21bb78f209ed5965175f4ddec1`.
고정 실행 source `2a9989fb3de6adee41db98c773f8b522f3b4b572`. 실행 이후 보고서/원장만 추가했으며 코드를 자동 수정하지 않았다.

## 최소 구현과 정적 경계

- 신규 `scripts/w_sensor0_filesystem.py`: 기존 save_receipt의 callback dictionary에 직접 연결되는 Windows 전용 ReceiptFilesystem. 명시적 생성자 호출 전 filesystem 동작은 없다. root는 TEMP 바로 아래 고정 prefix+32자리 UUID로 제한하고 기존 root를 인수하지 않는다. root/ancestor의 reparse와 st_dev/st_ino/birth identity를 검사한다. 실제 운영 ACL/배타 lease/동일 SID 공격 저항성은 보장하지 않는다.
- 파일은 검증된 runId 기반 이름만 허용한다. xb 생성 → 정확한 write → flush → os.fsync → close → 같은 root의 os.rename → bounded byte readback/JSON context 인수 후보를 구현했다. 자기 파일 identity/nlink와 열린 file object를 추적한다. 알려진 파일만 cleanup하고 unknown/reparse/identity 불일치/close 미확인은 보존한다. 경로 문자열 기반 검사 사이 TOCTOU와 OOM/중단 경계는 남는다.
- [Python 3.12 os.rename 계약](https://docs.python.org/3.12/library/os.html#os.rename)은 Windows에서 기존 destination을 FileExistsError로 거부한다. replace나 다른 플랫폼 fallback은 없다. [os.fsync](https://docs.python.org/3.12/library/os.html#os.fsync)는 Windows에서 MS _commit을 사용하지만 디렉터리 metadata/전원장애 후 지속성의 포괄적 증거로 취급하지 않는다. 이번 실행에서는 두 연산 모두 미도달이다.
- 기존 `w_sensor0_caller.py`는 docstring 두 줄만 갱신했다. 동작 변경은 없다. 기존 Journal/call_preowner/Fake를 재사용하며 sensor/G2/native/collector/제품/config/Gradle 변경은 없다. 두 native unconditional BLOCKED raise 및 파일 해시는 불변이다.

## 승인된 단일 실행과 실패

명령: `python -B -S -E scripts/test_w_sensor0_filesystem.py <승인된 TEMP/UUID root>`.
runId/root UUID `4bb5254e7f904a578325a5541772cefb`.
범위: `%TEMP%\rendergrid-wsensor0-fs-4bb5254e7f904a578325a5541772cefb` 한 곳. 실제 parent는 실행 sandbox TEMP였으며 개인 경로는 공개 원장에 넣지 않았다. 정확한 절대 경로는 spawn 직전 private tool 출력으로 고정했고 Python에 인자로 전달했다. Windows filesystem stdlib 호출만 승인했으며 WinAPI/DLL 직접 binding이나 센서 실행은 없다.

**suite1/retry0, CASE17/PASS0/FAIL0/ERROR1/SKIP0/NOT_RUN16, exit1, FAIL**, controller 관측 0.1030708초. 첫 case `test_accept_content_mutation`에서 SensorError가 발생해 다음 case와 cleanup을 중단했다. 실패 후 수정/재실행은 하지 않았다. 별도 AST suite0, 과거 suite 재실행/새 source 승계0.

**관측:** root 생성1, 생성 전 부재/생성 후 초기 목록[], 실패 후 목록[], adapter operations[], adapter write/read0B, 추가 read/write0B. receipt 파일 생성/flush/fsync/close/publish/accept0. cleanup은 예상 밖 실패에 대한 보존 정책으로 NOT_RUN이며 실행 직후 빈 root가 남은 것으로 관측했다. root 제거 성공이나 회수 완료를 주장하지 않는다. 다른 root나 기존 파일을 삭제하지 않았다. raw/새 evidence만 별도 보존했다.

**소스상 원인:** test setup은 context.clockId를 `공유-clock`으로 바꾼다. 기존 validate_context는 영문/숫자/_/-만 허용하므로 prepare_caller의 CLOCK_IDENTITY 검사에서 거부된다. Journal/call_preowner와 실제 receipt 저장 이전의 테스트 입력 결함이다. 원시 출력이 보존한 예외 정보는 SensorError 타입뿐이며 세부 code/traceback은 없으므로 CLOCK_IDENTITY는 관측값이 아닌 source-derived 진단으로 명시한다. 원형 pre-owner firstFailure/secondary와 실제 filesystem 실패 분리는 이번 실행에서 검증하지 못했다.

raw SHA256 `4099bb0b6ac83e82e532576595480ace7a87eb7dfa0f19e44344fee8f56c710d`.
evidence SHA256 `bcc37413e7288d7c2f1fa782b4be9d7e83752dade50eccbedf8213f179436a0c`.
별도 evidence에 runtime/tool-byte SHA, 단일 실행/exit/전후 목록/cleanup 상태를 기록했다. status를 PASS로 바꾸지 않는다. filesystem format/NTFS는 별도 probe하지 않았으므로 검증 사실로 주장하지 않는다.

## 보존·미검증·다음 한 단계

기존39개 artifact/20개 report/11개 test tool/5개 과거 source 목록과 직전 pure20 raw/evidence 해시는 일치했다. 같은 bridge의 current request만 확인했고 다른 활성 agent는 없었다. 이전 usageLimitExceeded failed와 별도 recovery 완료 이력은 재분류하지 않았다.

create-only 충돌·byte 정확성·UTF-8 roundtrip·fsync 반환·Windows rename no-overwrite 실제 동작·인수·실제 cleanup 검증은 이번 source에서 NOT_RUN이다. source/API 계약만으로 이를 PASS 처리하지 않는다. 운영 root/ACL/lease/same-SID writer, root 교체·hardlink·공유 동시성, 디렉터리 crash durability, global logical16MiB 예약/explicit read16MiB 통합 계측, native hang/OOM/creator death는 계속 blocker다. power-loss durability와 native/source proof는 false이며 전체 실측 진입은 NO-GO다.

다음 최소 작업은 **테스트의 clockId를 기존 허용 ASCII fixture로 복구하고 UTF-8 데이터는 clock identity와 분리한 기존 Journal fixture에 넣은 뒤, 소스를 고정해 새 UUID root에서 같은 직접 영향 파일 I/O suite 1회를 별도 승인받는 것**이다. 계약의 ASCII 검증을 완화하거나 UTF-8 검증을 삭제하는 방식은 권고하지 않는다. 이번에는 해당 수정/실행을 하지 않았다. 실패한 root의 cleanup도 별도 소유권/identity 확인 없는 추측 삭제를 하지 않는다.

실제 direct WinAPI/DLL/native sensor/Windows Job/G1/G2/helper/collector/외부 process 실험/JVM/Gradle/네트워크/ACL 변경0. 허용된 Python filesystem 테스트 interpreter만 1회 실행했다. workload/시간/byte 정책과 미채택 PJ-256/768MiB는 불변이다. threadCount unsupported, complete=false/NOT_ADMITTED, sensor/G2/collector/I3 BLOCKED, C1 HOLD, D2 미착수, #157/#159 OPEN, A full SHA 유지/B 비권고, PR205 OPEN Draft·미병합. 추가 작업 없이 사용자 리뷰를 기다린다.