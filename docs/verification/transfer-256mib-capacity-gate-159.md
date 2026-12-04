# 256MiB calibration 사전 용량 gate

## 판정: 생성·전송 전 BLOCKED

기준 main은 PR #191 병합 **`e91922a6db139fafe272a3685dccfbe498f91e5e`**다. 기존 [동일13MiB3경로 비교](http-s3-multipart-three-arm-159.md)를 읽고256MiB 단일 입력 calibration의 사전 조건만 조사했다.

**현재 host 추가 생성128MiB 상한은256MiB 입력 파일1개보다 작다.** 따라서 물리 디스크에 여유가 있어도 생성부터 승인된 상한을 위반한다. 기존 S3 tmpfs256MiB 역시 final 객체/part/메타데이터 여유를 보장하지 못한다. Windows Job3GiB와15분 안에 생성·재읽기·전체3경로가 완료되는지도 이 크기에서 미측정이다. 상한을 임의 확대하거나 기존 예산을 비활성화하지 않았다.

이번 변경은 이 문서와 README 링크뿐이다. fixture 생성0, 전송0, 테스트0, Server/DB/S3/Worker/Blender 기동0, 새로운 컨테이너/볼륨/버킷/credential0이다. S3 Delete/Abort/GC/권한·버전 삭제 공격도0이다. 따라서 실제 무결성 SHA, N1 성능값, Output/Reader 완료 결과는 **NOT TESTED**다. BLOCKED를 제품 실패나 저장소 API 미지원으로 해석하지 않는다.

## 읽기 전용 환경 확인

- 원격 main과 PR #191 MERGED를 확인했고 이전 작업 worktree는 clean이었다. 루트 stale main/기존 연구 자료/원시 evidence는 변경하지 않았다.
- 실행container0, 기존 명명 volume은 그대로 보존했다. 기존 Java2/Python2 프로세스는 관측했지만 이번 검증 소유라고 판단하지 않았고 종료하지 않았다. Blender 프로세스는 관측되지 않았다.
- 가용 RAM **39,759,626,240B**, 물리 RAM **66,159,214,592B**를 조회했다. CPU는 Ryzen5 9600X,6core/12logical이다.
- 디스크 여유 재조회 값은 C **18,927,357,952B**, E **462,700,990,464B**다. RAM 조회와 디스크 재조회는 같은 원자적 snapshot이 아니며 다른 작업이 이후 여유를 소비할 수 있다.
- 위 값은 실행 허가나 예약된 용량이 아니다. 이번 작업에서 실제 자원을 생성하지 않았으므로 회수 대상은 없다.

## 현재 도구를 그대로 실행하면 안 되는 이유

| 위치/함수 | 현재 동작과256MiB 영향 |
|---|---|
| [prepare_exr_measurement.py](../../scripts/prepare_exr_measurement.py) `MAX_BYTES/run_child/main` | 생성 루트 전체16MiB, Blender child120초, Windows Job3GiB다. 입력과 decoded PNG를 함께 세며 초과 시 실패한다. |
| [exr_measurement.py](../../scripts/exr_measurement.py) `fixture_settings` | tiny/medium만 허용하며 medium은512²/FLOAT/NONE다.256MiB 프로필은 없다. unknown profile을 medium으로 바꾸지 않는다. |
| [compare_transfer_tiny.py](../../scripts/compare_transfer_tiny.py) `medium_source/main` | 입력1~16MiB, host128MiB, 기존3경로 옵션은13,685,571B/SHA까지 고정한다. 새 입력을 허용하는 파라미터가 아니다. |
| [TransferComparisonProbe.server](../../server/src/test/java/io/rendergrid/server/diagnostics/TransferComparisonProbe.java) | TEST `rendergrid.s3-put.max-file-size`가16MiB다. 기본 제품 정책이 아니라 작은 진단 설정이지만 이번에는 바꾸지 않는다. |
| 같은 runner의 Docker 생성 인자 | PG tmpfs192MiB/메모리512MiB, S3 tmpfs256MiB/메모리768MiB다. Seaweed mini의 `volume.max=2`/`master.volumeSizeLimitMB=64`도 작은 실험 값이다. tmpfs만 확대하면 모든 내부 할당 한도가 해결된다고 가정하지 않는다. |
| [windows_e2e_scope.py](../../scripts/windows_e2e_scope.py) `WindowsScope.__init__` | 자기 자식 프로세스를 Job Object 전체3GiB로 제한한다. Docker 메모리는 별도 컨테이너 상한이므로 합산 검토해야 한다. |

