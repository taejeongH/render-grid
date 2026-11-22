package io.rendergrid.worker;

/** peak는 RSS가 아니라 파일 캐시 등을 포함하는 cgroup 메모리 최고 사용량이다. */
public record MemoryUsage(long limitBytes, long peakBytes, long oomCount, long oomKillCount) {
    /** 종료 코드나 상위 cgroup의 OOM만으로 Blender 상한 초과를 추정하지 않는다. */
    public boolean limitExceeded() { return oomCount > 0 && oomKillCount > 0; }
}
