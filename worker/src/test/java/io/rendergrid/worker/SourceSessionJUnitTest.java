package io.rendergrid.worker;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 기존 standalone 원본을 바꾸지 않고 같은 계약 assertion을 JUnit에 등록한다. */
@Execution(ExecutionMode.SAME_THREAD)
class SourceSessionJUnitTest {
    @TempDir Path directory;
    private Path file;

    @BeforeEach
    void prepareOwnFixture() throws IOException {
        file = Files.write(directory.resolve("source.bin"), new byte[]{1, 2, 3, 4, 5, 6, 7, 8});
    }

    /** 애플리케이션 TEST 클래스의 private 계약만 호출한다. JDK/provider 반사 접근은 하지 않는다. */
    private void invokeOriginal(String name, Class<?>[] parameterTypes, Object... arguments) throws Exception {
        Method method = SourceSessionContractTest.class.getDeclaredMethod(name, parameterTypes);
        method.setAccessible(true);
        try { method.invoke(null, arguments); }
        catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw new AssertionError("기존 계약의 실패 원인을 전달할 수 없습니다.", cause);
        }
    }

    private void original(String name, Path path) throws Exception {
        invokeOriginal(name, new Class<?>[]{Path.class}, path);
    }

    private void injectedFault(IOException failure, boolean eof) throws Exception {
        invokeOriginal("fault", new Class<?>[]{Path.class, IOException.class, boolean.class}, file, failure, eof);
    }

    @Test void unsupportedCapabilityAndInjectedOpenFailureClassification() throws Exception { original("capability", directory); }
    @Test void rejectsBadRangesAndKeepsIndependentCursorsAndParentPosition() throws Exception { original("rangeAndPosition", file); }
    @Test void emptyRangeRequiresObservedEof() throws Exception { original("empty", directory); }
    @Test void childCloseKeepsParentAndDoesNotInventEof() throws Exception { original("viewClose", file); }
    @Test void rejectsOldGenerationAndPreservesFirstCause() throws Exception { original("generationAndCause", file); }
    @Test void parallelViewsKeepIndependentOffsets() throws Exception { original("parallel", file); }
    @Test void injectedReadFailureInvalidatesSource() throws Exception { injectedFault(new IOException("TEST 읽기 실패"), false); }
    @Test void injectedAsyncCloseInvalidatesSource() throws Exception { injectedFault(new AsynchronousCloseException(), false); }
    @Test void injectedClosedChannelInvalidatesSource() throws Exception { injectedFault(new ClosedChannelException(), false); }
    @Test void injectedPrematureEofInvalidatesSource() throws Exception { injectedFault(null, true); }
    @Test void controlledInflightCloseAndDrainTimeoutPreserveInvalidState() throws Exception { original("gateAndTimeout", file); }
    @Test void drainingRejectsNewViewsAndConcurrentOwnerClose() throws Exception { original("draining", file); }
    @Test void preinterruptedReadEntryClosesPlainChannel() throws Exception { original("interrupt", file); }
    @Test void injectedAdoptionAndParentCloseFailuresKeepSuppressedCause() throws Exception { original("adoptionAndCloseFailures", file); }
    @Test void unexpectedCallerParentCloseInvalidatesSource() throws Exception { original("unexpectedParentClose", file); }

    @Test void closeWinningBeforeFirstReadAdmissionDoesNotStartDataIo() throws Exception {
        closeBeforeAdmission(false);
    }

    @Test void closeWinningBeforeEofAdmissionCannotMintCompletion() throws Exception {
        closeBeforeAdmission(true);
    }

    private void closeBeforeAdmission(boolean payloadAlreadyRead) throws Exception {
        try (SourceSession source = SourceSession.takeUnattestedOwnership(FileChannel.open(file, StandardOpenOption.READ))) {
            SourceView view = source.acquireView(0, 1);
            if (payloadAlreadyRead) assertEquals(1, view.read(new byte[1]));
            var executor = Executors.newSingleThreadExecutor();
            try {
                CountDownLatch started = new CountDownLatch(1);
                Future<Integer> read;
                synchronized (source) {
                    read = executor.submit(() -> { started.countDown(); return view.read(); });
                    assertTrue(started.await(5, TimeUnit.SECONDS));
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    // read의 CAS 획득을 관측하고 session admission만 자기 monitor로 막는다. native block이 아니다.
                    while (!view.isReadInProgress()) {
                        assertTrue(System.nanoTime() < deadline, "read가 admission 직전 경계에 도달하지 못했습니다.");
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                    }
                    assertEquals(0, source.snapshot().activeReads());
                    assertEquals(1, source.snapshot().activeViews());
                    view.close();
                    assertTrue(view.isViewClosed());
                    assertThrows(IOException.class, view::completion);
                }
                ExecutionException failure = assertThrows(ExecutionException.class, () -> read.get(5, TimeUnit.SECONDS));
                assertInstanceOf(IOException.class, failure.getCause());
                assertFalse(view.isReadInProgress());
                assertEquals(payloadAlreadyRead ? 1 : 0, view.returnedBytes());
                assertThrows(IOException.class, view::completion);
                assertEquals(SourceSession.State.ACTIVE, source.snapshot().state());
                assertTrue(source.snapshot().parentOpen());
                assertEquals(0, source.snapshot().activeViews());
                assertEquals(0, source.snapshot().activeReads());
                assertNull(source.firstFailure());
                try (SourceView fresh = source.acquireView(0, 1)) {
                    assertEquals(1, fresh.readAllBytes().length);
                    source.requireCurrent(fresh.completion());
                }
            } finally {
                view.close();
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }
}
