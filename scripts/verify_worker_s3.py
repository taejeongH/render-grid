"""main의 격리 도구만 재사용해 실제 Worker의 작은 S3 정상 제출을 검증한다."""
import json
import hashlib
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import time
import uuid
from verify_seaweedfs_s3_145 import IMAGE, command, validate_run
from verify_result_recovery import free_port
from windows_e2e_scope import WindowsScope
from worker_s3_fault_proxy import S3FaultProxy
from prepare_exr_measurement import free_memory, generated_bytes

ROOT=Path(__file__).resolve().parents[1]
SEAWEED_ARGS=["mini","-dir=/data","-ip=127.0.0.1","-ip.bind=0.0.0.0","-s3.config=/config/s3.json","-volume.max=2","-master.volumeSizeLimitMB=64"]

def owned(info,identifier,name,run,issue="159"):
    labels=info.get("Config",{}).get("Labels",{})
    return (info.get("Id")==identifier and info.get("Name")=="/"+name and labels.get("io.rendergrid.issue")==issue
            and labels.get("io.rendergrid.run")==run and labels.get("io.rendergrid.disposable")=="true"
            and all(mount.get("Type")!="volume" for mount in info.get("Mounts",[])))

def run_root(run,configured=None):
    """명시한 짧은 경로도 새 UUID leaf만 허용하며 기존 경로와 링크를 재사용하지 않는다."""
    validate_run(run)
    root=Path(configured) if configured else ROOT/"data"/("worker-s3-"+run)
    if not root.is_absolute() or ".." in root.parts or root.name!="worker-s3-"+run:raise ValueError("새 실행 UUID의 절대 경로가 필요합니다.")
    if root.exists() or root.is_symlink():raise ValueError("이미 존재하는 실행 경로는 사용할 수 없습니다.")
    if not root.parent.is_dir() or root.parent.resolve()!=root.parent.absolute():raise ValueError("실행 경로의 부모 디렉터리를 확인할 수 없습니다.")
    if any(parent.is_symlink() for parent in root.parents):raise ValueError("링크를 거치는 실행 경로는 사용할 수 없습니다.")
    return root

CANDIDATE_RESTART = "TEST_WORKER_MULTIPART_CANDIDATE_RESTART"

def candidate_restart_enabled(env):
    if env.get(CANDIDATE_RESTART) != "true":
        return False
    if env.get("TEST_WORKER_CANDIDATE_SCENARIO", "RESTART") not in ("DIRECT", "RESTART", "RECONNECT"):
        raise ValueError("후보 검증 시나리오가 올바르지 않습니다.")
    for key, value in env.items():
        if key in (CANDIDATE_RESTART, "TEST_WORKER_MULTIPART_E2E"):
            continue
        if ((key.startswith("TEST_WORKER_MULTIPART_") or key == "WORKER_S3_RESTART_TEST") and value == "true"
                or key in ("TEST_WORKER_CANDIDATE_RACE", "TEST_WORKER_COMPETING_CANDIDATES", "TEST_WORKER_CANDIDATE_DELETION")):
            raise ValueError("후보 재시작 검증과 다른 장애 모드를 함께 설정할 수 없습니다.")
    return True