이 제약은 사전 gate다. 실행 후 실패를 얻기 위해 일부러 기존 한도를 넘기는 생성·업로드는 하지 않았다. 이를 우회할 코드나 새 CLI flag도 추가하지 않았다.

## 파일 생성·복사·보관의 하한

F를 실제 유효 EXR 크기라고 하자.256MiB 목표라면 F≥268,435,456B다. 아래는 **논리 파일 크기의 보수적 계수 예시**이며 디스크 물리 block/압축/Seaweed 내부 증폭의 실측값이 아니다.

| 경계 | 코드상 필요한 파일/관측 | F=256MiB일 때 |
|---|---|---:|
| 생성 fixture | 원본 EXR F + Combined 재읽기용 PNG/manifest/log | EXR만256MiB로 host128MiB 초과 |
| 비교 준비 | 별도 fixture를 보존하고 runner가 input.exr F를 복사 | 최소2F=512MiB |
| 공통 journal | `TransferComparisonProbe.client`가 자기 ResultJournal output에 F를 복사하고 ready | 최소3F=768MiB |
| HTTP 수신 | [OutputStorage.stage/install](../../server/src/main/java/io/rendergrid/server/domain/output/service/OutputStorage.java)의 임시 파일 F. 최초 install은 ATOMIC_MOVE로 같은 파일을 이동 | fixture+비교 input+journal+stage 또는 확정 DISK output: 최소4F=1GiB |
| 후속 B/C | HTTP 확정 DISK 결과는 보존하고 새 journal F를 인증된 완료 전 유지 | 최소4F 수준 + PNG/log/manifest. 실패하면 미확정 journal을 남겨야 함 |
| S3 두 route | 단일 PUT final F + MP final F. MP part/Complete 중 내부 임시 보관량은 미측정 | final 논리 객체만2F=512MiB. 실제 tmpfs 필요량은 이것만으로 결정 불가 |
| Reader | [OutputReadService.resource/openVersion](../../server/src/main/java/io/rendergrid/server/domain/output/service/OutputReadService.java) exact version stream을 probe가65,536B hash buffer로 소비 | 현재 probe는 전체 다운로드 파일을 새로 쓰거나256MiB byte array로 받지 않음. wire/캐시/SDK buffer 총량은 미측정 |

HTTP 수신 단계에 stage와 최초 영구 파일을 항상 두 벌 더한다고 계산하지 않는다. `ATOMIC_MOVE`로 설치한다. 반대로 fixture 원본/비교 복사/Worker journal/서버 파일은 서로 다른 책임이므로 하나로 계산하지 않는다. 신규 실험에서 원본 복사를 줄이는 방식을 선택하더라도 미확정 결과를 먼저 삭제하는 방식은 허용하지 않는다.

## 입력 후보와 메모리·시간의 미확정 부분

후속 승인 시 사용할 수 있는 **고정 후보**는 외부 asset 없는 기존 cube/camera/light/Energy AOV의 Cycles CPU1thread/1sample/FLOAT/NONE/13채널,2304²/frame1이다. 아직 프로필로 구현하거나 생성하지 않았다.

