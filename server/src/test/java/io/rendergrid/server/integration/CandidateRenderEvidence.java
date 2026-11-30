package io.rendergrid.server.integration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** 특정 진행 표기의 부재와 로그 읽기 실패를 구분한다. 실제 렌더 시작의 범용 판정기는 아니다. */
final class CandidateRenderEvidence {
    static boolean hasSampleLine(Path log) throws IOException {
        return Files.readString(log).contains("Sample ");
    }
}
