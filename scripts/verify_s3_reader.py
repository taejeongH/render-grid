"""Windows에서 python -B scripts/verify_s3_reader.py로 실행한다.
기본은 PNG, TEST_READER_EXR=true는 Blender 회귀다. 대용량 검증은 별도 도구로만 실행한다.
시간 초과 시 STOP 전달 후 5초를 기다리고 전용 Job만 종료한 뒤 최대 5초간 확인한다.
treeExited가 거짓이면 resource-receipt.json의 실행 정보와 하위 작업 종료를 확인한다.
PID만으로 종료하지 않는다. 소유 레이블과 ID가 일치하는 전용 컨테이너만 회수한 뒤
열린 핸들이 없고 소유권이 확인된 입력과 자격 파일만 정리한다. 불명확하면 보존한다.
"""
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import time
import uuid

if __package__:
    from .windows_e2e_scope import WindowsScope
else:
    from windows_e2e_scope import WindowsScope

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

def new_root(run):
    if len(run) != 32 or any(ch not in "0123456789abcdef" for ch in run):
        raise ValueError("실행 ID가 올바르지 않습니다.")
    data = ROOT / "data"
    data.mkdir(exist_ok=True)
    if data.resolve(strict=True) != data or data.is_symlink():
        raise ValueError("전용 경로에 링크를 사용할 수 없습니다.")
    root = data / ("reader-" + run)
    root.mkdir()
    return root


def exclusive(path, text):
    with path.open("x", encoding="utf-8") as output:
        output.write(text)


def remove_owned(path, identity):
    if identity is None:
        return
    current = path.lstat()
    if path.is_symlink() or not identity.st_ino or not os.path.samestat(current, identity):
        raise RuntimeError("파일 소유권이 달라져 보존합니다.")
    path.unlink()


def run_owned(args, env, log, directory, deadline, evidence, grace=5):
    # 정지 상태에서 전용 Job에 배정해 래퍼보다 오래 사는 자식도 추적한다.
    scope = WindowsScope(reader=True)
    evidence["treeExited"] = False
    completed = False
    try:
        process, evidence["launcher"] = scope.spawn(args, env, log, None, cwd=ROOT)
        while True:
            if os.path.lexists(directory/"STOP"):
                raise InterruptedError("검증 중단 요청")
            if time.monotonic() >= deadline:
                raise TimeoutError("검증 시간 초과")
            if process.poll() is not None and not scope.members():
                completed = True
                return process.returncode
            time.sleep(.05)
    finally:
        try:
            if "launcher" in evidence and not completed:
                try:
                    exclusive(directory/"STOP", "")
                except FileExistsError:
                    if not (directory/"STOP").is_file():
                        raise
                evidence["stopRequested"] = True
                end = time.monotonic() + grace
                while scope.members() and time.monotonic() < end:
                    time.sleep(.05)
                evidence["beforeForcedStop"] = scope.members()
        finally:
            # 전용 Job 핸들로만 종료하고 루트 종료와 빈 구성원 목록을 모두 확인한다.
            scope.cleanup_deadline = time.monotonic() + 5
            scope.close()
            evidence["treeExited"] = True


