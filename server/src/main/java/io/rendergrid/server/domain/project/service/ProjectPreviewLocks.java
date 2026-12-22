package io.rendergrid.server.domain.project.service;

import java.util.stream.IntStream;

/** DB 트랜잭션에 진입하기 전에만 획득한다. 프로젝트 수와 관계없이 잠금 개수를 제한한다. */
public final class ProjectPreviewLocks {
    private static final Object[] LOCKS = IntStream.range(0, 256).mapToObj(i -> new Object()).toArray();

    private ProjectPreviewLocks() {}

    public static Object forProject(long projectId) {
        return LOCKS[Math.floorMod(Long.hashCode(projectId), LOCKS.length)];
    }
}
