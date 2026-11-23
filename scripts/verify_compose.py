"""전용 Compose 환경의 실제 렌더링 API와 Vite 프록시를 검증한다."""

from metadata_client import ensure_metadata
import argparse
import hashlib
import io
import json
from pathlib import Path
import time
import urllib.parse
import urllib.request
import zipfile


def request(base, path, data=None, content_type=None):
    headers = {} if content_type is None else {"Content-Type": content_type}
    with urllib.request.urlopen(urllib.request.Request(base + path, data=data, headers=headers), timeout=120) as response:
        return response.read()


def json_request(base, path, data=None):
    payload = None if data is None else json.dumps(data).encode()
    return json.loads(request(base, path, payload, "application/json" if data is not None else None))


# 예상 상태까지 제한 시간 안에 기다리고 다른 최종 실패 상태는 즉시 검증 실패로 처리한다.
def wait_status(base, job_id, expected):
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        job = json_request(base, f"/api/v1/jobs/{job_id}")
        if job["status"] == expected:
            return job
        if job["status"] in ("FAILED", "PARTIALLY_COMPLETED", "CANCELLED"):
            raise AssertionError(f"Job {job_id}의 예상하지 못한 종료: {job}")
        time.sleep(1)
    raise AssertionError(f"Job {job_id}의 {expected} 대기 시간이 초과되었습니다.")


def upload(base, fixture_directory, result_directory):
    archive = io.BytesIO()
    with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as output:
        for name in ("png", "exr", "multilayer", "slow"):
            output.write(fixture_directory / f"{name}.blend", f"{name}.blend")
    boundary = "rendergrid-compose-verification-boundary"
    (result_directory / "project.zip").write_bytes(archive.getvalue())
    payload = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="compose.zip"\r\n'
               'Content-Type: application/zip\r\n\r\n').encode() + archive.getvalue() + f"\r\n--{boundary}--\r\n".encode()
    return json.loads(request(base, "/api/v1/projects", payload, f"multipart/form-data; boundary={boundary}"))


def create_job(base, project_id, blend_file, scene_name, end_frame):
    ensure_metadata(base, project_id, blend_file)
    return json_request(base, "/api/v1/jobs", {"projectId": project_id, "blendFile": blend_file,
                        "sceneName": scene_name, "startFrame": 1, "endFrame": end_frame})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--fixture-directory", type=Path)
    parser.add_argument("--result-directory", type=Path, required=True)
    parser.add_argument("--check-preserved", action="store_true", help="재기동 후 기존 결과·프로젝트를 비교한다.")
    args = parser.parse_args()
    base = args.base_url.rstrip("/")
    args.result_directory.mkdir(parents=True, exist_ok=True)
    assert b'<!doctype html>' in request(base, "/").lower(), "Vite HTML 응답이 없습니다."
    assert json_request(base, "/actuator/health")["status"] == "UP"
    # 재기동 비교는 기존 요약의 결과 해시를 사용하며 새 Job을 생성하지 않는다.
    if args.check_preserved:
        summary = json.loads((args.result_directory / "summary.json").read_text(encoding="utf-8"))
        project = json_request(base, f'/api/v1/projects/{summary["projectId"]}')
        assert set(project["blendFiles"]) == {"png.blend", "exr.blend", "multilayer.blend", "slow.blend"}
        for job_id in summary["jobs"]:
            assert json_request(base, f"/api/v1/jobs/{job_id}")["status"] == "COMPLETED"
        for file_name, digest in summary["sha256"].items():
            job_id, frame = Path(file_name).stem.split("-")
            original = request(base, f"/api/v1/jobs/{job_id}/outputs/{frame}/download")
            assert hashlib.sha256(original).hexdigest() == digest, file_name
        print("재기동 후 프로젝트·Job·확정 결과 6개의 SHA-256 보존 검증 통과")
        return
    if args.fixture_directory is None:
        parser.error("새 렌더링 검증에는 --fixture-directory가 필요합니다.")
    workers = json_request(base, "/api/v1/workers")
    assert {"worker-1", "worker-2"}.issubset({worker["name"] for worker in workers})
    project = upload(base, args.fixture_directory, args.result_directory)
    project_id = project["id"]
    summary = {"projectId": project_id, "jobs": [], "sha256": {}}
    for name in ("png", "exr", "multilayer"):
        query = urllib.parse.urlencode({"blendFile": f"{name}.blend"})
        metadata = ensure_metadata(base, project_id, f"{name}.blend")
        scene_name = metadata["scenes"][0]["name"]
        job = create_job(base, project_id, f"{name}.blend", scene_name, 2)
        job_id = job["jobId"]
        wait_status(base, job_id, "COMPLETED")
        outputs = json_request(base, f"/api/v1/jobs/{job_id}/outputs")
        assert len(outputs) == 2, outputs
        for frame in (1, 2):
            path = f"/api/v1/jobs/{job_id}/outputs/{frame}"
            original = request(base, path + "/download")
            preview = request(base, path + "/preview")
            assert preview.startswith(b"\x89PNG\r\n\x1a\n"), "PNG 미리보기가 아닙니다."
            assert original == request(base, path + "/download"), "미리보기 생성 후 원본이 변경되었습니다."
            if name == "multilayer":
                assert b"UserAOV" in original, "EXR에 사용자 AOV 채널이 없습니다."
            suffix = "png" if name == "png" else "exr"
            file_name = f"{job_id}-{frame}.{suffix}"
            (args.result_directory / file_name).write_bytes(original)
            summary["sha256"][file_name] = hashlib.sha256(original).hexdigest()
        archive = request(base, f"/api/v1/jobs/{job_id}/outputs/download")
        with zipfile.ZipFile(io.BytesIO(archive)) as output_zip:
            assert len(output_zip.namelist()) == 2
            assert output_zip.testzip() is None
        summary["jobs"].append(job_id)
        print(f"{name}: Job {job_id}, 2프레임 완료·원본·미리보기·ZIP 검증 통과")
    slow_job = create_job(base, project_id, "slow.blend", scene_name, 1)
    wait_status(base, slow_job["jobId"], "RUNNING")
    request(base, f'/api/v1/jobs/{slow_job["jobId"]}/cancel', b"")
    wait_status(base, slow_job["jobId"], "CANCELLED")
    summary["cancelledJobId"] = slow_job["jobId"]
    (args.result_directory / "summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    print("취소·중단 확인 검증 통과. 재기동 비교용 summary.json을 저장했습니다.")


if __name__ == "__main__":
    main()
