package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.ProcessResult;
import org.junit.jupiter.api.*;
import java.io.File;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class FileMonitorServiceConsumerTest {
    Path root;
    FileMonitorService monitor;
    ProcessedFileLogger logger;
    String previousFailedDirectory;
    @BeforeEach void setup() throws Exception {
        root = Files.createTempDirectory(Files.createDirectories(Path.of("target/consumer-tests")), "case-");
        MusicConfig config = MusicConfig.getInstance();
        previousFailedDirectory = config.getFailedDirectory();
        config.setMonitorDirectory(root.toString());
        config.setSupportedFormats(new String[]{"flac"});
        config.setDbType("file");
        config.setProcessedFileLogPath(root.resolve("processed.log").toString());
        logger = new ProcessedFileLogger(config, null);
        monitor = new FileMonitorService(config, logger);
    }
    @AfterEach void stop() {
        try { monitor.stop(); }
        finally { MusicConfig.getInstance().setFailedDirectory(previousFailedDirectory); }
    }
    File file(String name) throws Exception {
        // These are queue tests; prevent watch events from adding duplicate inputs.
        Field keys = FileMonitorService.class.getDeclaredField("watchKeys");
        keys.setAccessible(true);
        ((Map<?, ?>) keys.get(monitor)).clear();
        return Files.writeString(root.resolve(name + ".flac"), "audio").toFile();
    }
    @SuppressWarnings("unchecked") String state(String task) {
        return (String) ((Map<String, Map<String, Object>>) monitor.getHealthSnapshot().get("tasks")).get(task).get("state");
    }
    void awaitState(String task, String state) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!state.equals(state(task)) && System.nanoTime() < deadline) Thread.yield();
        assertEquals(state, state(task));
    }
    @Test void runtimeFailureRecordedAndNextFileRuns() throws Exception {
        CountDownLatch next = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        monitor.setFileReadyCallbackWithResult(f -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException("before/finally failure");
            next.countDown(); return ProcessResult.SUCCESS;
        });
        monitor.start();
        File first = file("first"), second = file("second");
        monitor.requeueFiles(List.of(first, second));
        assertTrue(next.await(8, TimeUnit.SECONDS));
        assertTrue(logger.isFileProcessed(first));
        assertTrue(Files.readString(root.resolve("processed.log")).contains("FAILED"));
        assertEquals(2, calls.get());
        assertNotEquals("FAULTED", state("consumer"));
    }
    @Test void simulatedErrorFaultsWithoutFailedOrNextConsumption() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        monitor.setFileReadyCallbackWithResult(f -> { calls.incrementAndGet(); throw new OutOfMemoryError("simulated only"); });
        monitor.start();
        File first = file("first"), second = file("second");
        monitor.requeueFiles(List.of(first, second));
        awaitState("consumer", "FAULTED");
        assertFalse(logger.isFileProcessed(first));
        assertEquals(1, calls.get());
        assertFalse(monitor.isConsumerAvailable());
        assertThrows(IllegalStateException.class, () -> monitor.requeueFiles(List.of(second)));
        assertTrue(monitor.getHealthSnapshot().get("lastFault").toString().contains("OutOfMemoryError"));
        assertFalse(monitor.getHealthSnapshot().toString().contains("simulated only"));
    }
    @Test void retryHasRuntimeIsolationAndFatalBoundary() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch first = new CountDownLatch(1);
        monitor.setFileReadyCallbackWithResult(f -> {
            if (calls.incrementAndGet() == 1) { first.countDown(); throw new IllegalArgumentException("retry ordinary"); }
            throw new OutOfMemoryError("retry simulated");
        });
        monitor.start();
        // Exercise retry deterministically, without filesystem events enqueuing the same files in main.
        Field keys = FileMonitorService.class.getDeclaredField("watchKeys");
        keys.setAccessible(true); ((Map<?, ?>) keys.get(monitor)).clear();
        File ordinary = file("ordinary"), fatal = file("fatal");
        Method enqueue = FileMonitorService.class.getDeclaredMethod("addToFailedQueue", File.class, int.class);
        enqueue.setAccessible(true);
        enqueue.invoke(monitor, ordinary, 0);
        assertTrue(first.await(8, TimeUnit.SECONDS));
        enqueue.invoke(monitor, fatal, 0);
        awaitState("retry", "FAULTED");
        assertTrue(logger.isFileProcessed(ordinary));
        assertFalse(logger.isFileProcessed(fatal));
        assertEquals(2, calls.get());
    }
    @Test void pauseResumeAndStopNeverCreateAnotherConsumer() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger(), maximum = new AtomicInteger();
        monitor.setFileReadyCallbackWithResult(f -> {
            maximum.accumulateAndGet(active.incrementAndGet(), Math::max); entered.countDown();
            try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            finally { active.decrementAndGet(); }
            return ProcessResult.SUCCESS;
        });
        monitor.start(); monitor.start(); monitor.pause();
        monitor.requeueFiles(List.of(file("one")));
        monitor.resume();
        assertTrue(entered.await(8, TimeUnit.SECONDS));
        monitor.stop(); release.countDown();
        awaitState("consumer", "STOPPED");
        assertEquals(1, maximum.get());
        assertThrows(IllegalStateException.class, monitor::start);
    }
    @Test void unavailableAdmissionDoesNotExecuteRecordDeletion() throws Exception {
        AtomicInteger deleted = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> monitor.requeueFiles(List.of(), deleted::incrementAndGet));
        assertEquals(0, deleted.get());
        monitor.start(); monitor.stop();
        assertThrows(IllegalStateException.class, () -> monitor.requeueFiles(List.of(), deleted::incrementAndGet));
        assertEquals(0, deleted.get());
    }
    @Test void reidentifyFaultKeepsExistingRecord() throws Exception {
        monitor.setFileReadyCallbackWithResult(f -> { throw new OutOfMemoryError("test"); });
        monitor.start();
        File source = file("record");
        logger.markFileAsProcessed(source, "recording", "Artist", "Title", "Album");
        monitor.requeueFiles(List.of(source));
        awaitState("consumer", "FAULTED");
        ProcessedRecordService service = new ProcessedRecordService(MusicConfig.getInstance(), logger, null, null, null, () -> monitor);
        var targets = logger.findRecordsByPaths(List.of(source.getAbsolutePath()));
        assertEquals(1, targets.size());
        assertThrows(IllegalStateException.class, () -> service.reidentify(targets));
        assertTrue(logger.isFileProcessed(source));
    }
    @Test void stopAdmissionRaceDoesNotDeleteAfterStop() throws Exception {
        monitor.start();
        CountDownLatch deletionEntered = new CountDownLatch(1), release = new CountDownLatch(1), stopped = new CountDownLatch(1);
        AtomicInteger deleted = new AtomicInteger();
        Thread admission = new Thread(() -> monitor.requeueFiles(List.of(), () -> {
            deletionEntered.countDown();
            try { release.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            deleted.incrementAndGet();
        }));
        admission.start(); assertTrue(deletionEntered.await(5, TimeUnit.SECONDS));
        Thread stopper = new Thread(() -> { monitor.stop(); stopped.countDown(); });
        stopper.start(); release.countDown();
        admission.join(5000); assertTrue(stopped.await(8, TimeUnit.SECONDS));
        assertEquals(1, deleted.get());
        assertThrows(IllegalStateException.class, () -> monitor.requeueFiles(List.of(), deleted::incrementAndGet));
        assertEquals(1, deleted.get());
    }
    @Test void persistenceFailureIsRetainedAndNextFileContinues() throws Exception {
        CountDownLatch next = new CountDownLatch(1); AtomicInteger calls = new AtomicInteger();
        monitor.setFileReadyCallbackWithResult(f -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException("ordinary");
            next.countDown(); return ProcessResult.SUCCESS;
        });
        monitor.start();
        MusicConfig.getInstance().setProcessedFileLogPath(root.toString()); // directory cannot be appended as a file
        monitor.requeueFiles(List.of(file("first"), file("second")));
        assertTrue(next.await(8, TimeUnit.SECONDS));
        assertEquals(1, monitor.getHealthSnapshot().get("unrecordedFailureCount"));
        assertNotEquals("FAULTED", state("consumer"));
    }
    @Test void missingStartupDirectoryIsNotRunning() throws Exception {
        monitor.stop();
        MusicConfig.getInstance().setMonitorDirectory(root.resolve("missing").toString());
        monitor = new FileMonitorService(MusicConfig.getInstance(), logger);
        monitor.start(); assertFalse(monitor.isRunning()); assertEquals("NOT_STARTED", state("consumer"));
    }
    @Test void nullResultIsRecordedAsFailure() throws Exception {
        monitor.setFileReadyCallbackWithResult(f -> null);
        monitor.start(); File first = file("null"); monitor.requeueFiles(List.of(first));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!logger.isFileProcessed(first) && System.nanoTime() < deadline) Thread.yield();
        assertTrue(logger.isFileProcessed(first));
        assertNotEquals("FAULTED", state("consumer"));
    }

    @Test void reviewPrefixDrainsQuicklyAndNormalCallsKeepInterval() throws Exception {
        CountDownLatch done = new CountDownLatch(2);
        CountDownLatch allQueued = new CountDownLatch(1);
        List<Long> starts = new CopyOnWriteArrayList<>();
        monitor.setAutoProcessingSkipPredicate(f -> {
            if (f.getName().startsWith("a-review")) {
                try { allQueued.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return true;
            }
            return false;
        });
        monitor.setFileReadyCallbackWithResult(f -> {
            assertFalse(f.getName().startsWith("a-review"));
            starts.add(System.nanoTime()); done.countDown(); return ProcessResult.SUCCESS;
        });
        monitor.start();
        List<File> files = new ArrayList<>();
        for (int i = 0; i < 5; i++) files.add(file("a-review" + i));
        files.add(file("b-normal")); files.add(file("c-normal"));
        long before = System.nanoTime(); monitor.requeueFiles(files);
        allQueued.countDown();
        assertTrue(done.await(7, TimeUnit.SECONDS));
        assertEquals(2, starts.size());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(starts.get(0) - before) < 4000);
        assertTrue(TimeUnit.NANOSECONDS.toMillis(starts.get(1) - starts.get(0)) >= 1900);
        for (int i = 0; i < 5; i++) assertFalse(logger.isFileProcessed(files.get(i)));
    }

    @Test void exhaustedReviewRetriesNeverRecordCopyOrProcessAndDoNotWait() throws Exception {
        MusicConfig.getInstance().setFailedDirectory(root.resolve("failed").toString());
        CountDownLatch done = new CountDownLatch(1); AtomicInteger calls = new AtomicInteger();
        monitor.setAutoProcessingSkipPredicate(f -> f.getName().startsWith("review"));
        monitor.setFileReadyCallbackWithResult(f -> {
            calls.incrementAndGet(); done.countDown(); return ProcessResult.SUCCESS;
        });
        monitor.start();
        Method enqueue = FileMonitorService.class.getDeclaredMethod("addToFailedQueue", File.class, int.class);
        enqueue.setAccessible(true);
        List<File> reviews = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            File f = file("review" + i); reviews.add(f); enqueue.invoke(monitor, f, Integer.MAX_VALUE);
        }
        enqueue.invoke(monitor, file("ordinary"), 0);
        assertTrue(done.await(4, TimeUnit.SECONDS)); assertEquals(1, calls.get());
        for (File f : reviews) { assertTrue(f.exists()); assertFalse(logger.isFileProcessed(f)); }
        assertFalse(Files.exists(root.resolve("failed")));
    }

    @Test void predicateRuntimeExceptionFallsBackToOrdinaryProcessing() throws Exception {
        CountDownLatch done = new CountDownLatch(2);
        monitor.setAutoProcessingSkipPredicate(f -> { throw new IllegalStateException("review unavailable"); });
        monitor.setFileReadyCallbackWithResult(f -> { done.countDown(); return ProcessResult.SUCCESS; });
        monitor.start(); monitor.requeueFiles(List.of(file("a"), file("b")));
        assertTrue(done.await(7, TimeUnit.SECONDS));
        assertNotEquals("FAULTED", state("consumer")); assertNotEquals("FAULTED", state("retry"));
    }

    @Test void dynamicReviewStateSkipsRemainingQueuedFiles() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean pending = new java.util.concurrent.atomic.AtomicBoolean();
        CountDownLatch first = new CountDownLatch(1), release = new CountDownLatch(1), last = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        monitor.setAutoProcessingSkipPredicate(f -> pending.get() && f.getName().startsWith("b-review"));
        monitor.setFileReadyCallbackWithResult(f -> {
            calls.incrementAndGet();
            if (f.getName().startsWith("a")) {
                first.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            } else last.countDown();
            return ProcessResult.SUCCESS;
        });
        monitor.start(); List<File> files = new ArrayList<>(); files.add(file("a-trigger"));
        for (int i = 0; i < 5; i++) files.add(file("b-review" + i));
        files.add(file("c-last")); monitor.requeueFiles(files);
        assertTrue(first.await(5, TimeUnit.SECONDS)); pending.set(true); release.countDown();
        assertTrue(last.await(5, TimeUnit.SECONDS)); assertEquals(2, calls.get());
    }

    @Test void noPredicatePreservesProcessingAndInterval() throws Exception {
        CountDownLatch enqueued = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2); List<Long> starts = new CopyOnWriteArrayList<>();
        monitor.setFileReadyCallbackWithResult(f -> {
            starts.add(System.nanoTime());
            try { enqueued.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            done.countDown(); return ProcessResult.SUCCESS;
        });
        monitor.start(); monitor.requeueFiles(List.of(file("a-review"), file("b-review")));
        enqueued.countDown();
        assertTrue(done.await(7, TimeUnit.SECONDS)); assertEquals(2, starts.size());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(starts.get(1) - starts.get(0)) >= 1900);
    }

    @Test void automaticAdmissionFiltersAfterProcessedCheck() throws Exception {
        AtomicInteger checks = new AtomicInteger(), calls = new AtomicInteger();
        monitor.setAutoProcessingSkipPredicate(f -> { checks.incrementAndGet(); return true; });
        monitor.setFileReadyCallbackWithResult(f -> { calls.incrementAndGet(); return ProcessResult.SUCCESS; });
        monitor.start(); File processed = file("processed"), pending = file("pending");
        logger.markFileAsProcessed(processed, "id", "artist", "title", "album");
        Method admission = FileMonitorService.class.getDeclaredMethod("addToQueue", Path.class, boolean.class);
        admission.setAccessible(true); admission.invoke(monitor, processed.toPath(), false);
        assertEquals(0, checks.get()); admission.invoke(monitor, pending.toPath(), false);
        assertEquals(1, checks.get()); assertEquals(0, monitor.getQueueSize()); assertEquals(0, calls.get());
    }

    @Test void nestedMultidiscScanFiltersOncePerDirectoryAndCountsRealAlbums() throws Exception {
        Path album = Files.createDirectories(root.resolve("Artist/Album"));
        Path disc1 = Files.createDirectories(album.resolve("Disc 1"));
        Path disc2 = Files.createDirectories(album.resolve("CD2"));
        Path other = Files.createDirectories(root.resolve("Artist/Other"));
        File processed = Files.writeString(disc1.resolve("processed.flac"), "audio").toFile();
        logger.markFileAsProcessed(processed, "id", "artist", "title", "album");
        Files.writeString(disc1.resolve("one.flac"), "audio"); Files.writeString(disc1.resolve("two.flac"), "audio");
        Files.writeString(disc2.resolve("three.flac"), "audio"); Files.writeString(other.resolve("four.flac"), "audio");
        com.lux032.musicautotagger.util.FileSystemUtils fs =
            new com.lux032.musicautotagger.util.FileSystemUtils(MusicConfig.getInstance());
        Map<String, Integer> checks = new ConcurrentHashMap<>();
        monitor.setAutoProcessingSkipPredicate(f -> {
            checks.merge(f.getParent(), 1, Integer::sum);
            File albumRoot = fs.getAlbumRootDirectory(f);
            assertTrue(Set.of(album.toFile().getAbsolutePath(), other.toFile().getAbsolutePath()).contains(albumRoot.getAbsolutePath()));
            return true;
        });
        java.io.PrintStream original = System.err;
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        try (java.io.PrintStream capture = new java.io.PrintStream(output, true, java.nio.charset.StandardCharsets.UTF_8)) {
            System.setErr(capture); monitor.start();
        } finally { System.setErr(original); }
        assertEquals(3, checks.size()); assertTrue(checks.values().stream().allMatch(n -> n == 1));
        assertEquals(0, monitor.getQueueSize());
        String summary = org.slf4j.helpers.MessageFormatter.arrayFormat(
            com.lux032.musicautotagger.util.I18nUtil.getMessage("monitor.scan.review.summary"),
            new Object[]{1, 0, 2, 4}).getMessage();
        assertTrue(output.toString(java.nio.charset.StandardCharsets.UTF_8).contains(summary), output.toString());
    }

    Object privateField(String name) throws Exception {
        Field field = FileMonitorService.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(monitor);
    }

    void awaitBlockedIn(String method) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            for (var entry : Thread.getAllStackTraces().entrySet()) {
                if (entry.getKey().getState() == Thread.State.BLOCKED
                    && Arrays.stream(entry.getValue()).anyMatch(frame ->
                        frame.getClassName().equals(FileMonitorService.class.getName())
                            && frame.getMethodName().equals(method))) return;
            }
            Thread.sleep(10);
        }
        fail("No consumer blocked in " + method);
    }

    @SuppressWarnings("unchecked") BlockingQueue<Object> retryQueue() throws Exception {
        return (BlockingQueue<Object>) privateField("failedFileQueue");
    }

    Object retryItem(File file, int count) throws Exception {
        Class<?> type = Class.forName(FileMonitorService.class.getName() + "$FailedFile");
        Constructor<?> constructor = type.getDeclaredConstructor(File.class, int.class);
        constructor.setAccessible(true);
        return constructor.newInstance(file, count);
    }

    @Test void pauseAfterMainPollPreservesOrder() throws Exception { assertPauseAfterPollOrder(false); }
    @Test void pauseAfterRetryPollPreservesOrder() throws Exception { assertPauseAfterPollOrder(true); }

    void assertPauseAfterPollOrder(boolean retry) throws Exception {
        List<String> calls = new CopyOnWriteArrayList<>();
        CountDownLatch first = new CountDownLatch(1), second = new CountDownLatch(1);
        monitor.setFileReadyCallbackWithResult(f -> {
            calls.add(f.getName());
            if (calls.size() == 1) first.countDown(); else second.countDown();
            return ProcessResult.SUCCESS;
        });
        monitor.start(); File a = file("a"), b = file("b");
        synchronized (privateField("processingLock")) {
            if (retry) {
                retryQueue().offer(retryItem(a, 0)); retryQueue().offer(retryItem(b, 0));
            } else monitor.requeueFiles(List.of(a, b));
            awaitBlockedIn(retry ? "processFailedFileQueue" : "processOne");
            monitor.pause();
        }
        assertTrue(first.await(5, TimeUnit.SECONDS));
        assertEquals(List.of("a.flac"), calls);
        assertEquals(1, retry ? retryQueue().size() : monitor.getQueueSize());
        assertFalse(second.await(250, TimeUnit.MILLISECONDS));
        // Prevent resume's existing rescan from duplicating these synthetic queue inputs.
        Files.delete(a.toPath()); Files.delete(b.toPath()); monitor.resume();
        assertTrue(second.await(6, TimeUnit.SECONDS));
        assertEquals(List.of("a.flac", "b.flac"), calls);
    }

    @Test void consumerFaultAfterRetryPollRetainsExhaustedItemAndCount() throws Exception {
        MusicConfig.getInstance().setFailedDirectory(root.resolve("failed").toString());
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        monitor.setFileReadyCallbackWithResult(f -> {
            calls.incrementAndGet(); entered.countDown();
            try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            throw new OutOfMemoryError("deterministic consumer fault");
        });
        monitor.start(); File fatal = file("fatal"), exhausted = file("exhausted");
        Object original = retryItem(exhausted, Integer.MAX_VALUE);
        monitor.requeueFiles(List.of(fatal));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        try {
            retryQueue().offer(original);
            awaitBlockedIn("processFailedFileQueue");
            assertEquals(0, retryQueue().size());
        } finally { release.countDown(); }
        awaitState("consumer", "FAULTED");
        awaitRetainedRetry(original, exhausted);
        // Longer than the normal retry interval: the fault gate must not keep re-offering.
        Thread.sleep(2200);
        assertEquals(1, retryQueue().size()); assertSame(original, retryQueue().peek());
        assertEquals(1, calls.get()); assertFalse(logger.isFileProcessed(exhausted));
        assertFalse(Files.exists(root.resolve("failed")));
    }

    void awaitRetainedRetry(Object original, File file) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (retryQueue().isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(1, retryQueue().size()); assertSame(original, retryQueue().peek());
        Method getFile = original.getClass().getDeclaredMethod("getFile"); getFile.setAccessible(true);
        Method getCount = original.getClass().getDeclaredMethod("getRetryCount"); getCount.setAccessible(true);
        assertEquals(file, getFile.invoke(original));
        assertEquals(Integer.MAX_VALUE, getCount.invoke(original));
    }

    @Test void stopAfterRetryPollRetainsExhaustedItem() throws Exception {
        MusicConfig.getInstance().setFailedDirectory(root.resolve("failed").toString());
        monitor.start(); File exhausted = file("exhausted");
        AtomicInteger calls = new AtomicInteger();
        monitor.setFileReadyCallbackWithResult(f -> { calls.incrementAndGet(); return ProcessResult.SUCCESS; });
        Object original = retryItem(exhausted, Integer.MAX_VALUE);
        Thread stopper;
        synchronized (privateField("processingLock")) {
            retryQueue().offer(original);
            awaitBlockedIn("processFailedFileQueue");
            stopper = new Thread(monitor::stop); stopper.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (monitor.isRunning() && System.nanoTime() < deadline) Thread.sleep(10);
            assertFalse(monitor.isRunning());
        }
        stopper.join(8000); assertFalse(stopper.isAlive());
        awaitRetainedRetry(original, exhausted);
        assertEquals(0, calls.get()); assertFalse(logger.isFileProcessed(exhausted));
        assertFalse(Files.exists(root.resolve("failed")));
    }

    @Test void fileEventAdmissionSkipsReviewBeforeStabilityWait() throws Exception {
        AtomicInteger calls = new AtomicInteger(), checks = new AtomicInteger();
        monitor.setAutoProcessingSkipPredicate(f -> { checks.incrementAndGet(); return true; });
        monitor.setFileReadyCallbackWithResult(f -> { calls.incrementAndGet(); return ProcessResult.SUCCESS; });
        monitor.start(); File pending = file("event-review");
        Method admission = FileMonitorService.class.getDeclaredMethod("addToQueue", Path.class, boolean.class);
        admission.setAccessible(true);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> admitted = executor.submit(() -> {
                try { admission.invoke(monitor, pending.toPath(), true); }
                catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
            });
            // Normal stabilization requires at least two seconds for this nonempty file.
            admitted.get(1500, TimeUnit.MILLISECONDS);
        } finally { executor.shutdownNow(); }
        assertEquals(1, checks.get()); assertEquals(0, calls.get());
        assertEquals(0, monitor.getQueueSize()); assertFalse(logger.isFileProcessed(pending));
    }

    @Test void folderStabilityDebounceWaitsUntilTrickleCopyFinishesEvenWithOldMtimes() throws Exception {
        MusicConfig cfg = MusicConfig.getInstance();
        int prevStability = cfg.getFolderStabilitySeconds();
        cfg.setFolderStabilitySeconds(2);
        try {
            monitor.stop();
            monitor = new FileMonitorService(cfg, logger);
            List<String> processedOrder = new CopyOnWriteArrayList<>();
            CountDownLatch allDone = new CountDownLatch(6);
            AtomicInteger processedDuringCopy = new AtomicInteger();
            java.util.concurrent.atomic.AtomicBoolean copyFinished = new java.util.concurrent.atomic.AtomicBoolean(false);
            monitor.setFileReadyCallbackWithResult(f -> {
                if (!copyFinished.get()) {
                    processedDuringCopy.incrementAndGet();
                }
                processedOrder.add(f.getName());
                allDone.countDown();
                return ProcessResult.SUCCESS;
            });
            monitor.start();

            // 模拟 cp -p / rsync -a 保留数年前 mtime 的分批拷入（每隔 600ms 拷入 2 首，持续 1.2s）
            java.nio.file.attribute.FileTime oldTime =
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(365));
            Path album = Files.createDirectories(root.resolve("TrickleAlbum"));
            for (int batch = 0; batch < 3; batch++) {
                int a = batch * 2 + 1;
                int b = batch * 2 + 2;
                Path fa = Files.writeString(album.resolve(String.format("%02d.flac", a)), "audio-" + a);
                Path fb = Files.writeString(album.resolve(String.format("%02d.flac", b)), "audio-" + b);
                Files.setLastModifiedTime(fa, oldTime);
                Files.setLastModifiedTime(fb, oldTime);
                if (batch < 2) {
                    Thread.sleep(600);
                }
            }
            // 在拷入结束瞬间检查：目录静默窗口（2s）未满，绝不应有任何曲目提前被处理
            assertEquals(0, processedDuringCopy.get(), "分批拷入中途不得提前抢跑处理前几首");
            copyFinished.set(true);

            // 静默 2s 后一次性按序入队（6 首 * 2s 间隔 + 2s 静默 ≈ 13s）
            assertTrue(allDone.await(20, TimeUnit.SECONDS), "目录静默稳定后全部 6 首应依次处理完成，实际: " + processedOrder);
            assertEquals(List.of("01.flac", "02.flac", "03.flac", "04.flac", "05.flac", "06.flac"), processedOrder);
        } finally {
            cfg.setFolderStabilitySeconds(prevStability);
        }
    }

    @Test void looseRootFileAndIdleStartupFolderAreNotDelayedByFolderStabilityWindow() throws Exception {
        MusicConfig cfg = MusicConfig.getInstance();
        int prevStability = cfg.getFolderStabilitySeconds();
        cfg.setFolderStabilitySeconds(15);
        try {
            monitor.stop();
            // 预先放一个 5 分钟前就已落盘的老专辑目录
            Path oldAlbum = Files.createDirectories(root.resolve("AlreadyIdleAlbum"));
            Path oldTrack = Files.writeString(oldAlbum.resolve("01.flac"), "old-audio");
            Files.setLastModifiedTime(oldTrack,
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(5)));

            monitor = new FileMonitorService(cfg, logger);
            CountDownLatch oldReady = new CountDownLatch(1);
            CountDownLatch looseReady = new CountDownLatch(1);
            monitor.setFileReadyCallbackWithResult(f -> {
                if ("01.flac".equals(f.getName())) oldReady.countDown();
                if ("single-loose.flac".equals(f.getName())) looseReady.countDown();
                return ProcessResult.SUCCESS;
            });
            monitor.start();

            // 已静默老目录在启动扫描时零等待直接入队（远小于 15s）
            assertTrue(oldReady.await(4, TimeUnit.SECONDS), "已静默老目录不应等待 15s 文件夹静默窗口");

            // 监控根部新落盘的单曲散文件也不受 15s 专辑目录静默窗口拖慢
            Files.writeString(root.resolve("single-loose.flac"), "loose-audio");
            assertTrue(looseReady.await(6, TimeUnit.SECONDS), "监控根部散落单曲不应受 15s 目录静默窗口拖慢");
        } finally {
            cfg.setFolderStabilitySeconds(prevStability);
        }
    }

    @Test void activeStabilityTrackingIsHonoredAcrossPauseAndResumeEvenWithOldMtimes() throws Exception {
        MusicConfig cfg = MusicConfig.getInstance();
        int prevStability = cfg.getFolderStabilitySeconds();
        cfg.setFolderStabilitySeconds(2);
        try {
            monitor.stop();
            monitor = new FileMonitorService(cfg, logger);
            monitor.setFolderStabilityTimingsForTesting(100L, 10_000L);
            CountDownLatch processed = new CountDownLatch(1);
            AtomicInteger earlyHits = new AtomicInteger();
            java.util.concurrent.atomic.AtomicBoolean resumed = new java.util.concurrent.atomic.AtomicBoolean(false);
            monitor.setFileReadyCallbackWithResult(f -> {
                if (!resumed.get()) {
                    earlyHits.incrementAndGet();
                }
                processed.countDown();
                return ProcessResult.SUCCESS;
            });
            monitor.start();

            Path album = Files.createDirectories(root.resolve("ResumeTrackedAlbum"));
            Path track = Files.writeString(album.resolve("01.flac"), "old-mtime-copy");
            Files.setLastModifiedTime(track,
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(365)));

            // 等待 watcher 登记 pendingStableFolders
            Map<?, ?> tracked = (Map<?, ?>) privateField("pendingStableFolders");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (tracked.isEmpty() && System.nanoTime() < deadline) Thread.sleep(20);
            assertFalse(tracked.isEmpty(), "新拷入目录应处于 pendingStableFolders 追踪态");

            // 暂停并立即恢复：resume() 的 scanExistingFiles 看到历史 mtime 时也不得绕过活跃静默窗口提前入队
            monitor.pause();
            monitor.resume();
            assertFalse(processed.await(600, TimeUnit.MILLISECONDS),
                "处于静默追踪中的目录在 resume 补扫时不得因旧 mtime 绕过静默窗口直接入队");
            assertEquals(0, earlyHits.get());
            resumed.set(true);

            assertTrue(processed.await(5, TimeUnit.SECONDS), "静默窗口结束后文件应被正常入队处理");
        } finally {
            cfg.setFolderStabilitySeconds(prevStability);
        }
    }

    @Test void stabilityTimeoutAdmitsOnlyStableFilesAndDefersActivelyGrowingFile() throws Exception {
        MusicConfig cfg = MusicConfig.getInstance();
        int prevStability = cfg.getFolderStabilitySeconds();
        cfg.setFolderStabilitySeconds(3);
        try {
            monitor.stop();
            monitor = new FileMonitorService(cfg, logger);
            monitor.setFolderStabilityTimingsForTesting(120L, 450L);
            List<String> processedNames = new CopyOnWriteArrayList<>();
            CountDownLatch stableReady = new CountDownLatch(1);
            CountDownLatch growingReady = new CountDownLatch(1);
            monitor.setFileReadyCallbackWithResult(f -> {
                processedNames.add(f.getName());
                if ("01-stable.flac".equals(f.getName())) stableReady.countDown();
                if ("02-growing.flac".equals(f.getName())) growingReady.countDown();
                return ProcessResult.SUCCESS;
            });
            monitor.start();

            Path album = Files.createDirectories(root.resolve("TimeoutGrowingAlbum"));
            Files.writeString(album.resolve("01-stable.flac"), "stable-content");
            Path growing = Files.writeString(album.resolve("02-growing.flac"), "chunk-0");

            // 持续增长 02-growing.flac 超过 maxWait（450ms）
            for (int i = 1; i <= 10; i++) {
                Thread.sleep(90);
                Files.writeString(growing, "chunk-" + i, java.nio.file.StandardOpenOption.APPEND);
            }
            // 超时已触发：稳定文件 01-stable.flac 应已放行，而仍在增长的 02-growing.flac 绝不得提前放行
            assertTrue(stableReady.await(2, TimeUnit.SECONDS), "超时策略应放行连续轮询稳定的 01-stable.flac");
            assertFalse(processedNames.contains("02-growing.flac"),
                "仍在持续写入增长的 02-growing.flac 在超时时绝不得作为半截文件提前放行，实际: " + processedNames);

            // 停止写入后，02-growing.flac 应在稳定窗口结束后放行，且 01-stable.flac 不得重复入队
            assertTrue(growingReady.await(8, TimeUnit.SECONDS), "停止写入后 02-growing.flac 应稳定入队");
            assertEquals(1, processedNames.stream().filter("01-stable.flac"::equals).count(),
                "已放行的稳定文件不得在后续稳定放行时重复入队");
        } finally {
            cfg.setFolderStabilitySeconds(prevStability);
        }
    }

    @Test void deletingTimedOutTempFileResumesFolderAdmissionAutomatically() throws Exception {
        MusicConfig cfg = MusicConfig.getInstance();
        int prevStability = cfg.getFolderStabilitySeconds();
        cfg.setFolderStabilitySeconds(1);
        try {
            monitor.stop();
            monitor = new FileMonitorService(cfg, logger);
            monitor.setFolderStabilityTimingsForTesting(100L, 350L);
            CountDownLatch ready = new CountDownLatch(1);
            monitor.setFileReadyCallbackWithResult(f -> {
                if ("01.flac".equals(f.getName())) ready.countDown();
                return ProcessResult.SUCCESS;
            });
            monitor.start();

            Path album = Files.createDirectories(root.resolve("TempDeferredAlbum"));
            Files.writeString(album.resolve("01.flac"), "audio-ready");
            Path partFile = Files.writeString(album.resolve("cover.jpg.part"), "downloading");

            // 等待超过 maxWait（350ms）：有 .part 临时文件时绝不放行，且追踪状态必须保留（不得静默移除）
            assertFalse(ready.await(700, TimeUnit.MILLISECONDS), "临时文件存在期间不得放行音频");
            Map<?, ?> tracked = (Map<?, ?>) privateField("pendingStableFolders");
            assertFalse(tracked.isEmpty(), "临时文件超时后应保留低频等待状态而非静默丢弃");

            // 删除 .part 文件（不再产生任何新的音频事件）：应自动唤醒并放行 01.flac
            Files.delete(partFile);
            assertTrue(ready.await(5, TimeUnit.SECONDS), "临时文件移除后无需新音频事件也应自动放行等待中的音频");
        } finally {
            cfg.setFolderStabilitySeconds(prevStability);
        }
    }
}
