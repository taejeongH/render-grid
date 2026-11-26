"""새 측정 결과의 원시 표본을 보존하면서 크기·동시성·연산별 소표본 통계를 만든다."""

import argparse
from collections import defaultdict
import json
from pathlib import Path
import statistics


def summarize(rows):
    groups = defaultdict(list)
    for row in rows:
        if row["elapsedMs"] < 0 or row["concurrency"] not in (1, 2):
            raise ValueError("측정 표본 값이 유효하지 않습니다.")
        groups[(row["input"], row["concurrency"], row["operation"])].append(row["elapsedMs"])
    return [{"input": key[0], "concurrency": key[1], "operation": key[2], "n": len(values),
             "medianMs": statistics.median(values), "minMs": min(values), "maxMs": max(values)}
            for key, values in sorted(groups.items())]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("run_root", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    if args.destination.exists():
        raise ValueError("기존 증거 파일을 덮어쓰지 않습니다.")
    run = json.loads((args.run_root / "run-evidence.json").read_text(encoding="utf-8"))
    inputs = json.loads((args.run_root / "input-manifest.json").read_text(encoding="utf-8"))
    storage = json.loads((args.run_root / "storage-evidence.json").read_text(encoding="utf-8"))
    # 삭제된 중복 staging도 누적 논리 생성량에 포함한다. 물리 디스크 쓰기량은 아니다.
    duplicate_bytes = 5 * sum(item["bytes"] for item in inputs["inputs"])
    result = {"baseCommit": "f33b3a76f9ebb714ceaabc83b0b12714a1810b72", "run": run, "inputs": inputs,
              "rawStorage": storage, "summary": summarize(storage["rows"]),
              "cumulativeLogicalGeneratedLowerBoundBytes": run["generatedBytesAtEnd"] + duplicate_bytes,
              "wholeApiAndDatabase": "BLOCKED_DOCKER_ENGINE_UNAVAILABLE",
              "performanceClaim": "STORAGE_ONLY_NOT_RENDER_OR_NETWORK_OR_DATABASE_BOTTLENECK"}
    args.destination.write_text(json.dumps(result, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
