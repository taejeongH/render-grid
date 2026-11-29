# #159 Worker S3 최초 FAIL 후 원인 규명과 정상 검증

PR167 Draft의 후속 검증이다. [원래 FAIL 기록](s3-worker-single-put-159.md)과 JSON은 변경하지 않았다. 새 결과는 [별도 허용 정보 JSON](s3-worker-single-put-159-diagnosis-evidence.json)에 보존한다. PR166이 병합된 main `5c6311f49a2558edebbd59138f10a7dfa74ce05a`를 B 브랜치에 정상 merge했다. 문서와 통합 테스트의 충돌은 Reader/Worker 두 기능을 모두 보존해 해결했으며 루트 main/다른 Draft는 변경하지 않았다.

## 최초 FAIL과 새 재현의 구분

원래 run58e의141.688초 FAIL은 여전히 원인 UNKNOWN이다. 해당 raw observed/resource JSON의 SHA-256이 이전 공개 evidence에 저장한 값과 같은지 확인했다. 새 재현을 근거로 과거 실패 원인을 소급 확정하지 않는다.

새 run b7da145794214879aa689d779c317e2f에서는 같은 제품/fixture 동작에 증거 보존만 보강했다. Job/Attempt FAILED, failure_reason=ASSET_EXTERNAL을 DB cleanup 전에 기록했다. 이 run의 execution.json은 `essentials_brushes-gp_draw.blend`라는 Blender 기본 Grease Pencil brush library의 ZIP 외부 참조를 보고했다. 테스트가 use_empty=False factory 씬을 사용한 것이 원인이다. brushes/libraries를 제거하는 코드만으로 해당 참조가 사라졌다고 가정했었다. 기존 render.py의 외부 에셋 거부는 올바르게 작동했고 S3 검증 문제로 단정할 근거는 없다.

별도로 private Worker 로그는 Windows 인코딩이 섞여 있었다. helper의 엄격 UTF-8 읽기가 MalformedInputException을 내 원래 assertion을 덮고 Worker 정리 코드 전으로 빠지는 테스트 결함을 확인했다. 전체 Windows Job 회수는 성공했지만 관측기 자체가 실패를 가린 점을 별도로 기록한다. 이 run은 실제 E2E FAIL로 보존하며 PASS로 재해석하지 않는다.

## 최소 수정 — 제품 코드 변경0

- fixture를 use_empty=True로 시작하고 cube/camera/light를 명시했다. 저장 전 외부 blend_paths가 없음을 assert한다. 제품의 ZIP/외부 에셋 검사와 S3 정책을 완화하지 않았다.
- 기존68B 합성 PNG용 TEST 허가 cap1024바이트는 실제 렌더 결과의 예산과 달랐다. 이 runner에서만 TEST cap64KiB를 명시했다. 수정 후 실제 PNG는1503바이트였다. 운영 기본값/서버 업로드 정책은 변경하지 않았고 다른 통합 테스트의 기본 cap1024도 유지한다.
- TEST_RUN_ROOT 아래 application/Worker/Blender 로그와 fixture를 남기고 DB cleanup 전 Job/Attempt/failure_reason, HTTP 상태 코드와 최소 receipt stage를 기록한다. raw journal/복구 secret/URL은 export하지 않는다.
- 로그 원문 바이트는 변경하지 않고 손상된 문자를 대체해 상태 코드만 추출한다. UTF-8/Windows 바이트 대역을 검사했다. snapshot 실패는 원래 오류에 suppressed로 보존하며 Worker 종료를 건너뛰지 않는다.

## 수정 후 실제 정상1건 PASS

run19df0f016df346b89d382e15715afad0,65.813초. 실제 Blender5.2.3 LTS(e13b728c6880)와 독립 WorkerApplication JVM을 사용했다. SQL fixture의 Project/Job/PENDING Task에서 시작하므로 실제 Job 제출 UI/API 검증은 아니다.

