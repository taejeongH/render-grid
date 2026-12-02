# EXR 입력과 전송 측정 준비 도구 (#134 P0-1)

## 범위와 결론

main `b6d94ae563f6a62b26cecd26fcae6d00981f98b5` 기준이다. 운영 Server/Worker/API/DB/storage/설정 변경은 없다. 새 도구는 작은 EXR 생성·검사와 공통 측정 기록 준비만 한다. HTTP/S3 PUT/Multipart 전송,256MiB/1GiB 입력 생성, 반복 벤치마크는 **실행하지 않았다**. 성능 개선의 증거가 아니다.

실제 tiny smoke는 실패2회 뒤 정상1회다. 원본 실패를 덮어쓰지 않았고 각 UUID 루트와 [별도 evidence](exr-measurement-foundation-134-evidence.json)에 구분했다. 첫 실패는 media_type보다 file_format을 먼저 지정해 발생한 fixture API 오류였다. 두 번째는 multilayer image의 size/pixels가 직접 노출돼야 한다는 잘못된 가정이었다. 기존 `worker/src/test/resources/render/create_fixture.py`의 media_type 선행 설정과 `server/src/main/resources/output/preview.py`의 Combined 저장 방식을 재사용했다. [Blender 공식 ImageFormatSettings](https://docs.blender.org/api/current/bpy.types.ImageFormatSettings.html)의 media_type 설명도 확인했다. 최신 공식 문서와 실제5.2.3 관측을 구분한다.

## 실제 입력과 검사

`create_exr_fixture.py`는 factory empty Scene에서 cube/camera/light/material과 Value AOV Energy만 생성한다. 외부 blend/에셋, 사용자 원본, padding/random append, GPU를 사용하지 않는다. Cycles CPU1thread/1sample, adaptive OFF,32×32, frame1,ZIP 압축의 **실제 렌더**다. 임의 byte/image.save 입력이 아니다. 같은 작고 고정된 Scene을 HALF/FLOAT 두 설정으로 렌더했다.

| 항목 | HALF 요청 | FLOAT 요청 |
|---|---:|---:|
| 실제 파일 길이 |8,633B|13,251B|
| SHA-256 |`9a476443005dc08b5d32b3410e4c738819e4eb627ed4bbd9c1da0c036069ae8a`|`6e865623c196d67d8582b4b0994cfe31300df91f49a29fddbcf274a6d571607d`|
| part 수 / 총 채널 |5 /13|5 /13|
| Combined/Noisy Image |HALF|FLOAT|
| Depth/Normal/Energy |FLOAT|FLOAT|

OpenEXR 자체의 multipart(여러 이미지 part)와 **S3 Multipart 업로드는 서로 다른 개념**이다. 두 파일의 헤더는 multipart/version5122, 압축코드3(ZIP), dataWindow0,0~31,31이다. Combined4/Depth1/Normal3/Noisy Image4/Energy1 채널을 실제 모든 part 헤더에서 관측했다. HALF 요청이 모든 채널을16비트로 만든다고 가정하지 않는다.

Blender5.2.3 LTS가 각 EXR을 다시 연 뒤 기존 preview 방식으로 Combined를 별도 작은 PNG로 저장했다. 그 PNG를 재읽어32×32/픽셀 접근/유한값을 확인했다. **모든 AOV의 모든 픽셀을 디코딩하거나 정답 영상과 비교한 검증은 아니다.** `ValidateExrFixture.java`가 변경 없는 공통 `OutputFileValidator.validate()`로 실제 두 EXR의 chunk/구조를 검사했다. Python 헤더 관측기는 채널·part projection일 뿐 이 검증기를 대체하지 않는다. 파일 길이는 실제 파일의 논리 바이트이며 파일시스템 할당량·장치 물리 쓰기량이 아니다.

## 측정 기록 계약

`exr_measurement.py`의 schemaVersion1 허용 필드 검증과 JSON/CSV writer를 제공한다. runId/기준commit/configSHA/manifestSHA/route/warmup/environment/outcome을 기록한다. manifest에는 generatorVersion/Blender버전/실제 생성 방식/설정/논리 상대 이름/실제 파일 길이/SHA/채널·part가 있다. toolHashes는 실제 실행 도구 버전 증거다. fixture 파일은 미래 HTTP_DISK/S3_PUT/S3_MULTIPART가 **동일 SHA의 원본을 그대로** 쓰도록 전달할 수 있다. 현재 실행 adapter는 FIXTURE_ONLY이며 실제 전송 adapter는 없다.

단계8개: generation/preflight/hash/authorize/transfer/verify/finalize_adopt/reader. 단계마다 elapsed_ms,process_cpu_seconds,sampled_rss_peak_bytes,heap_peak_bytes,network_bytes,actual_body_bytes,retry_count,timeout_count,disk_physical_bytes 행을 둔다. 값은 단위를 명시하고 MEASURED/UNMEASURED/UNSUPPORTED를 구분한다. 미측정은 null+정해진 reason이며0으로 채우지 않는다. 중복·누락행/잘못된단위/음수·NaN/자유형식 secret·URL 필드를 거부한다. 실패 outcome와 timeout 계수를 보존하며 원문 예외는 공개하지 않는다.

이번 smoke의 generation은 **자기 Blender 프로세스**, preflight는 **자기 Java 검증 프로세스**다. CPU와50ms 간격 RSS 표본을 수집했다. generation2625ms/CPU2.15625초/RSS표본peak292,679,680B, Java preflight891ms/CPU0.75초/RSS표본peak95,928,320B다. 이 시간에는 프로세스 기동·로딩·관측 비용이 포함된다. hash elapsed0ms는 이 짧은 입력과 이번 clock 해상도의 관측값이며 비용이 없다는 뜻이 아니다.

Server/Worker/Storage는 기동하지 않았다. 따라서 서버 heap/RSS/CPU, 실제 NIC byte, 디스크 장치 I/O, 전송량·재시도·authorize/verify/finalize/reader 비용은 **UNMEASURED/NOT_EXECUTED**다. 전체 JVM을 서버 비용으로 오인하지 않는다. sampled RSS는 OS peak가 아니고 모니터링 overhead도 미측정이다. 미래 adapter의 환경·관측기 확장은 별도 코드 검토가 필요하다.

## 재현과 안전 예산

Windows의 기존 `WindowsScope`를 재사용한다. 새 UUID의 `exr-fixture-{run}` leaf만 만들고 기존 루트/상대경로/symlink 부모를 거부한다. 기존 자료를 이동·정리하지 않는다. loopback 포트·Docker·DB·S3가 필요 없다. 각 Blender120초/Java45초/전체900초,생성파일16MiB,Job Object3GiB/CPU affinity1개,Java heap128MiB다. 메모리4GiB와디스크512MiB 여유를 사전검사한다. 디스크 상한은50ms 관측이며 강제 quota가 아니다. 출력 크기를 확대하는 실행은 이 도구의 현재 승인 범위를 벗어난다.

```powershell
./gradlew.bat :output-validation:compileJava --no-daemon
python -m unittest discover -s scripts -p test_exr_measurement.py
python scripts/prepare_exr_measurement.py --blender '<Blender5.2 blender.exe>' --parent '<이미 존재하는 전용 부모>' --run-id '<새 소문자32hexUUID>'
```

실행 전 C약23.82GB/E약463.57GB 여유를 확인했다. RAM은 CIM 접근이 거부돼 GlobalMemoryStatusEx의4GiB 여유 gate를 사용했다. 실제 성공 run의 BlenderPID32480/JavaPID37648은 exit0이고 Job Object 종료 확인을 남겼다. 생성파일 종료시40,916B,컨테이너·볼륨·서버·전송 생성0이다. 처음2실패도 자기 Job 회수가 성공했다. private stdout과 원본EXR/decodedPNG는 자기 ignored run 루트에 보존하며 자동 삭제하지 않는다. 공개 evidence에는 secret·URL·개인 절대경로가 없다.

## 후속256MiB/1GiB 계획과 P0-2

이번에는 큰 입력을 만들지 않는다. 해상도×채널별바이트×픽셀 수는 **비압축 입력량 추정**일 뿐 압축 EXR의 실제 파일 크기 보장이 아니다. 예를 들어 현재13채널에서 HALF 요청은8HALF+5FLOAT=36B/pixel, FLOAT 요청은52B/pixel이다. 실제 ZIP 크기는 렌더 내용·압축·part overhead에 따라 달라진다. 목표 크기를 맞추려고 padding하거나 무단으로 해상도·샘플·압축을 바꾸지 않는다. 후속 승인에서 대표 Scene/패스/압축과 실제 크기 허용 범위를 먼저 정하고 파일 자체를 검증해야 한다.

P0-2는 동일manifestSHA/fileSHA를 HTTP_DISK와S3_PUT(추후MP)에 적용하고 AB/BA 대응블록3~5개, warmup 포함/제외를 명시한다. 전송전 Worker검증과 파일해시는 동일하게 두고 UI/Blender렌더 비용과 전송 비용을 분리한다. 단계별 시간·프로세스 자원·wire/logical/physical byte·재전송량·Lock대기/보유·Heartbeat/취소 지연은 관측 가능한 것만 추가한다. 표본별값/중앙값/범위를 제시하고 N3~5로P95·통계 우열을 주장하지 않는다.

1GiB 전송 소요시간·개선율을 현재 tiny 값에서 외삽하지 않는다. 원본·HTTP staging/결과·S3각version·다운로드·실패잔여와 DB/메타데이터 공간을 합산한 별도 예산 및 중단조건이 필요하다. PUT5초 timeout 변경,Multipart/GC/권한 공격/운영 활성화는 이번 범위가 아니다.

## 검증 결과

Python 관련 단위12 PASS,공통 Java검증기 컴파일 PASS,실제 tiny smoke2 FAIL+1 PASS다. 실패는 위 fixture/관측기 가정이며 제품 결함으로 보고하지 않는다. 기존 HTTP/Reader/Worker 회귀 근거는 main 보고서를 재사용했다. 제품 코드 변경이 없고 실전송하지 않으므로 전체 Java/DB/Blender E2E를 반복하지 않았다. 스크립트·문서 정적검사와 허용필드 증거검사를 수행했다. 대형 입력·전송·성능 비교는 NOT TESTED다.
