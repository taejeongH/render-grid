"""#55 원시 기록에서 공개 검증 자료와 해시 목록을 만든다. 비밀 설정은 읽지 않는다."""

import argparse
from datetime import datetime
import hashlib
import json
from pathlib import Path
import shutil
import urllib.request
import xml.etree.ElementTree as ET


SCENARIOS = ("fixture", "baseline", "running_kill", "assigned_kill", "all_down", "network",
             "cancellation", "budget", "live_restart", "restart", "audit")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--base-url", default="http://127.0.0.1:18055")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    # 증거의 원시 바이트가 OS별 Git 줄바꿈 변환으로 바뀌지 않도록 한다.
    (args.output / ".gitattributes").write_text(
        "* -text whitespace=blank-at-eol,blank-at-eof,space-before-tab,cr-at-eol\n.gitattributes text eol=lf\n",
        encoding="utf-8", newline="\n")
    raw_sources = {}
    observations = {}

    def source(path):
        payload = path.read_bytes()
        raw_sources[path.relative_to(args.root).as_posix()] = {
            "sha256": hashlib.sha256(payload).hexdigest(), "bytes": len(payload)}
        return payload

    def write(name, value):
        (args.output / name).write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")

    summary = json.loads(source(args.root / "summary.json"))
    for scenario in SCENARIOS:
        path = args.root / (scenario + "-events.json")
        events = json.loads(source(path))
        assert any(row["event"] == "scenario_passed" for row in events), f"{scenario} 통과 기록이 없습니다."
        for event in events:
            attempt = event.get("attempt")
            if attempt:
                observation = observations.setdefault(attempt["id"], {"scenario": scenario})
                if event["event"] == "expiry_observed":
                    observation["B"] = event["task"]["retry_available_at"]
        shutil.copyfile(path, args.output / path.name)
    for name in ("summary.json", "audit-database.json", "budget-before-retry-database.json",
                 "restart-partial-commit-database.json", "network-gateway.json",
                 "development-before.txt", "development-resume.txt", "development-after.txt"):
        path = args.root / name
        source(path)
        shutil.copyfile(path, args.output / name)

    tests = []
    for directory, task in (("server-test-results/test", "server:test"),
                            ("worker-test-results/test", "worker:test"),
                            ("server-test-results/integrationTest", "server:integrationTest"),
                            ("server-blender-results", "server:blenderTest"),
                            ("worker-blender-results", "worker:blenderTest")):
        paths = sorted((args.root / directory).glob("*.xml"))
        assert paths, f"{task}의 JUnit 원시 결과가 없습니다."
        for path in paths:
            report = ET.fromstring(source(path))
            tests.append({"task": task, **{key: report.attrib[key] for key in
                         ("name", "tests", "failures", "errors", "skipped", "time")},
                         "cases": [case.attrib for case in report.findall("testcase")]})
    assert all(int(row["failures"]) == int(row["errors"]) == 0 for row in tests)
    write("junit-summary.json", tests)

    # 서버의 커밋 후 구조화 복구 기록을 원래 JSON 형식으로 보관한다.
    records = []
    for line in source(args.root / "audit-server.log").decode("utf-8").splitlines():
        if "{" not in line:
            continue
        try:
            row = json.loads(line[line.index("{"):])
        except json.JSONDecodeError:
            continue
        if row.get("event") in ("worker_detection", "attempt_detection") and row.get("result") in ("offline", "recovered", "error"):
            records.append(row)
    write("recovery.json", records)
    assert records, "구조화 복구 기록이 없습니다."

    snapshot = json.loads((args.output / "audit-database.json").read_text(encoding="utf-8"))
    live = summary["live_restart"]["beforeShutdown"]
    observations[live["id"]] = {"scenario": "live_restart"}
    timeline = []
    for attempt in snapshot["task_attempt"]:
        if attempt["status"] != "EXPIRED" or attempt["id"] not in observations:
            continue
        observation = observations[attempt["id"]]
        detection = next(row for row in records if row.get("attempt_id") == attempt["id"] and row.get("result") == "recovered")
        successors = [row for row in snapshot["task_attempt"] if row["task_id"] == attempt["task_id"]
                      and row["execution_round"] == attempt["execution_round"] and row["attempt_number"] > attempt["attempt_number"]]
        successor = min(successors, key=lambda row: row["attempt_number"]) if successors else None
        reservation = observation.get("B")
        def seconds(start, end):
            return (datetime.fromisoformat(end.replace("Z", "+00:00")) - datetime.fromisoformat(start.replace("Z", "+00:00"))).total_seconds() if start and end else None
        timeline.append({"scenario": observation["scenario"], "taskId": attempt["task_id"],
                         "executionRound": attempt["execution_round"], "expiredAttemptId": attempt["id"],
                         "workerId": attempt["worker_id"], "L": detection["lease_expires_at"],
                         "D_attempt": detection["observed_at"], "R": attempt["finished_at"], "B": reservation,
                         "nextAttemptId": successor["id"] if successor else None,
                         "A": successor["assigned_at"] if successor else None,
                         "S": successor["started_at"] if successor else None,
                         "C": successor["finished_at"] if successor and successor["status"] == "COMPLETED" else None,
                         "backoffSeconds": seconds(attempt["finished_at"], reservation),
                         "afterBackoffSeconds": seconds(reservation, successor["assigned_at"] if successor else None),
                         "externalEvents": observation["scenario"] + "-events.json",
                         "unavailable": ["과거 Heartbeat H는 최종 Worker 행에서 재구성하지 않음",
                                         "외부 장애 F는 이벤트의 명령 시작/종료 확인 구간을 사용하며 서버 시각과 합산하지 않음"]})
    write("timeline.json", timeline)

    originals = []
    for baseline in summary["baseline"]:
        for frame, digest in baseline["hashes"].items():
            url = f'{args.base_url}/api/v1/jobs/{baseline["jobId"]}/outputs/{frame}/download'
            with urllib.request.urlopen(url, timeout=30) as response:
                payload = response.read()
            assert hashlib.sha256(payload).hexdigest() == digest
            suffix = "png" if payload.startswith(b"\x89PNG") else "exr"
            name = f'original-{baseline["jobId"]}-{frame}.{suffix}'
            (args.output / name).write_bytes(payload)
            originals.append({"file": name, "sha256": digest, "bytes": len(payload)})
    write("originals.json", originals)
    write("raw-sources.json", raw_sources)
    manifest = {path.name: {"sha256": hashlib.sha256(path.read_bytes()).hexdigest(), "bytes": path.stat().st_size}
                for path in sorted(args.output.iterdir()) if path.is_file() and path.name != "manifest.json"}
    write("manifest.json", manifest)
    print(f"공개 자료 {len(manifest)}개를 기록했습니다. 원본 실험 자료는 보존합니다.")


if __name__ == "__main__":
    main()