def main():
    candidate_restart = candidate_restart_enabled(os.environ)
    if candidate_restart:
        os.environ["TEST_WORKER_MULTIPART_E2E"] = "true"
    issue = "210" if candidate_restart else "159"
    round_fencing=os.environ.get("TEST_WORKER_MULTIPART_ROUND_FENCING")=="true"
    if round_fencing:os.environ["TEST_WORKER_MULTIPART_E2E"]="true"
    reassignment=os.environ.get("TEST_WORKER_MULTIPART_REASSIGNMENT")=="true"
    if reassignment:os.environ["TEST_WORKER_MULTIPART_E2E"]="true"
    stale_cancel_only=os.environ.get("TEST_WORKER_MULTIPART_STALE_CANCEL_ONLY")=="true"
    if stale_cancel_only:os.environ["TEST_WORKER_MULTIPART_STALE_RECHECK"]="true"
    stale_recheck=os.environ.get("TEST_WORKER_MULTIPART_STALE_RECHECK")=="true"
    if stale_recheck:
        os.environ["TEST_WORKER_MULTIPART_E2E"]="true"
        os.environ["TEST_WORKER_MULTIPART_STATUS_RECOVERY"]="true"
    status_recovery=os.environ.get("TEST_WORKER_MULTIPART_STATUS_RECOVERY")=="true"
    if status_recovery:os.environ["TEST_WORKER_MULTIPART_E2E"]="true"
    complete_unknown=os.environ.get("TEST_WORKER_MULTIPART_COMPLETE_UNKNOWN")=="true"
    if complete_unknown:os.environ["TEST_WORKER_MULTIPART_E2E"]="true"
    part_restart=os.environ.get("TEST_WORKER_MULTIPART_PART_RESTART")=="true"
    if part_restart:os.environ["TEST_WORKER_MULTIPART_E2E"]="true"
    multipart_restart=os.environ.get("TEST_WORKER_MULTIPART_RESTART")=="true"
    if multipart_restart:os.environ["TEST_WORKER_MULTIPART_E2E"]="true"
    multipart=os.environ.get("TEST_WORKER_MULTIPART_E2E")=="true"
    if multipart and any(os.environ.get(key)=="true" for key in ("TEST_WORKER_CANDIDATE_DELETION","TEST_WORKER_COMPETING_CANDIDATES","TEST_WORKER_CANDIDATE_RACE","WORKER_S3_RESTART_TEST")):raise ValueError("Multipart 정상 검증은 장애 모드와 함께 실행할 수 없습니다.")
    if multipart and free_memory()<6*1024**3:raise RuntimeError("Worker와 Blender 검증의 메모리 여유가 부족합니다.")
    if os.environ.get("TEST_WORKER_CANDIDATE_DELETION")=="true" or os.environ.get("TEST_WORKER_COMPETING_CANDIDATES")=="true":os.environ["TEST_WORKER_CANDIDATE_RACE"]="true"
    run=os.environ.get("WORKER_S3_RUN",uuid.uuid4().hex);validate_run(run)
    blender=os.environ.get("BLENDER_EXECUTABLE")
    if not blender or not Path(blender).is_file():raise ValueError("BLENDER_EXECUTABLE 실행 파일이 필요합니다.")
    if not (ROOT/"worker/build/install/worker/lib").is_dir():raise ValueError("먼저 :worker:installDist를 실행해야 합니다.")
    configured=os.environ.get("WORKER_S3_RUN_ROOT")
    if not configured:(ROOT/"data").mkdir(parents=True,exist_ok=True)
    root=run_root(run,configured)
    if shutil.disk_usage(root.parent).free<8*1024**3:raise RuntimeError("전용 실험의 디스크 여유가 부족합니다.")
    root.mkdir(exist_ok=False)
    config=root/"private-s3.json";access,secret,password=[secrets.token_hex(24) for _ in range(3)]
    config.write_text(json.dumps({"identities":[{"name":"owned-normal","credentials":[{"accessKey":access,"secretKey":secret}],"actions":["Admin","Read","List","Write"]}]}),encoding="utf-8")
    pg_port,s3_port=free_port(),free_port();identifiers=[];scope=None;s3_proxy=None;failure=None;started=time.monotonic()
    budget=600 if multipart else 900
    result={"runId":run,"budgetSeconds":budget,"image":IMAGE,"containersRemoved":[],"credentialsRemoved":False,"windowsJobClosed":False}
    if multipart:
        result.update({"sourceCommit":command(["git","rev-parse","HEAD"]),"sourceWorkingTreeDirty":bool(command(["git","status","--porcelain"])),"mode":"ACTUAL_WORKER_MULTIPART_ROUND_FENCING" if round_fencing else "ACTUAL_WORKER_MULTIPART_REASSIGNMENT" if reassignment else "ACTUAL_WORKER_MULTIPART_STALE_RECHECK" if stale_recheck else "ACTUAL_WORKER_MULTIPART_STATUS_RECOVERY" if status_recovery else "ACTUAL_WORKER_MULTIPART_COMPLETE_UNKNOWN" if complete_unknown else "ACTUAL_WORKER_MULTIPART_PART_OS_RESTART" if part_restart else "ACTUAL_WORKER_MULTIPART_FINALIZE_OS_RESTART" if multipart_restart else "ACTUAL_WORKER_BLENDER_NORMAL_MULTIPART","hostFileLimitBytes":128*1024**2,"objectDeleteRequests":0,"permissionAttackRequests":0})
    result["sourceHashes"]={name:hashlib.sha256((ROOT/name).read_bytes()).hexdigest() for name in ["scripts/verify_worker_s3.py","server/src/test/java/io/rendergrid/server/integration/ResultTransferPutIntegrationTest.java","worker/src/main/java/io/rendergrid/worker/SubmissionRecovery.java","worker/src/main/java/io/rendergrid/worker/WorkerApiClient.java","scripts/worker_s3_fault_proxy.py","server/src/test/java/io/rendergrid/server/integration/WorkerRestartProxy.java","server/src/test/java/io/rendergrid/server/integration/WorkerRestartSafety.java","server/src/test/java/io/rendergrid/server/integration/CandidateRaceProxy.java","server/src/test/java/io/rendergrid/server/integration/CompetingAdoptionGate.java","server/src/test/java/io/rendergrid/server/integration/CompetingAdoptionProbe.java"]}
    if status_recovery:
        for name in ["server/src/main/java/io/rendergrid/server/domain/output/dto/MultipartStatusRequest.java","server/src/main/java/io/rendergrid/server/domain/output/dto/MultipartStatusResponse.java","server/src/main/java/io/rendergrid/server/domain/output/controller/ResultTransferMultipartController.java","server/src/main/java/io/rendergrid/server/domain/output/service/ResultTransferMultipartService.java","worker/src/main/java/io/rendergrid/worker/MultipartReceiptStore.java"]:
            result["sourceHashes"][name]=hashlib.sha256((ROOT/name).read_bytes()).hexdigest()
    if multipart:
        result["sourceHashes"]["server/src/test/java/io/rendergrid/server/integration/WorkerMultipartRuntimeProbe.java"]=hashlib.sha256((ROOT/"server/src/test/java/io/rendergrid/server/integration/WorkerMultipartRuntimeProbe.java").read_bytes()).hexdigest()
        if candidate_restart:
            result.update(mode="ACTUAL_WORKER_MULTIPART_CANDIDATE_RESTART", issue=issue,
                          scenario=os.environ.get("TEST_WORKER_CANDIDATE_SCENARIO", "RESTART"))
        (root/"preflight.json").write_text(json.dumps(result,indent=2),encoding="utf-8")
    try:
        for role,image,options in [
            ("pg","postgres:17-alpine",["--memory","512m","--tmpfs","/var/lib/postgresql/data:rw,size=192m","-p",f"127.0.0.1:{pg_port}:5432","-e","POSTGRES_USER=rendergrid","-e",f"POSTGRES_PASSWORD={password}","-e","POSTGRES_DB=rendergrid"]),
            ("s3",IMAGE,["--memory","768m","--tmpfs","/data:rw,size=256m","--tmpfs","/tmp:rw,size=16m","-p",f"127.0.0.1:{s3_port}:8333","--mount",f"type=bind,source={config.resolve()},target=/config/s3.json,readonly"]),
        ]:
            name="rendergrid-worker-s3-"+role+"-"+run
            args=["docker","create","--pull","never","--name",name,"--cpus","1","--pids-limit","128","--label","io.rendergrid.issue="+issue,"--label","io.rendergrid.run="+run,"--label","io.rendergrid.disposable=true",*options,image]
            if role=="s3":args.extend(SEAWEED_ARGS)
            identifier=command(args);identifiers.append((identifier,name))
            info=json.loads(command(["docker","inspect",identifier]))[0]
            if not owned(info,identifier,name,run,issue) or role=="s3" and info["Config"]["Cmd"]!=SEAWEED_ARGS:raise RuntimeError("전용 자원 또는 인자 검증 실패")
            command(["docker","start",identifier])
        for _ in range(60):
            check=subprocess.run(["docker","exec",identifiers[0][0],"pg_isready","-U","rendergrid"],capture_output=True)
            if check.returncode==0:break
            time.sleep(.5)
        else:raise RuntimeError("전용 PostgreSQL 준비 실패")
        if os.environ.get("WORKER_S3_RESTART_TEST")=="true" or part_restart or candidate_restart:s3_proxy=S3FaultProxy(s3_port,root,multipart_part_gate=part_restart or candidate_restart)
        exposed_s3_port=s3_proxy.port if s3_proxy else s3_port
        env={**os.environ,"TEST_DB_URL":f"jdbc:postgresql://127.0.0.1:{pg_port}/rendergrid","TEST_DB_USERNAME":"rendergrid","TEST_DB_PASSWORD":password,
             "TEST_S3_ENDPOINT":f"http://127.0.0.1:{exposed_s3_port}","TEST_S3_ACCESS_KEY":access,"TEST_S3_SECRET_KEY":secret,"TEST_S3_BUCKET":"worker-s3-"+run,
             "TEST_PUT_EVIDENCE":str(root/"observed.json"),"TEST_RUN_ROOT":str(root),"TEST_MAX_FILE_SIZE":"16777216" if multipart else "65536","TEST_WORKER_CLASSPATH":str(ROOT/"worker/build/install/worker/lib/*"),"JAVA_TOOL_OPTIONS":"-XX:ActiveProcessorCount=1 -Xmx512m"}
        scope=WindowsScope()
        with (root/"private-gradle.log").open("w",encoding="utf-8") as log:
            process,_=scope.spawn([os.environ["COMSPEC"],"/c",str(ROOT/"gradlew.bat"),":server:integrationTest","--tests","*ResultTransferPutIntegrationTest."+("realWorkerMultipartCandidateRestart" if candidate_restart else "realWorkerMultipartStatusRejectsChangedExecutionRound" if round_fencing else "realWorkerMultipartStatusRejectsReassignedAttempt" if reassignment else "realWorkerMultipartCancelAfterStatusOnly" if stale_cancel_only else "realWorkerMultipartStatusRejectsStaleAuthority" if stale_recheck else "realWorkerMultipartCompleteUnknownResumesFromStatus" if status_recovery else "realWorkerMultipartCompleteUnknownIsHeldAfterOsRestart" if complete_unknown else "realWorkerMultipartRestartsAfterPersistedPart" if part_restart else "realWorkerMultipartRestartsAfterCommittedFinalize" if multipart_restart else "realWorkerApplicationRendersAndFinalizesMultipart" if multipart else "realWorkerCompetingCandidates" if os.environ.get("TEST_WORKER_COMPETING_CANDIDATES")=="true" else "realWorkerCandidateDeletion" if os.environ.get("TEST_WORKER_CANDIDATE_DELETION")=="true" else "realWorkerCandidateRace" if os.environ.get("TEST_WORKER_CANDIDATE_RACE")=="true" else "realWorkerRestartAtSinglePutBoundary" if s3_proxy else "realWorkerApplicationRendersAndSubmitsSinglePutAutomatically"),"--no-daemon"],env,log,0)
            while process.poll() is None:
                if time.monotonic()-started>budget or multipart and generated_bytes(root)>128*1024**2:raise TimeoutError("전용 Worker 검증 예산을 넘었습니다.")
                time.sleep(.1)
            result["testExitCode"]=process.returncode
        if candidate_restart and process.returncode == 0:
            observed = json.loads((root/"observed.json").read_text(encoding="utf-8"))
            candidate = observed.get("candidateRestart", {})
            if candidate.get("status") != "PASS" or candidate.get("scenario") != result["scenario"]:
                raise RuntimeError("후보 재시작 검증 성공 근거가 없습니다.")
        result["status"]="PASS" if result["testExitCode"]==0 else "FAIL"
    except Exception as caught:
        failure=caught;result["status"]="FAIL_OR_BLOCKED";result["failureType"]=type(caught).__name__
    finally:
        errors=[]
        if s3_proxy:
            try:s3_proxy.close()
            except Exception as cleanup:errors.append(cleanup)
        if scope:
            try:scope.close();result["windowsJobClosed"]=True
            except Exception as cleanup:errors.append(cleanup)
        for identifier,name in reversed(identifiers):
            try:
                info=json.loads(command(["docker","inspect",identifier]))[0]
                if not owned(info,identifier,name,run,issue):raise RuntimeError("소유권 미확인 자원은 회수하지 않습니다.")
                command(["docker","rm","-f",identifier]);result["containersRemoved"].append(identifier)
            except Exception as cleanup:errors.append(cleanup)
        try:config.unlink();result["credentialsRemoved"]=True
        except Exception as cleanup:errors.append(cleanup)
        result["cleanupFailureTypes"]=[type(error).__name__ for error in errors]
        if multipart:result["generatedHostBytes"]=generated_bytes(root)
        result["elapsedSeconds"]=round(time.monotonic()-started,3)
        (root/"resource-receipt.json").write_text(json.dumps(result,indent=2),encoding="utf-8");print(json.dumps(result))
        if failure or errors:raise ExceptionGroup("검증 또는 소유 자원 회수 실패",([failure] if failure else [])+errors)

if __name__=="__main__":main()
