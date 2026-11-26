package io.rendergrid.server.diagnostics;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.dto.ResultCandidateRequest;
import io.rendergrid.server.domain.output.service.OutputService;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SharedResultAdapterTest {
    @TempDir Path directory;
    final ResultCandidateService resultCandidateService = mock(ResultCandidateService.class);
    final OutputService outputService = mock(OutputService.class);
    OutputStorage outputStorage;
    SharedResultAdapter sharedResultAdapter;
    ResultCandidateRequest result;

    @BeforeEach void setup() throws Exception {
        outputStorage = new OutputStorage(new RenderGridProperties(directory, directory, directory, "unused"), new OutputValidator());
        sharedResultAdapter = new SharedResultAdapter(directory, resultCandidateService, outputStorage, outputService, new MemoryTransaction());
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 3, BufferedImage.TYPE_INT_ARGB), "png", bytes);
        Path input = Files.write(directory.resolve("input.png"), bytes.toByteArray());
        result = new ResultCandidateRequest("a".repeat(64), 1, "PNG", Files.size(input), SharedResultAdapter.sha(input));
        when(resultCandidateService.check(eq(1L), eq("secret"), any())).thenReturn(new ResultCandidateService.Decision("NORMAL"));
    }

    SharedResultAdapter.Notice ready(ResultCandidateRequest request) throws Exception {
        var prepared = sharedResultAdapter.prepare(1, "secret", new SharedResultAdapter.Notice(2, null, request));
        Files.copy(directory.resolve("input.png"), directory.resolve(prepared.relativeReadyKey()));
        return new SharedResultAdapter.Notice(2, prepared.relativeReadyKey(), request);
    }

    @Test void normalCompletesInsideOuterTransactionAndDoesNotDeleteLocalSource() throws Exception {
        var notice = ready(result);
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertTrue(Files.exists(outputStorage.file(1)));
            return null;
        }).when(outputService).complete(eq(1L), eq(2L), any());
        assertEquals("ACCEPTED", sharedResultAdapter.finish(1, "secret", notice));
        assertEquals(result.sha256(), SharedResultAdapter.sha(outputStorage.file(1)));
        assertTrue(Files.exists(directory.resolve("input.png")));
        assertTrue(sharedResultAdapter.observations.stream().filter(row -> row.containsKey("outerTransactionActive"))
                .allMatch(row -> Boolean.TRUE.equals(row.get("outerTransactionActive"))));
    }

    @Test void candidateUsesExistingAdoptRatherThanNormalComplete() throws Exception {
        when(resultCandidateService.check(eq(1L), eq("secret"), any())).thenReturn(new ResultCandidateService.Decision("UPLOAD"));
        when(resultCandidateService.adopt(1, "secret", result)).thenReturn(new ResultCandidateService.Decision("ACCEPTED"));
        assertEquals("ACCEPTED", sharedResultAdapter.finish(1, "secret", ready(result)));
        verify(resultCandidateService).adopt(1, "secret", result);
        verifyNoInteractions(outputService);
    }

    @Test void wrongSizeHashAndFormatDoNotInstall() throws Exception {
        var notice = ready(result);
        for (var wrong : new ResultCandidateRequest[]{
                new ResultCandidateRequest(result.inputFingerprint(), 1, "PNG", result.fileSize() + 1, result.sha256()),
                new ResultCandidateRequest(result.inputFingerprint(), 1, "PNG", result.fileSize(), "0".repeat(64)),
                new ResultCandidateRequest(result.inputFingerprint(), 1, "EXR", result.fileSize(), result.sha256())}) {
            assertThrows(BusinessException.class, () -> sharedResultAdapter.finish(1, "secret", new SharedResultAdapter.Notice(2, notice.relativeReadyKey(), wrong)));
        }
        assertFalse(Files.exists(outputStorage.file(1)));
        assertTrue(Files.exists(directory.resolve(notice.relativeReadyKey())));
        verifyNoInteractions(outputService);
    }

    @Test void invalidFormatDoesNotInstall() throws Exception {
        Files.write(directory.resolve("input.png"), new byte[]{1, 2, 3, 4});
        var malformed = new ResultCandidateRequest(result.inputFingerprint(), 1, "EXR", 4, SharedResultAdapter.sha(directory.resolve("input.png")));
        var notice = ready(malformed);
        assertThrows(BusinessException.class, () -> sharedResultAdapter.finish(1, "secret", notice));
        assertFalse(Files.exists(outputStorage.file(1)));
    }

    @Test void traversalUnissuedAndOtherAttemptKeysAreRejected() throws Exception {
        var notice = ready(result);
        for (String key : new String[]{"../../input.png", directory.resolve("input.png").toString(),
                "attempt-results/1/incoming/" + "0".repeat(32) + ".ready", notice.relativeReadyKey().replace("/1/", "/2/")}) {
            assertThrows(BusinessException.class, () -> sharedResultAdapter.finish(1, "secret", new SharedResultAdapter.Notice(2, key, result)));
        }
        verifyNoInteractions(outputService);
    }

    @Test void existingDifferentFinalBytesAreNeverReplaced() throws Exception {
        var notice = ready(result);
        Files.writeString(outputStorage.file(1), "existing-original");
        assertThrows(BusinessException.class, () -> sharedResultAdapter.finish(1, "secret", notice));
        assertEquals("existing-original", Files.readString(outputStorage.file(1)));
        verifyNoInteractions(outputService);
    }

    @Test void finalDispositionsDoNotTouchReadyOrCallCompletion() throws Exception {
        var notice = ready(result);
        for (String status : new String[]{"ACCEPTED", "ALREADY_COMPLETED", "CANCELLED", "ROUND_CHANGED"}) {
            when(resultCandidateService.check(1, "secret", result)).thenReturn(new ResultCandidateService.Decision(status));
            assertEquals(status, sharedResultAdapter.finish(1, "secret", notice));
            assertTrue(Files.exists(directory.resolve(notice.relativeReadyKey())));
        }
        verifyNoInteractions(outputService);
    }

    @Test void completionFailureDoubleKeepsInstalledPrivateFile() throws Exception {
        var notice = ready(result);
        doThrow(new IllegalStateException("테스트 DB 확정 실패")).when(outputService).complete(eq(1L), eq(2L), any());
        assertThrows(IllegalStateException.class, () -> sharedResultAdapter.finish(1, "secret", notice));
        assertEquals(result.sha256(), SharedResultAdapter.sha(outputStorage.file(1)));
        assertTrue(Files.exists(directory.resolve("input.png")));
    }

    @Test void symbolicLinkReadyIsRejectedWhereCreationIsSupported() throws Exception {
        var notice = ready(result);
        Path ready = directory.resolve(notice.relativeReadyKey()); Files.delete(ready);
        try { Files.createSymbolicLink(ready, directory.resolve("input.png")); }
        catch (IOException | UnsupportedOperationException failure) { Assumptions.abort("이 환경에서 symlink 생성 권한이 없습니다."); }
        assertThrows(BusinessException.class, () -> sharedResultAdapter.finish(1, "secret", notice));
        assertFalse(Files.exists(outputStorage.file(1)));
    }

    static final class MemoryTransaction extends AbstractPlatformTransactionManager {
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) {}
        @Override protected void doCommit(DefaultTransactionStatus status) {}
        @Override protected void doRollback(DefaultTransactionStatus status) {}
    }
}
