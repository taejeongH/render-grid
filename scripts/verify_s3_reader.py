"""새 UUID 소유 PostgreSQL과 SeaweedFS에서 작은 Reader 검증만 실행한다."""
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]
IMAGE = "chrislusf/seaweedfs@sha256:340bc0cbb1eb0da6472bd45a7225dd9a48bae6d72771c98ead52200b5abd4352"

SEAWEED_ARGS = ["mini", "-dir=/data", "-ip=127.0.0.1", "-ip.bind=0.0.0.0", "-s3.config=/config/s3.json", "-volume.max=2", "-master.volumeSizeLimitMB=64"]

def owned(info, identifier, name, run):
    labels = info.get("Config", {}).get("Labels", {})
    return (info.get("Id") == identifier and info.get("Name") == "/" + name
            and labels.get("io.rendergrid.run") == run and labels.get("io.rendergrid.issue") == "159"
            and labels.get("io.rendergrid.disposable") == "true"
            and not any(mount.get("Type") == "volume" for mount in info.get("Mounts", [])))

def command(*args, timeout=30):
    result = subprocess.run(args, capture_output=True, text=True, encoding="utf-8", timeout=timeout)
    if result.returncode: raise RuntimeError("전용 도구 실패: " + args[0])
    return result.stdout.strip()

def port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]

def main():
    run = os.environ.get("READER_RUN", uuid.uuid4().hex)
    if len(run) != 32 or any(value not in "0123456789abcdef" for value in run): raise ValueError("run ID가 올바르지 않습니다.")
    directory = ROOT / "data" / ("reader-" + run)
    directory.mkdir(parents=True, exist_ok=False)
    credentials = directory / "credentials.json"
    access, secret, password = secrets.token_hex(12), secrets.token_hex(24), secrets.token_hex(24)
    credentials.write_text(json.dumps({"identities":[{"name":"temporary-reader","credentials":[{"accessKey":access,"secretKey":secret}],"actions":["Admin","Read","Write","List","Tagging"]}]}), encoding="utf-8")
    pg_port, s3_port = port(), port()
    identifiers = []
    evidence = {"run":run,"budgetSeconds":900,"fixture":"새 2x2 PNG / 실제 Worker와 Blender 미실행","containersRemoved":[],"credentialRemoved":False}
    started = time.monotonic()
    primary_failure = None
    try:
        for role, image, memory, extra in (
            ("postgres", "postgres:17-alpine", "512m", ["--tmpfs","/var/lib/postgresql/data:rw,size=192m", "-p",f"127.0.0.1:{pg_port}:5432","-e","POSTGRES_USER=rendergrid","-e",f"POSTGRES_PASSWORD={password}","-e","POSTGRES_DB=rendergrid"]),
            ("seaweed", IMAGE, "768m", ["--tmpfs","/data:rw,size=256m","--tmpfs","/tmp:rw,size=16m","-p",f"127.0.0.1:{s3_port}:8333","--mount",f"type=bind,source={credentials},target=/config/s3.json,readonly"]),
        ):
            name = "rendergrid-reader-" + role + "-" + run
            args = ["docker","create","--name",name,"--cpus","1","--memory",memory,"--label","io.rendergrid.issue=159","--label","io.rendergrid.run="+run,"--label","io.rendergrid.disposable=true",*extra,image]
            expected = None
            if role == "seaweed":
                expected = SEAWEED_ARGS
                args.extend(expected)
            identifier = command(*args)
            identifiers.append((identifier,name))
            info = json.loads(command("docker","inspect",identifier))[0]
            if expected is not None and info["Config"]["Cmd"] != expected: raise RuntimeError("전용 SeaweedFS 인자 검증 실패")
            if any(mount.get("Type") == "volume" for mount in info.get("Mounts",[])): raise RuntimeError("기존 또는 영속 볼륨을 허용하지 않습니다.")
            command("docker","start",identifier)
        deadline = started + 900
        for _ in range(60):
            result = subprocess.run(["docker","exec",identifiers[0][0],"pg_isready","-U","rendergrid"],capture_output=True)
            try:
                with socket.create_connection(("127.0.0.1",s3_port),timeout=1): ready = True
            except OSError: ready = False
            if result.returncode == 0 and ready: break
            time.sleep(0.5)
        else: raise RuntimeError("전용 저장소 준비 제한 초과")
        env = os.environ.copy()
        env.update(TEST_DB_URL=f"jdbc:postgresql://127.0.0.1:{pg_port}/rendergrid",TEST_DB_USERNAME="rendergrid",TEST_DB_PASSWORD=password,
                   TEST_S3_ENDPOINT=f"http://127.0.0.1:{s3_port}",TEST_S3_ACCESS_KEY=access,TEST_S3_SECRET_KEY=secret,
                   TEST_S3_BUCKET="reader-"+run,TEST_PUT_EVIDENCE=str(directory/"observed.json"),JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -Xmx512m")
        with (directory/"private-gradle.log").open("w",encoding="utf-8") as log:
            completed = subprocess.run([str(ROOT/"gradlew.bat"),":server:integrationTest","--tests","*ResultTransferPutIntegrationTest.realReaderPinsOriginalVersionStreamsMixedZipAndSurvivesUploadRollback","--no-daemon"],cwd=ROOT,env=env,stdout=log,stderr=subprocess.STDOUT,timeout=max(1,deadline-time.monotonic()))
        evidence["testExitCode"] = completed.returncode
        evidence["elapsedBeforeCleanupSeconds"] = round(time.monotonic()-started,3)
    except Exception as failure:
        evidence["failureType"] = type(failure).__name__
        primary_failure = failure
    finally:
        cleanup_failures = []
        for identifier,name in reversed(identifiers):
            try:
                info = json.loads(command("docker","inspect",identifier))[0]
                if not owned(info,identifier,name,run): raise RuntimeError("소유권 확인 실패: 회수 중단")
                command("docker","rm","-f",identifier)
                evidence["containersRemoved"].append(identifier)
            except Exception as cleanup:
                cleanup_failures.append(cleanup)
        try:
            credentials.unlink()
            evidence["credentialRemoved"] = True
        except Exception as cleanup:
            cleanup_failures.append(cleanup)
        evidence["cleanupFailureTypes"] = [type(failure).__name__ for failure in cleanup_failures]
        evidence["elapsedTotalSeconds"] = round(time.monotonic()-started,3)
        (directory/"resource-receipt.json").write_text(json.dumps(evidence,indent=2),encoding="utf-8")
        print(json.dumps(evidence))
        failures = ([primary_failure] if primary_failure else []) + cleanup_failures
        if failures: raise ExceptionGroup("검증 또는 전용 자원 회수 실패",failures)

if __name__ == "__main__": main()