- 2304²=5,308,416pixel이고13채널×4B의 원시 채널 데이터는 **276,037,632B=263.25MiB**다. EXR header/chunk table/타입별 기록이 추가되므로 이는 실제 파일 크기 보증이 아니다. 실제256~288MiB를 사전 수용 범위로 검토할 수 있지만 **제안**이며 승인된 조건이 아니다. 미달/초과 시 사후 해상도·pass·압축을 바꿔 재생성하지 않는다.
- [create_exr_fixture.py](../../scripts/create_exr_fixture.py)는 실제 렌더 뒤 EXR을 Blender로 다시 열고 Combined PNG로 저장한 후 PNG를 다시 연다. `len(decoded.pixels)`와 앞4값만 검사하므로 전체 Python float list를 만들지는 않지만 Blender 내부 float buffer/렌더 결과/image decode가 겹치는 최고 RSS는 미측정이다. 모든 AOV 픽셀 검사도 아니다.
- 예컨대13채널 FLOAT 두 벌과 RGBA FLOAT 두 벌만 가정해도 **721,944,576B**다. 이 값은 allocation을 확인한 실측도 전체 peak 상한도 아니다. Cycles 작업 메모리, 앱 baseline, OpenEXR decode, PNG encode, SDK/JVM buffer 등이 더해질 수 있어3GiB 안에 반드시 들어간다고 말할 수 없다.
- [OutputFileValidator.validateExr/readPart](../../output-validation/src/main/java/io/rendergrid/validation/OutputFileValidator.java)는 RandomAccessFile로 offset/chunk 범위와 겹침을 검사한다. EXR pixel 전체를 디코딩하거나 파일 크기의 byte array를 만들지 않는다.13B type 속성 배열과 chunk 수에 비례하는 TreeMap/메타데이터가 있으므로 ‘메모리0/항상 상수’라고도 말하지 않는다. PNG CRC 검사는65,536B buffer다.
- [WorkerApiClient](../../worker/src/main/java/io/rendergrid/worker/WorkerApiClient.java)의 HTTP/단일 PUT은 `BodyPublishers.ofFile`, MP는 offset/size 한정 InputStream이다. [MultipartReceipt.prepare](../../worker/src/main/java/io/rendergrid/worker/MultipartReceipt.java)는65,536B buffer로 part hash를 계산한다. 전체256MiB/전체part heap 적재 가정은 틀리다.
- [MultipartReceiptStore.save](../../worker/src/main/java/io/rendergrid/worker/MultipartReceiptStore.java)는 `ResultJournal.verify`로 전체 SHA를 다시 확인한다. part5MiB의263.25MiB 후보라면53part이므로 성공 part마다 save하는 경계만 **53×263.25MiB=13,952.25MiB(약13.63GiB)의 논리 재읽기**가 생길 수 있다. 실제 자동 MultipartSubmission은 part 전에도 verify한다. 이것을 물리 I/O나 추가 네트워크라고 부르지 않는다. 이번 calibration 후보인 API fixture와 전체 Worker 루프의 비용도 다르다. 관측 전 정책을 바꾸거나 해당 검사를 제거하지 않는다.
- 기존13MiB의 실행 시간을 픽셀/파일 크기 비율로 곱해256MiB 시간을 만들지 않는다. Blender 생성120초, 전체900초, upload 요청5초 안에 끝나는지는 아직 모른다. connectTimeout5초와 request timeout5초도 다른 경계다. timeout 발생 시 값을 늘려 재실행하지 않는다.

## 후속 실행을 위한 선택안: 아직 승인·구현하지 않음

권고는 **작은 도구의 안전 상한을 유지한 채 임의 실행하지 않고, 아래 별도 실험 한도에 대한 승인을 먼저 받는 것**이다. 새 저장소 구조나 운영 설정 변경은 필요하지 않다. 아래 수치는 허용될 경우 적용할 실패 중단 상한 제안이며 성공 용량 보증이 아니다.

| 선택 | 장점 | 제한/추가 승인 대상 |
|---|---|---|
| **A. 전용 tmpfs 확대 후 동일 topology calibration** | 기존 #191과 tmpfs 조건을 유지한다. 용량 부족이 host 다른 데이터에 전파되지 않게 격리 가능 | host 합산 **2GiB**, S3 tmpfs **1536MiB/컨테이너 메모리3GiB**를 새로 승인해야 한다. 내부 볼륨 인자도 그 범위에 맞는 TEST 값으로 검토해야 한다. 기존768MiB container cap로 tmpfs만 확대하지 않는다. |
| B. 새 disk-backed 전용 저장 루트 | tmpfs RAM 소비를 줄이고 디스크 경로를 관측할 수 있음 | 비교 조건이 바뀌며 PG/S3 디스크 I/O가 섞인다. Docker 명명 volume만으로 엄격한 크기 quota가 생기는 것은 아니므로 별도 quota/관측과 host·Docker 실저장 위치 예산이 필요하다. ‘disk라 안전’이라고 선택하지 않음. |
| C. 현재 상한 유지 | 새 설치/자원 위험 없음 |256MiB 생성·전송은 계속 BLOCKED. 이번 문서 Draft가 산출물이며 기존13MiB 결과만 인용 가능 |

A의 host2GiB 제안은 최대 입력288MiB를 가정한4F=1152MiB와 PNG/manifest/log/failure 보존 여유를 위한 것이다. fixture와 비교 root를 합산해야 하며 기존 root별128MiB 검사만 무작정 해제하지 않는다. S3는2final+미확정 part+추가 임시본이라는 **계획용4F=1152MiB 시나리오**와 제어 여유를 고려했지만 실제 내부 증폭의 상한을 입증하지 못했다. 따라서 각route 전/중 free/cgroup 메모리를 확인하고 미확정이면 중단해야 한다. 누적 객체를 삭제해 자리를 만드는 방식은 쓰지 않는다.

