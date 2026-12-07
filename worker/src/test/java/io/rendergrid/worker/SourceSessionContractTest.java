package io.rendergrid.worker;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** 공용 Gradle/JUnit engine 없이 새 제품 타입만 직접 호출하는 제한된 계약 검증이다. */
public final class SourceSessionContractTest {
    private static final List<Map<String,Object>> results = new ArrayList<>();
    private static final AtomicLong readBytes = new AtomicLong();
    private static final byte[] DATA = {1, 2, 3, 4, 5, 6, 7, 8};
    @FunctionalInterface interface Action { void run() throws Exception; }
    private static void check(boolean value) { if (!value) throw new AssertionError("SourceSession 계약 검증이 다릅니다."); }
    private static <T extends Throwable> T denied(Class<T> type, Action action) throws Exception {
        try { action.run(); } catch (Throwable failure) { if (type.isInstance(failure)) return type.cast(failure); throw failure; }
        throw new AssertionError("예상한 계약 거부가 없습니다.");
    }
    private static void row(String name, Map<String,Object> fields) {
        Map<String,Object> out = new LinkedHashMap<>(fields); out.put("case", name); out.put("status", "PASS_NARROW"); results.add(out);
    }
    private static void await(CountDownLatch latch) throws InterruptedException { check(latch.await(5, TimeUnit.SECONDS)); }
    private static SourceSession session(Path file) throws IOException {
        return SourceSession.takeUnattestedOwnership(FileChannel.open(file, StandardOpenOption.READ));
    }
    private static Map<String,Object> snapshot(SourceSession sourceSession) {
        var snapshot = sourceSession.snapshot(); Map<String,Object> out = new LinkedHashMap<>();
        out.put("state", snapshot.state().name()); out.put("activeViews", snapshot.activeViews()); out.put("activeReads", snapshot.activeReads());
        out.put("parentOpen", snapshot.parentOpen()); out.put("firstFailureType", snapshot.firstFailureType()); return out;
    }
    private static void capability(Path root) {
        Path nonexistent = root.resolve("no-open-target"); var unsupported = SourceCapability.tryOpen(nonexistent);
        check(unsupported.disposition() == SourceCapability.Disposition.UNSUPPORTED && !unsupported.supported() && unsupported.firstCause() == null && !Files.exists(nonexistent));
        IOException denied = new AccessDeniedException("owned-fixture"); var access = SourceCapability.failedOpen(denied);
        IOException generic = new FileSystemException("owned-fixture", null, "sharing-like-text"); var other = SourceCapability.failedOpen(generic);
        IOException busy = new IOException("TEST provider 충돌 원인"); var conflict = SourceCapability.acquisitionConflict(busy);
        check(access.disposition() == SourceCapability.Disposition.ACCESS_DENIED && access.firstCause() == denied);
        check(other.disposition() == SourceCapability.Disposition.OPEN_FAILED && other.firstCause() == generic);
        check(conflict.disposition() == SourceCapability.Disposition.ACQUISITION_CONFLICT && conflict.firstCause() == busy);
        row("capability-unsupported-and-injected-open-failure-classification", Map.of("actualProtectedOpen", false, "statuses", List.of(unsupported.disposition().name(), access.disposition().name(), other.disposition().name(), conflict.disposition().name()), "fallbackFilesCreated", 0));
    }
    private static void rangeAndPosition(Path file) throws Exception {
        FileChannel parent = FileChannel.open(file, StandardOpenOption.READ); parent.position(3);
        try (SourceSession source = SourceSession.takeUnattestedOwnership(parent)) {
            check(!source.protectionAttested() && source.size() == 8);
            check(Arrays.stream(SourceSession.class.getDeclaredFields()).noneMatch(field -> field.getType() == Path.class));
            check(Arrays.stream(SourceView.class.getDeclaredFields()).noneMatch(field -> field.getType() == Path.class));
            denied(IllegalArgumentException.class, () -> source.acquireView(-1, 1)); denied(IllegalArgumentException.class, () -> source.acquireView(0, -1));
            denied(IllegalArgumentException.class, () -> source.acquireView(Long.MAX_VALUE, 1)); denied(IllegalArgumentException.class, () -> source.acquireView(1, Long.MAX_VALUE));
            denied(IllegalArgumentException.class, () -> source.acquireView(7, 2)); denied(IllegalArgumentException.class, () -> source.acquireView(9, 0));
            try (SourceView first = source.acquireView(1, 3); SourceView second = source.acquireView(4, 2)) {
                check(first.read() == 2); check(Arrays.equals(second.readAllBytes(), new byte[]{5, 6}));
                check(Arrays.equals(first.readAllBytes(), new byte[]{3, 4})); source.requireCurrent(first.completion()); source.requireCurrent(second.completion());
                readBytes.addAndGet(5); check(parent.position() == 3);
                row("bounds-overflow-interleaved-position", Map.of("rejectedRanges", 6, "firstReadBytes", first.returnedBytes(), "secondReadBytes", second.returnedBytes(), "parentPosition", parent.position(), "snapshot", snapshot(source)));
            }
        }
        check(!parent.isOpen());
    }
    private static void empty(Path root) throws Exception {
        Path file = Files.write(root.resolve("empty.bin"), new byte[0]);
        try (SourceSession source = session(file); SourceView view = source.acquireView(0, 0)) {
            check(view.read(new byte[0]) == 0); denied(IOException.class, view::completion); check(view.read() == -1); source.requireCurrent(view.completion());
            row("empty-range-needs-observed-eof", Map.of("size", source.size(), "readBytes", view.returnedBytes(), "snapshot", snapshot(source)));
        }
    }
    private static void viewClose(Path file) throws Exception {
        try (SourceSession source = session(file)) {
            SourceView partial = source.acquireView(0, 2); check(partial.read() == 1); partial.close(); partial.close();
            denied(IOException.class, partial::read); denied(IOException.class, partial::completion);
            try (SourceView exact = source.acquireView(0, 2)) { check(exact.read(new byte[2]) == 2); denied(IOException.class, exact::completion); }
            try (SourceView finished = source.acquireView(0, 2)) { finished.readAllBytes(); finished.close(); source.requireCurrent(finished.completion()); }
            readBytes.addAndGet(5); check(source.snapshot().parentOpen() && source.snapshot().activeViews() == 0);
            row("view-close-only-self-and-eof-completion", Map.of("snapshot", snapshot(source)));
        }
    }
    private static void generationAndCause(Path file) throws Exception {
        SourceSession first = session(file); SourceSession.ReadCompletion completion;
        SourceView originalView = first.acquireView(0, 1);
        try (originalView) { originalView.readAllBytes(); completion = originalView.completion(); }
        first.close(); first.close(); denied(IOException.class, () -> first.acquireView(0, 1)); denied(IOException.class, () -> first.requireCurrent(completion));
        try (SourceSession next = session(file)) {
            denied(IOException.class, () -> next.requireCurrent(completion));
            denied(IOException.class, () -> next.completion(originalView));
            IOException cause = new IOException("TEST 첫 읽기 오류"); next.invalidate(cause); next.invalidate(new EOFException("TEST 후속 오류"));
            check(next.firstFailure() == cause); denied(IOException.class, () -> next.acquireView(0, 1));
            row("closed-new-generation-first-cause", Map.of("differentGeneration", first.generation() != next.generation(), "snapshot", snapshot(next)));
        }
        readBytes.incrementAndGet();
    }
    private static void parallel(Path file) throws Exception {
        try (SourceSession source = session(file)) {
            var pool = Executors.newFixedThreadPool(2); CountDownLatch ready = new CountDownLatch(2), release = new CountDownLatch(1);
            try {
                var a = pool.submit(() -> { try (SourceView view = source.acquireView(0, 3)) { ready.countDown(); await(release); return view.readAllBytes(); } });
                var b = pool.submit(() -> { try (SourceView view = source.acquireView(3, 3)) { ready.countDown(); await(release); return view.readAllBytes(); } });
                await(ready); release.countDown(); check(Arrays.equals(a.get(5, TimeUnit.SECONDS), new byte[]{1,2,3})); check(Arrays.equals(b.get(5, TimeUnit.SECONDS), new byte[]{4,5,6}));
                check(source.snapshot().activeViews() == 0 && source.snapshot().activeReads() == 0); readBytes.addAndGet(6);
                row("parallel-independent-views", Map.of("snapshot", snapshot(source)));
            } finally { release.countDown(); pool.shutdownNow(); check(pool.awaitTermination(5, TimeUnit.SECONDS)); }
        }
    }
    private static final class ControlledChannel extends FileChannel {
        final FileChannel delegate;
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        volatile boolean gate, forceEof; volatile IOException readFailure, closeFailure, sizeFailure;
        ControlledChannel(Path file) throws IOException { delegate = FileChannel.open(file, StandardOpenOption.READ); }
        @Override public int read(ByteBuffer target, long position) throws IOException {
            if (gate) { entered.countDown(); try { await(release); } catch (InterruptedException cause) { Thread.currentThread().interrupt(); throw new IOException("TEST read gate 중단", cause); } }
            if (readFailure != null) throw readFailure;
            if (forceEof) return -1;
            int count = delegate.read(target, position); if (count > 0) readBytes.addAndGet(count); return count;
        }
        @Override protected void implCloseChannel() throws IOException { delegate.close(); if (closeFailure != null) throw closeFailure; }
        @Override public long size() throws IOException { if (sizeFailure != null) throw sizeFailure; return delegate.size(); }
        @Override public long position() throws IOException { return delegate.position(); }
        @Override public FileChannel position(long value) throws IOException { delegate.position(value); return this; }
        @Override public int read(ByteBuffer value) throws IOException { return delegate.read(value); }
        @Override public long read(ByteBuffer[] values, int offset, int length) throws IOException { return delegate.read(values, offset, length); }
        @Override public int write(ByteBuffer value) { throw new NonWritableChannelException(); }
        @Override public int write(ByteBuffer value, long position) { throw new NonWritableChannelException(); }
        @Override public long write(ByteBuffer[] values, int offset, int length) { throw new NonWritableChannelException(); }
        @Override public FileChannel truncate(long size) { throw new NonWritableChannelException(); }
        @Override public void force(boolean metadata) throws IOException { delegate.force(metadata); }
        @Override public long transferTo(long position, long count, WritableByteChannel target) throws IOException { return delegate.transferTo(position, count, target); }
        @Override public long transferFrom(ReadableByteChannel source, long position, long count) { throw new NonWritableChannelException(); }
        @Override public MappedByteBuffer map(MapMode mode, long position, long size) { throw new UnsupportedOperationException("TEST mapping 미지원"); }
        @Override public FileLock lock(long position, long size, boolean shared) { throw new UnsupportedOperationException("TEST lock 미지원"); }
        @Override public FileLock tryLock(long position, long size, boolean shared) { throw new UnsupportedOperationException("TEST lock 미지원"); }
    }
    private static void fault(Path file, IOException failure, boolean eof) throws Exception {
        ControlledChannel channel = new ControlledChannel(file);
        try (SourceSession source = SourceSession.takeUnattestedOwnership(channel)) {
            SourceSession.ReadCompletion old;
            try (SourceView previous = source.acquireView(0, 1)) { previous.readAllBytes(); old = previous.completion(); }
            channel.readFailure = failure; channel.forceEof = eof;
            try (SourceView view = source.acquireView(0, 2)) {
                IOException caught = denied(IOException.class, view::read);
                check(eof ? caught instanceof EOFException : caught == failure); check(source.firstFailure() == caught && source.snapshot().state() == SourceSession.State.INVALID);
                denied(IOException.class, () -> source.requireCurrent(old)); denied(IOException.class, () -> source.acquireView(0, 1));
                source.invalidate(new IOException("TEST 후속 원인")); check(source.firstFailure() == caught);
                row("injected-" + caught.getClass().getSimpleName(), Map.of("actualNativeFault", false, "exceptionType", caught.getClass().getSimpleName(), "snapshot", snapshot(source)));
            }
        }
    }
    private static void gateAndTimeout(Path file) throws Exception {
        ControlledChannel channel = new ControlledChannel(file);
        try (SourceSession source = SourceSession.takeUnattestedOwnership(channel)) {
            SourceSession.ReadCompletion old;
            try (SourceView done = source.acquireView(0, 1)) { done.readAllBytes(); old = done.completion(); }
            SourceView view = source.acquireView(0, 2); channel.gate = true; var pool = Executors.newSingleThreadExecutor();
            try {
                var read = pool.submit(() -> view.read(new byte[2])); await(channel.entered); check(source.snapshot().activeReads() == 1);
                denied(IllegalStateException.class, view::read); view.close(); check(source.snapshot().activeViews() == 1 && source.snapshot().parentOpen());
                IOException timeout = denied(IOException.class, () -> source.close(Duration.ZERO));
                check(source.firstFailure() == timeout && source.snapshot().state() == SourceSession.State.INVALID && channel.isOpen());
                denied(IOException.class, () -> source.requireCurrent(old)); denied(IOException.class, () -> source.acquireView(0, 1));
                channel.release.countDown(); check(read.get(5, TimeUnit.SECONDS) == 2); check(source.snapshot().activeReads() == 0 && source.snapshot().activeViews() == 0);
                source.close(); check(source.snapshot().state() == SourceSession.State.CLOSED && !channel.isOpen());
                row("controlled-inflight-close-and-drain-timeout", Map.of("gateBeforeNativeRead", true, "nativeBlockedRead", false, "returnedAfterViewClose", 2, "snapshot", snapshot(source)));
            } finally { channel.release.countDown(); view.close(); pool.shutdownNow(); check(pool.awaitTermination(5, TimeUnit.SECONDS)); }
        }
    }
    private static void draining(Path file) throws Exception {
        try (SourceSession source = session(file)) {
            SourceView view = source.acquireView(0, 1); var pool = Executors.newSingleThreadExecutor();
            try {
                CountDownLatch started = new CountDownLatch(1); var close = pool.submit(() -> { started.countDown(); source.close(); return true; }); await(started);
                // 상태 통지를 제한시간 안에서 기다린다. native I/O block 증거로 사용하지 않는다.
                long deadline = System.nanoTime() + 5_000_000_000L;
                synchronized (source) {
                    while (source.snapshot().state() == SourceSession.State.ACTIVE) {
                        long remaining = deadline - System.nanoTime(); check(remaining > 0);
                        TimeUnit.NANOSECONDS.timedWait(source, remaining);
                    }
                }
                check(source.snapshot().state() == SourceSession.State.DRAINING && source.snapshot().parentOpen()); denied(IOException.class, () -> source.acquireView(0, 1));
                denied(IOException.class, () -> source.close(Duration.ZERO)); check(source.firstFailure() == null && source.snapshot().state() == SourceSession.State.DRAINING);
                check(view.read() == 1); view.close(); check(close.get(5, TimeUnit.SECONDS)); readBytes.incrementAndGet();
                row("draining-stops-issue-permits-existing-view", Map.of("snapshot", snapshot(source)));
            } finally { view.close(); pool.shutdownNow(); check(pool.awaitTermination(5, TimeUnit.SECONDS)); }
        }
    }
    private static void interrupt(Path file) throws Exception {
        try (SourceSession source = session(file); SourceView view = source.acquireView(0, 1)) {
            var pool = Executors.newSingleThreadExecutor();
            try {
                String type = pool.submit(() -> { Thread.currentThread().interrupt(); try { return denied(IOException.class, view::read).getClass().getSimpleName(); } finally { Thread.interrupted(); } }).get(5, TimeUnit.SECONDS);
                check(type.equals(ClosedByInterruptException.class.getSimpleName()) && source.snapshot().state() == SourceSession.State.INVALID && !source.snapshot().parentOpen());
                row("actual-preinterrupted-read-entry", Map.of("exceptionType", type, "nativeBlockedRead", false, "snapshot", snapshot(source)));
            } finally { pool.shutdownNow(); check(pool.awaitTermination(5, TimeUnit.SECONDS)); }
        }
    }
    private static void adoptionAndCloseFailures(Path file) throws Exception {
        ControlledChannel failing = new ControlledChannel(file); IOException size = new IOException("TEST size 실패"); IOException cleanup = new IOException("TEST close 실패"); failing.sizeFailure = size; failing.closeFailure = cleanup;
        IOException observed = denied(IOException.class, () -> SourceSession.takeUnattestedOwnership(failing)); check(observed == size && observed.getSuppressed().length == 1 && observed.getSuppressed()[0] == cleanup && !failing.isOpen());
        ControlledChannel close = new ControlledChannel(file); close.closeFailure = cleanup; SourceSession source = SourceSession.takeUnattestedOwnership(close);
        check(denied(IOException.class, source::close) == cleanup && source.snapshot().state() == SourceSession.State.INVALID); source.close(); check(source.snapshot().state() == SourceSession.State.CLOSED && source.firstFailure() == cleanup);
        row("adoption-and-parent-close-failures-preserved", Map.of("adoptionSuppressed", 1, "snapshot", snapshot(source), "faultsInjected", true));
    }
    private static void unexpectedParentClose(Path file) throws Exception {
        FileChannel parent = FileChannel.open(file, StandardOpenOption.READ);
        try (SourceSession source = SourceSession.takeUnattestedOwnership(parent); SourceView view = source.acquireView(0, 1)) {
            // 소유권 계약을 위반한 외부 close도 후속 읽기에서 보수적으로 감지한다.
            parent.close(); IOException failure = denied(IOException.class, view::read);
            check(failure instanceof ClosedChannelException && source.firstFailure() == failure && source.snapshot().state() == SourceSession.State.INVALID);
            denied(IOException.class, () -> source.acquireView(0, 1));
            row("actual-unexpected-parent-close", Map.of("exceptionType", failure.getClass().getSimpleName(), "ownershipViolationInjected", true, "snapshot", snapshot(source)));
        }
    }
    private static String json(Object value) {
        if (value == null || value instanceof Number || value instanceof Boolean) return String.valueOf(value);
        if (value instanceof Map<?,?> map) { List<String> fields = new ArrayList<>(); map.forEach((key,item) -> fields.add(json(key.toString()) + ":" + json(item))); return "{" + String.join(",", fields) + "}"; }
        if (value instanceof List<?> list) return "[" + String.join(",", list.stream().map(SourceSessionContractTest::json).toList()) + "]";
        return "\"" + value.toString().replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]).toRealPath(); check(Files.readString(root.resolve(".d1-owned")).equals(args[1]));
        long deadline = System.nanoTime() + 5_000_000_000L; while (!Files.exists(root.resolve("permit"))) { check(System.nanoTime() < deadline); Thread.sleep(5); }
        Map<String,Object> result = new LinkedHashMap<>(); result.put("cases", results);
        try {
            String provider = root.getFileSystem().provider().getClass().getName(); check(provider.equals("sun.nio.fs.WindowsFileSystemProvider") && Files.getFileStore(root).type().equals("NTFS") && System.getProperty("java.vendor").equals("Eclipse Adoptium") && System.getProperty("java.runtime.version").equals("21.0.11+10-LTS") && Path.of(System.getProperty("java.home")).toRealPath().equals(Path.of(args[2]).toRealPath()));
            result.put("runtime", Map.of("vendor", System.getProperty("java.vendor"), "version", System.getProperty("java.runtime.version"), "provider", provider, "filesystem", "NTFS", "javaHomeMatches", true));
            Path file = Files.write(root.resolve("data.bin"), DATA);
            capability(root); rangeAndPosition(file); empty(root); viewClose(file); generationAndCause(file); parallel(file);
            fault(file, new IOException("TEST read 오류"), false); fault(file, new AsynchronousCloseException(), false); fault(file, new ClosedChannelException(), false); fault(file, null, true);
            gateAndTimeout(file); draining(file); interrupt(file); adoptionAndCloseFailures(file); unexpectedParentClose(file);
            results.add(Map.of("case", "actual-protected-opener-windows-linux-native-block", "status", "NOT_TESTED"));
            result.put("status", "PASS_NARROW_ONLY");
        } catch (Throwable failure) { result.put("status", "FAIL"); result.put("failureType", failure.getClass().getSimpleName()); failure.printStackTrace(); }
        result.put("instrumentedAndSourceCountedReadBytes", readBytes.get()); result.put("readCounterScope", "TEST_WRAPPER_PLUS_SUCCESSFUL_PLAIN_CASE_COUNTS_NOT_ALL_OS_IO");
        result.put("productionProtectionSupported", false); Path staged = root.resolve("contracts.tmp"); Files.writeString(staged, json(result)); Files.move(staged, root.resolve("contracts.json"), StandardCopyOption.ATOMIC_MOVE);
        if (!"PASS_NARROW_ONLY".equals(result.get("status"))) System.exit(1);
    }
}
