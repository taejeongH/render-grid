package io.rendergrid.worker;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** 응답 지연과 느린 업로드를 혼동하지 않도록 수신 바이트와 호출자의 명시 재시도를 구분한다. */
class OutputRequestTimeoutTest {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fiveSecondTimeoutDoesNotRetryUntilCallerInvokesAgain(boolean candidate) throws Exception {
        byte[] bytes = new byte[32768];
        Path file = Files.write(directory.resolve("result"), bytes);
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger closedResponses = new AtomicInteger();
        AtomicLong received = new AtomicLong();
        CountDownLatch release = new CountDownLatch(1);
        var executor = Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/api/v1/internal/attempts/1/", exchange -> {
            try {
                int request = requests.incrementAndGet();
                received.addAndGet(exchange.getRequestBody().transferTo(OutputStream.nullOutputStream()));
                if (request == 1) {
                    try { release.await(7, TimeUnit.SECONDS); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                }
                try { exchange.sendResponseHeaders(201, -1); }
                catch (IOException clientClosed) {
                    // timeout 뒤 상대가 끊은 응답 쓰기는 횟수로 남기며 성공 응답으로 해석하지 않는다.
                    closedResponses.incrementAndGet();
                }
            } finally { exchange.close(); }
        });
        server.start();
        WorkerConfiguration configuration = new WorkerConfiguration("fixture", URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                directory, "unused", "test-only-token", Duration.ofSeconds(10));
        AssignedTask task = new AssignedTask(1, 1, 1, "fixture.blend", "Scene", 1, "CYCLES", "CPU", "a".repeat(43), "b".repeat(64), 1);
        ResultJournal.Entry entry = new ResultJournal.Entry(task, 1, "fixture", "PENDING", null, null, "PNG", bytes.length, "c".repeat(64));
        try (WorkerApiClient client = new WorkerApiClient(configuration)) {
            long start = System.nanoTime();
            WorkerTransportException failure = assertThrows(WorkerTransportException.class, () -> upload(client, candidate, entry, file));
            assertInstanceOf(HttpTimeoutException.class, failure.getCause());
            double seconds = (System.nanoTime() - start) / 1e9;
            assertTrue(seconds >= 4 && seconds < 8, "5초 요청 제한 범위를 벗어났습니다.");
            assertEquals(1, requests.get(), "WorkerApiClient가 자동 재전송했습니다.");
            assertEquals(bytes.length, received.get());
            release.countDown();
            upload(client, candidate, entry, file);
            assertEquals(2, requests.get());
            assertEquals(2L * bytes.length, received.get());
            assertTrue(Files.exists(file), "응답 유실만으로 로컬 결과를 삭제하면 안 됩니다.");
            System.out.println("ISSUE134_TIMEOUT " + (candidate ? "candidate" : "normal") + " elapsedSeconds=" + seconds
                    + " requests=" + requests.get() + " receivedBytes=" + received.get() + " closedResponses=" + closedResponses.get());
        } finally { release.countDown(); server.stop(0); executor.shutdownNow(); }
    }

    private static void upload(WorkerApiClient client, boolean candidate, ResultJournal.Entry entry, Path file) throws Exception {
        if (candidate) client.uploadCandidate(entry, file);
        else client.uploadOutput(1, 1, file);
    }
}
