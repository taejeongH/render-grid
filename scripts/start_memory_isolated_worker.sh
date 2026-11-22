#!/bin/sh
# 운영자가 위임한 전용 cgroup 안에서만 실행한다. 호스트 cgroup을 자동으로 마운트하지 않는다.
set -eu
: "${WORKER_CGROUP_ROOT:?전용 cgroup 절대 경로를 설정해야 합니다.}"
: "${WORKER_MEMORY_RESERVE_BYTES:?Worker 여유 메모리를 설정해야 합니다.}"
: "${BLENDER_MEMORY_LIMIT_BYTES:?Blender 메모리 상한을 설정해야 합니다.}"
test "${WORKER_MEMORY_ISOLATION:-NONE}" = CGROUP_V2
test "$#" -gt 0
test -f "$WORKER_CGROUP_ROOT/cgroup.controllers"
# 재기동 시에도 기존 제어 그룹을 재사용한다. 활성 Blender 그룹은 건드리지 않는다.
mkdir -p "$WORKER_CGROUP_ROOT/worker-control"
printf '%s\n' "$$" > "$WORKER_CGROUP_ROOT/worker-control/cgroup.procs"
# 부모에 다른 직접 프로세스가 남아 있다면 커널이 활성화를 거부한다.
printf '+memory\n' > "$WORKER_CGROUP_ROOT/cgroup.subtree_control"
printf '%s\n' "$WORKER_MEMORY_RESERVE_BYTES" > "$WORKER_CGROUP_ROOT/worker-control/memory.max"
printf '0\n' > "$WORKER_CGROUP_ROOT/worker-control/memory.swap.max"
exec "$@"