후속 승인이 나더라도 별도의 TEST 프로필/입력 수용 범위/실험용 max-file-size를 명시해야 한다. 기존 작은 generator와13MiB SHA 고정 검사를 전역 완화하는 방식은 제안하지 않는다. 큰 calibration 비용이 불확실하면 먼저 기존13MiB에서 part별 whole-hash 재읽기를 좁게 계측하는 별도 선택도 가능하다. 이는 소스 유도 가설을 실측으로 분해하는 작업이지 검증 제거·part 크기 변경을 미리 승인하는 것이 아니다. 이번에는 추가 계측도 하지 않는다.

Windows Job3GiB/PG512MiB·tmpfs192MiB/server heap512MiB/client256MiB/CPU각1은 우선 유지한다. S3 cap까지 합한 동시 상한은 host Job3GiB+S3 3GiB+PG0.5GiB이며 Docker/OS/bridge 여유는 별도로 필요하다. Blender가3GiB를 넘으면 정상 완료로 포장하지 않고 생성 FAIL로 끝낸다. 시간을 미리 보장할 수 없어 전체15분 안에 끝나는 분할 예산도 별도 승인 때 고정해야 한다. 예시는 생성300초/검증60초/각route120초×3/기동60초/회수60초=840초이며 **현재120초 child 제한을 변경하도록 이미 승인됐다는 뜻이 아니다.** SDK/업로드5초 timeout은 그대로다.

## 승인 뒤에도 지킬 실행 gate

1. 고정 source commit/tool SHA/신규 UUID/원장과 자원 예산을 먼저 남긴다. 생성은 사전 고정 프로필로1회만 한다. 실제 유효 EXR 크기/SHA/채널·compression·pixel type, Blender Combined 재읽기, Java 구조검사를 통과해야 다음으로 간다. 목표 크기 미달/초과·첫 예상 밖 실패면 멈춘다.
2. 생성된 실제 F와 peak/잔여 공간으로 capacity를 다시 계산한다. 메모리/디스크/시간 상한을 입증하지 못하면 transfer를 NOT RUN으로 남긴다. 최대값을 자동 확대하거나 입력을 다시 튜닝하지 않는다.
3. 통과할 때만 A→B→C 각1회다. 같은 실제 바이트와 whole SHA를 사용하고 제품 NORMAL 자격/Lease/round/fingerprint, exact version/COMPOSITE, Output1/Task·Job 완료와 Reader SHA를 확인한다. WorkerApplication 전체를 실행하지 않는 API fixture라면 그대로 명시한다.
4. N1은 calibration이다. p95/개선율/유의성/일반 우열을 주장하지 않는다. app body/payload/물리 I/O/NIC wire, process CPU/RSS/container memory.current를 섞지 않으며 센서가 없으면 null/NO_SENSOR다. 첫 timeout/실패 후 남은 모드는 NOT RUN이다.
5. 인증된 최종 완료 전 원본/저널을 삭제하지 않는다. 소유 disposable 자원만 회수하고 기존 DB/volume/자료는 보호한다. S3 객체 삭제/Abort/GC/권한 공격,512MiB·반복·다중 Worker·운영 활성화는 범위 밖이다.

이번에는 위 gate1의 **기존 상한 적합성에서 중단**했다. 새 한도 선택과 승인이 필요하며 제품 기능의 새 결함을 재현한 것은 아니다. #159/#157은 OPEN 유지하고 새 PR은 Draft 검토 대기한다.

## 정적 근거 원장

테스트/실험을 실행하지 않았으므로 test PASS나 run ID를 만들지 않는다. source main에서 다음 파일을 읽고 SHA256을 기록했다. 신규 보고서 최종 HEAD는 이 source와 구분한다.

| 파일 | SHA256 |
|---|---|
| `scripts/prepare_exr_measurement.py` | `3aebd1ebac7bee1109fbee625ea20fb3070698d86ee7eb210d8f693fcdb2cd6a` |
| `scripts/create_exr_fixture.py` | `6bffd506d62149c59796452b150694984592a12912e6c597e243f8e683c0d87d` |
| `scripts/compare_transfer_tiny.py` | `e0865b841e842fb91d3bbec14bb673e9d5719d04ebd79099323dcfe59d539e2e` |

문서 링크/소스 경로와 whitespace만 정적으로 확인한다. 이전 #191의12route PASS와 raw/hash는 불변이며 이번256MiB 결과로 재사용하지 않는다.
