"""새 run의 공식 SeaweedFS와 독립 SDK만 실행하며 기존 Docker 자원은 건드리지 않는다."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import subprocess
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
IMAGE = "chrislusf/seaweedfs@sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352"
ISSUE = "149"


def owned(info, identifier, run):
    labels = info.get("Config", {}).get("Labels", {})
    return (info.get("Id") == identifier and info.get("Name") == "/rendergrid-issue149-" + run
            and labels.get("io.rendergrid.issue") == ISSUE and labels.get("io.rendergrid.run") == run
            and labels.get("io.rendergrid.disposable") == "true"
            and info.get("Config", {}).get("Image") == IMAGE
            and all(m.get("Type") != "volume" for m in info.get("Mounts", [])))


def validate_run(run):
    if not re.fullmatch("[a-f0-9]{32}", run):
        raise ValueError("새 run ID는 32자리 소문자16진수여야 합니다.")


def command(args, timeout=20):
    result = subprocess.run(args, capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError("전용 실행 명령이 실패했습니다. 종료코드=" + str(result.returncode))
    return result.stdout.decode("utf-8").strip()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--prior-run")
    args = parser.parse_args()
    validate_run(args.run_id)
    run = args.run_id
    prior_seconds, prior_body_bytes = 0, 0
    if args.prior_run:
        validate_run(args.prior_run)
        prior_root = ROOT / "data/issue149" / args.prior_run
        if prior_root.is_symlink() or prior_root.is_junction() or (prior_root / ".issue149-owned").read_text() != args.prior_run:
            raise ValueError("이전 자기 run 표식이 다릅니다.")
        previous = json.loads((prior_root / "run-evidence.json").read_text())
        prior_seconds = previous["elapsedSeconds"]
        prior_body_bytes = previous.get("logicalClientBodyBytes", 0)
        if not 0 <= prior_seconds < 850 or not 0 <= prior_body_bytes < 64 * 1024**2:
            raise ValueError("이전 실행이 재시도 안전 예산을 넘었습니다.")
    work = ROOT / "data/issue149" / run
    if work.exists() or any(p.is_symlink() or p.is_junction() for p in (work, work.parent, work.parent.parent)):
        raise ValueError("기존 경로나 링크를 실행 루트로 사용하지 않습니다.")
    if shutil.disk_usage(ROOT).free < 8 * 1024**3 or shutil.disk_usage(Path.home().anchor).free < 4 * 1024**3:
        raise ValueError("물리 여유 공간이 안전 하한보다 작습니다.")
    image = json.loads(command(["docker", "image", "inspect", IMAGE]))[0]
    classpath_file = ROOT / "spikes/seaweedfs149/build/classpath.txt"
    classpath = classpath_file.read_text(encoding="utf-8")
    work.mkdir(parents=True)
    (work / ".issue149-owned").write_text(run)
    access, secret, worker_access, worker_secret = [secrets.token_hex(20) for _ in range(4)]
    bucket = "issue149-" + run
    config = work / "private-s3.json"
    config.write_text(json.dumps({"identities": [
        {"name": "owned-admin", "credentials": [{"accessKey": access, "secretKey": secret}], "actions": ["Admin", "Read", "List", "Write"]},
        {"name": "owned-worker", "credentials": [{"accessKey": worker_access, "secretKey": worker_secret}], "actions": ["Write:" + bucket + "/incoming/*"]}
    ]}))
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0)); port = reservation.getsockname()[1]
    start = time.monotonic()
    result = {"runId": run, "image": IMAGE, "imageReportedSizeBytes": image["Size"], "runtimeDeadlineSeconds": 900,
              "testDataBudgetBytes": 512 * 1024**2, "containerMemoryMiB": 1024, "dataTmpfsMiB": 448,
              "cpuLimit": 1, "containerRemoved": False, "credentialsRemoved": False, "status": "RUNNING"}
    result["priorAttemptSeconds"] = prior_seconds
    result["priorAttemptLogicalBodyBytes"] = prior_body_bytes
    identifier = None
    primary = None
    try:
        identifier = command(["docker", "create", "--pull", "never", "--name", "rendergrid-issue149-" + run,
            "--label", "io.rendergrid.issue=" + ISSUE, "--label", "io.rendergrid.run=" + run,
            "--label", "io.rendergrid.disposable=true", "--memory", "1024m", "--cpus", "1", "--pids-limit", "128",
            "--tmpfs", "/data:rw,size=469762048,mode=1777", "--tmpfs", "/tmp:rw,size=16777216",
            "--mount", "type=bind,source=" + str(config.resolve()) + ",target=/config/s3.json,readonly",
            "-p", "127.0.0.1:" + str(port) + ":8333", "--entrypoint", "/usr/bin/weed", IMAGE,
            "mini", "-dir=/data", "-ip=127.0.0.1", "-ip.bind=0.0.0.0", "-s3.config=/config/s3.json",
            "-volume.max=6", "-master.volumeSizeLimitMB=64"])
        info = json.loads(command(["docker", "inspect", identifier]))[0]
        if not owned(info, identifier, run):
            raise RuntimeError("새 컨테이너 소유권이 다릅니다.")
        command(["docker", "start", identifier])
        endpoint = "http://127.0.0.1:" + str(port)
        for _ in range(120):
            try:
                urllib.request.urlopen(endpoint, timeout=1).close(); break
            except urllib.error.HTTPError as failure:
                if failure.code in (200, 403): break
            except (OSError, urllib.error.URLError): pass
            if time.monotonic() - start > 60: raise RuntimeError("전용 S3 준비 제한시간 초과입니다.")
            time.sleep(0.25)
        else:
            raise RuntimeError("전용 S3 준비 실패입니다.")
        java_args = work / "java.args"
        values = ["-Xmx384m", "-XX:ActiveProcessorCount=2", "-cp", classpath, "io.rendergrid.spike.IntegrityProbe", endpoint, bucket, str(work / "api-evidence.json")]
        java_args.write_text("\n".join('"' + s.replace("\\", "\\\\").replace('"', '\\"') + '"' for s in values), encoding="utf-8")
        env = {**os.environ, "SPIKE_ACCESS": access, "SPIKE_SECRET": secret, "SPIKE_WORKER_ACCESS": worker_access, "SPIKE_WORKER_SECRET": worker_secret}
        # 예외 원문이나 서명 URL이 포함될 수 있는 표준 출력은 공개·파일 저장하지 않는다.
        probe = subprocess.run([shutil.which("java") or "java", "@" + str(java_args)], capture_output=True, env=env, timeout=max(1, 870 - prior_seconds - (time.monotonic() - start)))
        result["javaExitCode"] = probe.returncode
        result["discardedProcessOutputBytes"] = len(probe.stdout) + len(probe.stderr)
        if (work / "api-evidence.json").exists():
            api = json.loads((work / "api-evidence.json").read_text())
            result["logicalClientBodyBytes"] = api["logicalClientBodyBytes"]
        result["ownedDataUsedKiB"] = int(command(["docker", "exec", identifier, "du", "-sk", "/data"]).split()[0])
        result["status"] = "EXECUTED" if probe.returncode == 0 else "FAIL_OR_BLOCKED"
        if probe.returncode: raise RuntimeError("독립 SDK 검증이 실패했습니다.")
    except Exception as failure:
        primary = failure
        result["status"] = "FAIL_OR_BLOCKED"
        result["errorType"] = type(failure).__name__
        raise
    finally:
        errors = []
        if identifier:
            try:
                info = json.loads(command(["docker", "inspect", identifier]))[0]
                if not owned(info, identifier, run): raise RuntimeError("정확한 소유권이 불명확하여 회수하지 않습니다.")
                command(["docker", "rm", "-f", identifier]); result["containerRemoved"] = True
            except Exception as failure: errors.append(failure)
        try:
            config.unlink(); result["credentialsRemoved"] = True
        except Exception as failure: errors.append(failure)
        result["elapsedSeconds"] = time.monotonic() - start
        result["cleanupErrorTypes"] = [type(e).__name__ for e in errors]
        result["toolSha256"] = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
        result["probeSha256"] = hashlib.sha256((ROOT / "spikes/seaweedfs149/src/main/java/io/rendergrid/spike/IntegrityProbe.java").read_bytes()).hexdigest()
        (work / "run-evidence.json").write_text(json.dumps(result, indent=2))
        if errors: raise ExceptionGroup("전용 실험 자원 회수에 실패했습니다.", ([primary] if primary else []) + errors)


if __name__ == "__main__":
    main()

