# Multipart Complete·COMPOSITE·versionId 결합 검증 (#154)

## 결론

**정상 소형 Multipart의 대체 증거 경로가 storage Complete와 versionId 고정까지 연결됐다. B 운영 채택은 여전히 BLOCKED다.** #151의 strict ListParts 검사를 그대로 실행해 HELD를 재현한 뒤, 별도 모델에서 UploadPart 응답·지원 ListParts 필드·Complete의 실제 checksum 검사·정확한 version HEAD를 결합했다. 검증을 단순 생략해서 통과시킨 것이 아니다.

현재 증거는 synthetic5MiB+1MiB, 로컬 SeaweedFS4.55 한 run과 인메모리 pin이다. 실제 RenderGrid/DB/Blender·EXR 형식·버전 삭제 권한·내구성을 검증하지 않았다. [#153 설계 갱신](https://github.com/taejeongH/render-grid/pull/148)은 선행 검토 자료이며 수정하지 않았다. [#149](https://github.com/taejeongH/render-grid/pull/150)/[#151](https://github.com/taejeongH/render-grid/pull/152)도 변경하지 않았다. #154는 사용자 별도 실행 승인으로 착수했으며 [원시 허용 필드](seaweedfs-multipart-154-evidence.json)를 보존한다.

## 검증한 증거 사슬

| 단계 | 실제 관측 | 보장과 한계 |
|---|---|---|
| 서버 Create | SHA256/COMPOSITE로 전용 uploadId 생성 | attempt/round/fingerprint는 테스트 fixture, 실제 인증/DB 아님 |
| Worker 역할 UploadPart |5MiB·1MiB 모두200, 응답 `x-amz-checksum-sha256`가 설정한 SHA와 일치, ETag 수집 | signed checksum 헤더 이름 존재를 확인. JSON의 signedSha는 presign request에 넣은 기대값이지 wire 캡처가 아님 |
| strict ListParts |2개 모두 번호·size·ETag 일치, SDK part checksum은 둘 다 null | strict guard는 여전히 HELD. 이번에는 차이를 직접 필드별 기록 |
| 별도 사전 검사 | signed 기대 SHA·실제 part 응답 checksum, ordered manifest, number/size/ETag 대조 | storage checksum이 있으면 일치도 요구. 없다는 이유만으로 즉시 확정하지 않고 Complete 증거를 요구 |
| Complete의 part SHA 누락 |400 InvalidRequest | 이번 SHA256/COMPOSITE Create 조합의 관측이며 모든 S3 업로드에서 필수라는 주장은 아님 |
| Complete의 잘못된 part SHA |400 BadDigest | 저장 part와 다른 manifest checksum 거부 |
| Complete의 잘못된 최종 COMPOSITE |400 BadDigest | 잘못된 합성값 거부 |
| 올바른 Complete | 같은 manifest uploadId로200 | 위 오류 요청들이 완료 session을 소모하지 않은 뒤 정상 완료됨 |
| 정확한 완료 버전 HEAD | 응답versionId=HEAD versionId, size6,291,456, checksumType COMPOSITE, expected/응답/HEAD checksum 모두 일치 | latest를 추측해서 선택하지 않음 |
| 모의 pin | CONFIRMED, duplicate finish ALREADY_CONFIRMED, versionId 없는 모델 HELD | 실제 SQL/영속 journal/네트워크 손실 아님 |
| 다른 owner | 순수 모델 lookup에서 HELD | 실제 다른 Attempt의 S3 접근 권한 검증이 아님 |
| 정상 새 허가 PUT | 동일 key의 새 버전 생성 뒤 기존 pin HEAD와 진단 GET 유지 | 기존 URL 다른 bytes 재사용 실험이 아님 |
| 서버 정상 Abort | 별도 자기 MP204, 목록에서 그 upload 없음 | 객체 버전 삭제나 GC 권한 검증이 아님 |
| 권한·버전 삭제 | BLOCKED, 요청0 | 정책/플랫폼 승인 확인 전 우회하지 않음 |

이 실험의 strict 차이는 **SDK로 읽은 ListParts의 checksum null**이다. ETag는 원문도 같았으며 quote 차이는 없었다. 원시 XML/패킷 캡처는 아니다. #151은 당시 차이 필드를 남기지 못했으므로 이번 관측으로 과거 JSON을 고치거나 그 run의 원인을 소급 확정하지 않는다.

## 왜 ListParts 필드 생략만 한 것이 아닌가

기존 strict `PinModel.validManifest`는 유지했다. 별도 `CompletionEvidence.beforeComplete`는 다음을 모두 요구한다.

1. transferId/key/attempt/round/fingerprint/uploadId와 승인된 manifest가 같다.
2. part 번호가 연속이고 size/총합·5MiB 최소(마지막 제외)를 지킨다.
3. part마다 설정한 signed SHA, 실제200 응답 checksum, manifest SHA가 일치한다.
4. ListParts의 number/size/ETag가 일치한다. checksum이 존재하면 그 값도 일치해야 한다.
5. 앞 단계는 **READY_FOR_COMPLETE_PROOF**일 뿐 pin이 아니다. 서버 Complete에서 각 part SHA와 composite를 실제 검사한 뒤, Complete 응답의 versionId와 해당 HEAD를 검증해야 한다.

ETag는 opaque 식별자로 비교한다. 모델은 HTTP/XML의 바깥 인용부호 한 쌍만 정규화할 수 있으며 서로 다른 ETag·대소문자 값을 같은 것으로 취급하지 않는다. 이 run은 quote 정규화가 필요하지 않았다. ETag를 MD5/전체 SHA로 재해석하지 않는다.

공식4.55 [`ListParts`](https://github.com/seaweedfs/seaweedfs/blob/4.55/weed/s3api/filer_multipart.go#L1636-L1645)는 checksum 필드를 채우지 않고, [`Complete`](https://github.com/seaweedfs/seaweedfs/blob/4.55/weed/s3api/filer_multipart.go#L590-L626)는 저장 part checksum과 제공 checksum을 비교하고 composite를 계산한다. 이 소스 근거와 이번 런타임의400/200 결과는 별개 근거다. “ListParts가 없으니 Multipart는 불가”도, “모든 storage가 이 대체 계약을 지원한다”도 결론내리지 않는다.

## 전체 SHA와 고정 버전

- Worker가 주장한 전체 SHA256(hex): `999ea79c707bd5f1afe24d6eec91d1e98d9a70010f4fa41841a312655c9ac338`.
- 검증한 storage COMPOSITE: `qeSQjpjxMvLZQhXulpvEYJZ31PwL9LhTIxwU31bH7Rk=-2`.
- Complete와 HEAD의 정확한 versionId: `67141fcc6dcb9960e955edd07772b998`.
- 정상 새 허가로 생성한 다른 버전: `67141fcc672de704851fdae4496529fb`.

서버의 확정 판단 GET은 **0**, pin 이후 테스트 진단 GET은 **2**였다. 두 진단 GET에서만 원래6MiB 바이트의 전체 SHA를 대조했다. **이 사후 진단을 온라인 서버의 전체 SHA 검증으로 세지 않는다.** 부분 SHA/COMPOSITE는 강한 전송 무결성 근거지만 전체 파일 SHA로 변환되는 값이 아니다. 전체 SHA와 EXR 유효성은 신뢰 Worker의 주장으로 남는다. Worker 형식 검사 위임은 기존 서버 독립 검증을 바꾸는 별도 승인 사항이다.

업로드/완료의 식별자를 잃은 경우 모의 모델은 latest HEAD로 추측하지 않고 HELD를 반환했다. 중복 finish는 이미 아는 원래 versionId의 pin을 유지한다. 이는 Complete HTTP를 실제로 재전송하거나 TCP 응답을 버린 실험이 아니다. 영속 receipt 없이 잃은 완료 version을 복구하는 운영 절차도 아직 검증하지 않았다.

## 구현·실행 범위

기준 main `688ad95e1b6878fa1a7ed0750f75a3be1799ed4d`. 새 `spikes/seaweedfs154`는 #151의 순수 pin/strict 진단 소스를 별도 파일로 재사용하고, main의145 JSON/hash helper를 읽어 컴파일해 순수 함수만 호출했다. 기존 파일을 수정하거나 과거 하네스의 main/실제 실험을 재실행하지 않았다. `MultipartPinProbe`가 실제 S3 요청과 역할별 GET을 계수하고, `CompletionEvidence`는 대체 증거의 순수 사전/최종 검사다. 운영 Worker/Server/API/DB/Gradle/HTTP 업로드 경로 변경0이다.

실행은 새 run `5e6d38af455844b0bac973a2775bdca8`에서 단1회 **7.875초**, exit0이었다. 공식4.55 digest `sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352`, SDK v2 2.59.10, WHEN_REQUIRED checksum 계산/검증, 자동 retry0, JDK21이다. image/SDK 캐시는 재사용했다.

새 UUID loopback 포트/전용 버킷/임시 서버 credential만 사용했다. Worker 역할은 presigned URL을 쓰며 별도 Worker 저장소 credential/권한 공격은 없다. 새 자기 버킷의 versioning 활성화는 정상 준비에만 사용했다. 컨테이너 CPU1/RAM512MiB, data/tmp tmpfs96+16MiB, Java Xmx256MiB(ActiveProcessorCount2는 OS CPU quota 아님). 실제 논리 데이터64MiB 목표와 메타데이터를 포함한 tmpfs112MiB 예약을 구분한다. 해제된 옛 설치 합산 제한을 재적용하지 않았다.

실제 생성 요청 body는6,292,480바이트(6MiB+1KiB), 끝 시점 `/data du`6,492KiB였다. XML/checksum framing/응답·실제 wire bytes·물리 I/O·CPU/RSS/피크는 미계측이다. 성능 비교를 하지 않았으며 synthetic 바이트가 유효 EXR임을 주장하지 않는다.

정확한 ID/이름/issue/run/disposable/image와 기존 volume 없음 검사를 통과한 **자기 컨테이너만** 회수했고 임시 키 파일 삭제도 확인됐다. 버전/미완료 upload를 포함한 일회용 tmpfs 회수는 운영 HELD 객체 자동 삭제/GC 정책이 아니다. 기존 컨테이너/볼륨/이미지·DB·다른 worktree·사용자 원본은 변경하지 않았다. URL·키·개인경로·Authorization은 공개하지 않고 원시 안전 값만 JSON으로 보존한다.

## 테스트와 남은 채택 조건

Java **10 PASS**, Python 소유권 **4 PASS**, 독립 compile 성공. 순수 단위는 누락/변조 응답 checksum, 지원 필드 불일치, part 순서·size·ETag, attempt/round/fingerprint/uploadId 바인딩, Complete/HEAD composite/type, versionId 부재와 모의 ownership을 다룬다. 모델 대역 결과와 실제 S3 거부를 혼동하지 않는다. 로컬 링크/JSON/실행 도구 hash/구문/diff를 정적으로 확인한다.

**B 운영 채택은 계속 BLOCKED**다. 권한·DeleteObjectVersion·버전관리 변경/보존·GC·기발급 URL 보호는 실행0이며, 정상 Multipart 성공이 그 공백을 채우지 않는다. 기존 #93 Lease/currentAttempt/round/Candidate/stopped와 실제 DB 커밋/불명확 보존, ResultJournal 내구성, 다운로드 인증 및 EXR 신뢰 승인이 후속 조건이다. C의 final 권한 분리나 A의 full GET도 삭제 권한 문제를 자동 해결하지 않는다. #148/#150/#152는 수정·병합하지 않았다. 이번은 새 Draft PR이며 #154 OPEN을 유지한다.

```powershell
./gradlew.bat -p spikes/seaweedfs154 probeClasspath test --no-daemon
python scripts/test_verify_multipart_pin_154.py
# 별도 승인된 정상 소형 범위에서 새 UUID·소유 자원만 사용한다.
python scripts/verify_multipart_pin_154.py --run-id <새32자리소문자16진수>
```