def main(large_mib=0, session=None, *, evidence=None):
    if evidence is None:
        evidence = {}
    if large_mib:
        if not session or large_mib not in (8, 512, 1024):
            raise ValueError("대용량 검증은 measure_large_exr.py로 실행하세요.")
        run, directory, owner, source_stat = session
        source = directory / "input.exr"
        if (directory != ROOT/"data"/("reader-"+run) or directory.resolve(strict=True) != directory
                or (directory/"owner").is_symlink() or (directory/"owner").read_text() != owner
                or source.is_symlink() or not os.path.samestat(source.lstat(), source_stat)
                or source.stat().st_size != large_mib << 20 or (directory/"STOP").exists()):
            raise ValueError("대용량 전용 입력 확인 실패")
    else:
        run = os.environ.get("READER_RUN", uuid.uuid4().hex)
        directory = new_root(run)
    credentials = directory / "credentials.json"
    credential_stat = None
    identifiers = []
    creation = uuid.uuid4().hex
    evidence.update({"run":run,"budgetSeconds":900,"fixture":"새 2x2 PNG / 실제 Worker와 Blender 미실행","containersRemoved":[],"credentialRemoved":False,"treeExited":True,"creation":creation})
    started = time.monotonic()
    primary_failure = None
    try:
        access, secret, password = secrets.token_hex(12), secrets.token_hex(24), secrets.token_hex(24)
        with credentials.open("x", encoding="utf-8") as private:
            credential_stat = os.fstat(private.fileno())
            private.write(json.dumps({"identities":[{"name":"temporary-reader","credentials":[{"accessKey":access,"secretKey":secret}],"actions":["Admin","Read","Write","List","Tagging"]}]}))
        pg_port, s3_port = port(), port()
        for role, image, memory, extra in (
            ("postgres", "postgres:17-alpine", "512m", ["--tmpfs","/var/lib/postgresql/data:rw,size=192m", "-p",f"127.0.0.1:{pg_port}:5432","-e","POSTGRES_USER=rendergrid","-e",f"POSTGRES_PASSWORD={password}","-e","POSTGRES_DB=rendergrid"]),
            ("seaweed", IMAGE, "7g" if large_mib else "768m", ["--tmpfs","/data:rw,size=5g" if large_mib else "/data:rw,size=256m","--tmpfs","/tmp:rw,size=512m" if large_mib else "/tmp:rw,size=16m","-p",f"127.0.0.1:{s3_port}:8333","--mount",f"type=bind,source={credentials},target=/config/s3.json,readonly"]),
        ):
            name = "rendergrid-reader-" + role + "-" + run
            args = ["docker","create","--name",name,"--cpus","1","--memory",memory,"--label","io.rendergrid.issue=159","--label","io.rendergrid.run="+run,"--label","io.rendergrid.disposable=true",*extra,image]
            args[2:2] = ["--label", "io.rendergrid.creation=" + creation]
            if large_mib:
                args.insert(2, "--pull=never")
            expected = None
            if role == "seaweed":
                expected = SEAWEED_ARGS if not large_mib else SEAWEED_ARGS[:-2] + ["-volume.max=3", "-master.volumeSizeLimitMB=3072"]
                args.extend(expected)
            # 생성 응답이 유실돼도 전용 이름과 소유 레이블을 다시 대조한다.
            identifiers.append((None, name))
            identifier = command(*args)
            identifiers[-1] = (identifier, name)
            info = json.loads(command("docker","inspect",identifier))[0]
            if expected is not None and info["Config"]["Cmd"] != expected: raise RuntimeError("전용 SeaweedFS 인자 검증 실패")
            if any(mount.get("Type") == "volume" for mount in info.get("Mounts",[])): raise RuntimeError("기존 또는 영속 볼륨을 허용하지 않습니다.")
            command("docker","start",identifier)
        deadline = started + 900
        for _ in range(60):
            result = subprocess.run(["docker","exec",identifiers[0][0],"pg_isready","-U","rendergrid"],capture_output=True,timeout=10)
            try:
                with socket.create_connection(("127.0.0.1",s3_port),timeout=1): ready = True
            except OSError: ready = False
            if result.returncode == 0 and ready: break
            time.sleep(0.5)
        else: raise RuntimeError("전용 저장소 준비 제한 초과")
        env = os.environ.copy()
        for key in ("LARGE_EXR_MIB", "EXR_OWNER"):
            env.pop(key, None)
        env.update(TEST_DB_URL=f"jdbc:postgresql://127.0.0.1:{pg_port}/rendergrid",TEST_DB_USERNAME="rendergrid",TEST_DB_PASSWORD=password,
                   TEST_S3_ENDPOINT=f"http://127.0.0.1:{s3_port}",TEST_S3_ACCESS_KEY=access,TEST_S3_SECRET_KEY=secret,
                   TEST_S3_BUCKET="reader-"+run,TEST_PUT_EVIDENCE=str(directory/"observed.json"),JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2 -Xmx512m")
        tests = ["--tests", "*ResultTransferPutIntegrationTest.realReaderPinsOriginalVersionStreamsMixedZipAndSurvivesUploadRollback"]
        if large_mib:
            evidence.update(fixture="RGBA32F EXR", mib=large_mib, tmpfsGiB=5, volumeLimitMB=3072, volumes=3)
            env.update(TEST_RUN_ROOT=str(directory), LARGE_EXR_MIB=str(large_mib), READER_RUN=run, EXR_OWNER=owner)
            if large_mib == 1024:
                env["JAVA_TOOL_OPTIONS"] += " -Drendergrid.s3-read.preview.max-source-size=1GB"
            tests = ["--offline", "--tests", "*ResultTransferPutIntegrationTest.largePinnedExr"]
        elif env.get("TEST_READER_EXR") == "true":
            env.update(TEST_RUN_ROOT=str(directory), TEST_MAX_FILE_SIZE=str(512 * 1024 * 1024))
            evidence["fixture"] = "PNG, Blender 다중 레이어 EXR, 삭제 경합"
            tests.extend(["--tests", "*ResultTransferPutIntegrationTest.realReaderExrPinnedPreview",
                          "--tests", "*JobDeletionIntegrationTest.deletionDuringConversionDoesNotWaitForBlenderOrRecreateCache",
                          "--tests", "*JobDeletionIntegrationTest.previewSurvivesRestartWithoutChangingStateAndIsDeletedWithAttempt"])
        with (directory/"private-gradle.log").open("x",encoding="utf-8") as log:
            args = [str(ROOT/"gradlew.bat"), ":server:integrationTest", *tests, "--no-daemon"]
            evidence["testExitCode"] = run_owned(args, env, log, directory, deadline, evidence)
        if not large_mib and env.get("TEST_READER_EXR") == "true" and evidence["testExitCode"] == 0:
            # 기존 Reader 소비자의 observed.json 경로도 유지한다.
            reader = (directory / "observed.json").read_bytes()
            if "exrPreview" not in json.loads(reader) or "fkMetadata" not in json.loads((directory / "deletion-observed.json").read_bytes()):
                raise RuntimeError("Reader 또는 삭제 검증 증거가 없습니다.")
            with (directory / "reader-observed.json").open("xb") as output:
                output.write(reader)
        evidence["elapsedBeforeCleanupSeconds"] = round(time.monotonic()-started,3)
    except Exception as failure:
        evidence["failureType"] = type(failure).__name__
        primary_failure = failure
    finally:
        cleanup_failures = []
        if not evidence["treeExited"]:
            evidence["unconfirmedContainers"] = [name for _, name in identifiers]
            evidence["retainedContainers"] = identifiers
            cleanup_failures.append(RuntimeError("하위 작업 종료 미확인으로 전용 자원을 보존합니다."))
            identifiers = []
        for identifier,name in reversed(identifiers):
            try:
                if not identifier:
                    identifier = command("docker", "ps", "-aq", "--no-trunc", "--filter", "name=^/" + name + "$",
                                         "--filter", "label=io.rendergrid.run=" + run,
                                         "--filter", "label=io.rendergrid.creation=" + creation)
                    if not identifier:
                        continue
                info = json.loads(command("docker","inspect",identifier))[0]
                if not owned(info,identifier,name,run) or info["Config"]["Labels"].get("io.rendergrid.creation") != creation:
                    raise RuntimeError("소유권 확인 실패: 회수 중단")
                command("docker","rm","-f",identifier)
                evidence["containersRemoved"].append(identifier)
            except Exception as cleanup:
                evidence.setdefault("unconfirmedContainers", []).append(name)
                cleanup_failures.append(cleanup)
        try:
            if not cleanup_failures:
                remove_owned(credentials, credential_stat)
                evidence["credentialRemoved"] = credential_stat is not None
        except Exception as cleanup:
            evidence["credentialCleanupFailure"] = type(cleanup).__name__
            cleanup_failures.append(cleanup)
        evidence["cleanupFailureTypes"] = [type(failure).__name__ for failure in cleanup_failures]
        evidence["elapsedTotalSeconds"] = round(time.monotonic()-started,3)
        try:
            exclusive(directory/"resource-receipt.json", json.dumps(evidence, indent=2))
        except Exception as cleanup:
            cleanup_failures.append(cleanup)
        print(json.dumps(evidence))
        failures = ([primary_failure] if primary_failure else []) + cleanup_failures
        if failures: raise ExceptionGroup("검증 또는 전용 자원 회수 실패",failures)

    if evidence["testExitCode"] != 0: raise SystemExit(evidence["testExitCode"])

if __name__ == "__main__": main()