Worker가 직접 register/Heartbeat/claim/start하고 새 .blend를 렌더했다. 이후 공통 PNG 구조/whole SHA 검사, presigned PUT, exact-version HEAD 검증, NORMAL finalize를 실제 서버·PostgreSQL·SeaweedFS에서 진행했다. S3 RenderOutput의 정확한 version과 SHA를 확인했고 Task/Attempt/Job COMPLETED를 검사했다. product Reader의 원본 다운로드200도 같은 바이트였다. 직접 Storage GET은 테스트의 사후 진단이며 Worker가 S3 credential을 받는 경로가 아니다.

- PNG24×20,1503바이트. SHA-256 `6af37b730b22a915e0d57dea88032907421071054cf390ffe34b9d15a4f58f0b`.
- 고정 version `67138d9f11a112e11d407890cd2f6d01`.
- Worker PID35708, fixture Blender PID28008. Worker 자식 PID3개를 관측했으나 probe/render별 역할을 따로 식별한 기록은 아니다.
- Worker 시작 관측07:08:23.558461800Z, 완료 관측07:08:33.036589400Z. 시작 이후 약9.48초에는 Worker 기동/claim/준비/렌더/제출이 모두 포함되므로 순수 렌더 시간으로 해석하지 않는다.
- 서버 최종 인증 처분 후 로컬 journal/receipt 디렉터리가 비었고 Worker 종료를 확인했다. 중간 영수증 단계는 실시간 전수 수집하지 않았다. 단계별 동작은 코드 및 별도 대역 테스트와 구분한다.

## 테스트와 한계

이번 새 helper4 PASS와 main merge 호환 서버 최소 회귀19 PASS를 수행했다. 기존 Worker31/local2는 제품 source hash가 같아 앞선 결과를 재사용했다. PR 고유 Java 단위56 PASS, Python runner2 PASS다. 실제 E2E는 이번2회 중 재현1 FAIL/수정 후1 PASS이며 원래58e까지 포함하면3회1 PASS/2 FAIL이다. 단위와 실제 결과를 합산해 성공률을 만들지 않는다.

실행 명령:

```text
./gradlew :server:test --tests '*WorkerS3EvidenceTest' --tests '*OutputValidatorTest' --tests '*OutputHttpTest' --tests '*OutputQueryHttpTest' --no-daemon
python -m unittest scripts.test_verify_worker_s3
```

새2run 합124.970초, 원래 run 포함266.658초다. 각 run 시작 시 runner/통합 테스트/Worker 제품 소스 해시를 고정했다. 새 실패와 정상 사이 Worker 제품 해시는 동일하다. 작은 정상 입력만 검증했고 처리량/메모리 peak/대용량 EXR 성능은 측정하지 않았다.

실제 process 재시작 복구, 실제 CANDIDATE 재할당·중단 확인 경합, 네트워크 응답 유실, Lease/취소, JDBC commit unknown은 추가 실행하지 않았다. 응답 유실/새 recovery 객체 재개는 기존 loopback 대역 결과다. upload OFF/read ON은 PR166의 선행 결과만 있으며 이번 정상 Worker run에서 별도로 재실행하지 않았다. Storage 권한/version DELETE 공격0, MP/GC0이며 운영 활성화 근거로 사용하지 않는다.

## 자원과 보존

각 run은 새 UUID·loopback 포트·전용 DB/schema·버킷·credential·디렉터리만 사용했다. PG1CPU/512MiB/tmpfs192MiB, S31CPU/768MiB/tmpfs256+16MiB, 새 프로세스 트리는 Windows Job3GiB/CPU affinity, Worker heap256MiB/서버 heap512MiB로 제한하고900초 내 종료했다. 새2run의 컨테이너4개와 자격 파일2개, 두 Windows Job을 소유 ID/라벨 확인 후 회수했다. 기존 컨테이너/볼륨/원본과 다른 worktree는 변경하지 않았고 이미지 캐시는 남겼다.

private 로그와 .blend는 각 run의 ignored 소유 data 루트에 보존한다. 민감한 journal 원문을 공개하지 않으며 자동 정리/GC를 추가하지 않았다. 원래58e 실패 자료는 변경하지 않았다. PR167은 Draft, #159는 OPEN으로 유지하며 추가 실험/병합은 자동 실행하지 않는다.
