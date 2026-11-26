package io.rendergrid.server.diagnostics;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.dto.ResultCandidateRequest;
import io.rendergrid.server.domain.output.service.OutputService;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 의도적으로 T 신뢰를 벗어난 작은 파일 능력 검증. DB 확정이나 보안 성공을 주장하지 않는다. */
class SharedFileThreatTest {
    @TempDir Path directory;
    record Fixture(SharedResultAdapter adapter, OutputStorage storage, Path source, Path ready, SharedResultAdapter.Notice notice) {}

    Fixture fixture(boolean replaceAfterVerify, boolean link) throws Exception {
        Path source = directory.resolve("source.png"), replacement = directory.resolve("replacement.png"), shared = directory.resolve("shared");
        SharedResultRecoveryProbe.png(source, 0xff112233); SharedResultRecoveryProbe.png(replacement, 0xffaabbcc); Files.createDirectory(shared);
        OutputStorage storage = new OutputStorage(new RenderGridProperties(directory, shared, directory, "unused"), new OutputValidator()) {
            @Override public void install(long attempt, Path staged) throws IOException {
                if (replaceAfterVerify) Files.write(staged, Files.readAllBytes(replacement));
                super.install(attempt, staged);
            }
        };
        ResultCandidateService candidates = mock(ResultCandidateService.class);
        when(candidates.check(eq(1L), eq("secret"), any())).thenReturn(new ResultCandidateService.Decision("NORMAL"));
        SharedResultAdapter adapter = new SharedResultAdapter(shared, candidates, storage, mock(OutputService.class), new SharedResultAdapterTest.MemoryTransaction());
        var result = new ResultCandidateRequest("a".repeat(64), 1, "PNG", Files.size(source), SharedResultAdapter.sha(source));
        var prepared = adapter.prepare(1, "secret", new SharedResultAdapter.Notice(2, null, result));
        Path ready = shared.resolve(prepared.relativeReadyKey());
        if (link) {
            try { Files.createLink(ready, source); }
            catch (IOException | UnsupportedOperationException failure) { Assumptions.abort("이 환경의 하드링크 생성이 지원되지 않습니다."); }
        } else Files.copy(source, ready);
        return new Fixture(adapter, storage, source, ready, new SharedResultAdapter.Notice(2, prepared.relativeReadyKey(), result));
    }

    @Test void alreadyOpenWriterBeforeVerificationIsDetected() throws Exception {
        Fixture fixture = fixture(false, false);
        try (FileChannel writer = FileChannel.open(fixture.ready(), StandardOpenOption.WRITE)) {
            writer.truncate(0); ByteBuffer replacement = ByteBuffer.wrap(Files.readAllBytes(directory.resolve("replacement.png")));
            while (replacement.hasRemaining()) writer.write(replacement); writer.force(true);
            assertThrows(BusinessException.class, () -> fixture.adapter().finish(1, "secret", fixture.notice()));
        }
        assertFalse(Files.exists(fixture.storage().file(1)));
        System.out.println("THREAT before_verify_open_writer detected=true databaseUsed=false");
    }

    @Test void postVerificationReplacementIsNotAnImmutabilityGuarantee() throws Exception {
        Fixture fixture = fixture(true, false);
        assertEquals("ACCEPTED", fixture.adapter().finish(1, "secret", fixture.notice()));
        assertNotEquals(fixture.notice().result().sha256(), SharedResultAdapter.sha(fixture.storage().file(1)));
        System.out.println("THREAT post_verify_replacement immutable=false completionServiceDouble=true databaseUsed=false");
    }

    @Test void hardlinkAliasCanMutatePublishedBytesOutsideTrustedContract() throws Exception {
        Fixture fixture = fixture(false, true);
        assertEquals("ACCEPTED", fixture.adapter().finish(1, "secret", fixture.notice()));
        SharedResultRecoveryProbe.png(fixture.source(), 0xffaabbcc);
        assertNotEquals(fixture.notice().result().sha256(), SharedResultAdapter.sha(fixture.storage().file(1)));
        System.out.println("THREAT hardlink_alias immutable=false completionServiceDouble=true databaseUsed=false");
    }
}
