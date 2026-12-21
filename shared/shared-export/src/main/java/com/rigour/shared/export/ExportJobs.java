package com.rigour.shared.export;

import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;

import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** Domain-local jobs. Only finished private files are downloadable. No bearer tokens are stored. */
public final class ExportJobs implements AutoCloseable {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(ExportJobs.class);
    private static final long MIB = 1024L * 1024;
    public static final int MAX_ROWS = 50_000;
    private static final int QUEUE = 10;
    private static final Duration TTL = Duration.ofHours(24);
    private final ThreadPoolExecutor pool =
            new ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(QUEUE),
                    Thread.ofPlatform()
                            .daemon()
                            .priority(Thread.MIN_PRIORITY)
                            .name("export-worker-", 0)
                            .factory(),
                    new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService janitor =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("export-cleanup").factory());
    private final Map<UUID, Job> jobs = new ConcurrentHashMap<>();
    private final ExportCapacity capacity;
    private final Semaphore submitting = new Semaphore(2);
    private final Semaphore downloads = new Semaphore(2);
    private final Path directory;
    private final BooleanSupplier enabled, imagesEnabled, databaseAvailable;

    public ExportJobs(ExportCapacity capacity, Path directory, BooleanSupplier enabled) {
        this(capacity, directory, enabled, () -> true, () -> true);
    }

    public ExportJobs(
            ExportCapacity capacity,
            Path directory,
            BooleanSupplier enabled,
            BooleanSupplier imagesEnabled,
            BooleanSupplier databaseAvailable) {
        this.databaseAvailable = databaseAvailable;
        this.imagesEnabled = imagesEnabled;
        this.capacity = capacity;
        this.directory = directory;
        this.enabled = enabled;
        janitor.scheduleWithFixedDelay(this::clean, 1, 5, TimeUnit.MINUTES);
    }

    public record Status(
            UUID id,
            String name,
            String state,
            long done,
            long total,
            long bytes,
            Instant created,
            Instant expires,
            String message) {}

    @FunctionalInterface
    public interface Writer {
        void write(Progress progress, OutputStream out) throws Exception;
    }

    public interface Progress {
        void update(long done, long total);

        void check();

        default void warning(String message) {}
    }

    private static String owner() {
        var actor = AuthorizationContext.requireCurrent();
        if (!"TENANT".equals(actor.principalScope()))
            throw new AuthorizationDeniedException("export");
        return actor.tenantId() + ":" + actor.userId();
    }

    private final class Job implements Progress {
        final UUID id = UUID.randomUUID();
        final String user = owner();
        final String name;
        final Instant created = Instant.now();
        final Supplier<?> policy;
        final Object stamp;
        volatile Object query;
        volatile String state = "QUEUED", message = "";
        volatile long done, total, bytes;
        volatile Instant expires = created.plus(TTL);
        volatile boolean cancelled;
        volatile Runnable pending;
        volatile Path path;
        long deadline, nextCheck;
        int remainingPauses = 40;
        boolean images;

        Job(String name, Object query, Supplier<?> policy, Object stamp) {
            this.name = name;
            this.query = query;
            this.policy = policy;
            this.stamp = stamp;
        }

        Status status() {
            return new Status(id, name, state, done, total, bytes, created, expires, message);
        }

        boolean active() {
            return state.equals("QUEUED") || state.equals("RUNNING");
        }

        void authorize() {
            if (!user.equals(owner()) || !stamp.equals(policy.get()))
                throw new AuthorizationDeniedException("export-scope-changed");
        }

        @Override
        public void check() {
            if (cancelled || Thread.currentThread().isInterrupted())
                throw new CancellationException();
            if (System.nanoTime() - nextCheck >= 0) {
                nextCheck = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                awaitResources();
            }
            if (System.nanoTime() - deadline > 0)
                throw new RequestValidationException("导出超时，请缩小范围");
        }

        // Never wait on a servlet thread. Bound both individual stalls and total time
        // spent yielding inside an order snapshot transaction.
        void awaitResources() {
            for (int attempt = 0; ; attempt++) {
                if (cancelled || Thread.currentThread().isInterrupted())
                    throw new CancellationException();
                if (System.nanoTime() - deadline > 0)
                    throw new RequestValidationException("导出超时，请缩小范围");
                if (images && !imagesEnabled.getAsBoolean())
                    throw new RequestValidationException("含图导出暂时停用，请使用标准明细");
                String reason = pressure();
                if (reason == null) return;
                if (attempt == 0) LOG.info("export_paused id={} reason={}", id, reason);
                if (attempt >= 15 || remainingPauses == 0) {
                    LOG.warn("export_overloaded id={} reason={}", id, reason);
                    throw new RequestValidationException("当前负载较高，请稍后重试");
                }
                remainingPauses--;
                try {
                    Thread.sleep(200);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException();
                }
            }
        }

        @Override
        public void warning(String text) {
            message = text;
        }

        @Override
        public void update(long n, long count) {
            check();
            if (count > MAX_ROWS || count < 0)
                throw new RequestValidationException("每次最多导出 5 万行，请缩小范围");
            if (n < done || n > count || (total > 0 && count != total))
                throw new RequestValidationException("任务行数不一致，请重新导出");
            done = n;
            total = count;
            awaitResources();
        }

        synchronized void finish(String result, String reason) {
            message = reason;
            query = null;
            pending = null;
            expires = Instant.now().plus(TTL);
            state = cancelled ? "CANCELLED" : result;
            if (!state.equals("READY")) removeFile(path);
            LOG.info(
                    "export_finished id={} owner={} name={} state={} rows={} bytes={}",
                    id,
                    user,
                    name,
                    state,
                    done,
                    bytes);
        }
    }

    public Status submit(
            String name, Object query, boolean images, Supplier<?> policy, Writer writer) {
        if (!submitting.tryAcquire()) throw new RequestValidationException("提交导出的用户较多，请稍后重试");
        try {
            return enqueue(name, query, images, policy, writer);
        } finally {
            submitting.release();
        }
    }

    private Status enqueue(
            String name, Object query, boolean images, Supplier<?> policy, Writer writer) {
        checkResources();
        if (images && !imagesEnabled.getAsBoolean())
            throw new RequestValidationException("含图导出暂时停用，请使用标准明细");
        String user = owner();
        Object stamp = Objects.requireNonNull(policy.get());
        synchronized (this) {
            int waiting = 0, recent = 0;
            for (Job job : jobs.values()) {
                if (!job.user.equals(user)) continue;
                if (job.active()) {
                    if (job.name.equals(name) && stamp.equals(job.stamp) && query.equals(job.query))
                        return job.status();
                    waiting++;
                }
                recent++;
            }
            if (waiting >= 2) throw new RequestValidationException("已有两个导出任务，请先等待或取消");
            if (recent >= 50 || jobs.size() >= 500)
                throw new RequestValidationException("导出次数已达上限，请稍后再试");
            Job job = new Job(name, query, policy, stamp);
            job.pending = AuthorizationContext.capture(() -> run(job, images, writer));
            jobs.put(job.id, job);
            try {
                pool.execute(job.pending);
            } catch (RejectedExecutionException e) {
                jobs.remove(job.id);
                throw new RequestValidationException("导出队列已满，请稍后重试");
            }
            LOG.info(
                    "export_created id={} owner={} name={} request={}",
                    job.id,
                    user,
                    name,
                    RequestContext.getRequestId());
            return job.status();
        }
    }

    private String pressure() {
        if (!enabled.getAsBoolean()) throw new RequestValidationException("导出暂时停用，请稍后重试");
        Runtime rt = Runtime.getRuntime();
        if (rt.totalMemory() - rt.freeMemory() > rt.maxMemory() * 0.90) return "heap";
        return databaseAvailable.getAsBoolean() ? null : "database_pool";
    }

    private void checkResources() {
        if (pressure() != null) throw new RequestValidationException("当前负载较高，请稍后重试");
    }

    private void run(Job job, boolean images, Writer writer) {
        job.images = images;
        job.nextCheck = System.nanoTime();
        job.deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(30);
        try {
            job.check();
            Files.createDirectories(directory);
            if (Files.getFileStore(directory).getUsableSpace() < 1024 * MIB
                    || jobs.values().stream()
                                            .filter(x -> x.state.equals("READY"))
                                            .mapToLong(x -> x.bytes)
                                            .sum()
                                    + (images ? 180 : 50) * MIB
                            > 2 * 1024 * MIB)
                throw new RequestValidationException("导出存储空间不足，请稍后再试");
            job.awaitResources();
            ExportCapacity.Lease lease = null;
            for (int i = 0; i < 120 && lease == null; i++) {
                job.check();
                lease = capacity.tryAcquire(job.user, images);
                if (lease == null) Thread.sleep(1000);
            }
            if (lease == null) throw new RequestValidationException("导出服务繁忙，请稍后重试");
            try (var held = lease) {
                job.check();
                job.state = "RUNNING";
                job.authorize();
                Path folder =
                        directory
                                .resolve(AuthorizationContext.getUserId())
                                .resolve(
                                        AuthorizationContext.requireCurrent()
                                                .tenantId()
                                                .toString());
                Files.createDirectories(folder);
                job.path = Files.createTempFile(folder, "job-", ".part");
                long limit = (images ? 180 : 50) * MIB;
                try (var file = new BufferedOutputStream(Files.newOutputStream(job.path), 65536)) {
                    OutputStream bounded =
                            new OutputStream() {
                                private void count(int n) {
                                    job.check();
                                    if (job.bytes + n > limit)
                                        throw new RequestValidationException("导出文件过大，请缩小范围");
                                    job.bytes += n;
                                }

                                public void write(int n) throws IOException {
                                    count(1);
                                    file.write(n);
                                }

                                public void write(byte[] b, int off, int len) throws IOException {
                                    count(len);
                                    file.write(b, off, len);
                                }

                                public void flush() throws IOException {
                                    file.flush();
                                }
                            };
                    writer.write(job, bounded);
                }
                job.check();
                if (job.done != job.total || job.bytes == 0)
                    throw new RequestValidationException("数据不完整，请重新导出");
                job.authorize();
                job.finish("READY", job.message);
            }
        } catch (CancellationException | InterruptedException e) {
            job.finish("CANCELLED", "");
        } catch (RequestValidationException e) {
            job.finish("FAILED", e.getMessage());
        } catch (AuthorizationDeniedException | AuthorizationStateChangedException e) {
            job.finish("FAILED", "权限已变化，请重新导出");
        } catch (Exception e) {
            LOG.warn("export_failed id={} type={}", job.id, e.getClass().getName());
            job.finish("FAILED", "导出失败，请稍后重试或缩小范围");
        } finally {
            if (job.active()) job.finish("FAILED", "生成已中断，请重新导出");
        }
    }

    public List<Status> list() {
        var user = owner();
        return jobs.values().stream()
                .filter(t -> user.equals(t.user) && Instant.now().isBefore(t.expires))
                .map(Job::status)
                .sorted(Comparator.comparing(Status::created).reversed())
                .toList();
    }

    private Job find(UUID id) {
        Job j = jobs.get(id);
        if (j == null || !owner().equals(j.user) || !Instant.now().isBefore(j.expires))
            throw new RequestValidationException("任务已过期或不存在");
        return j;
    }

    public Status cancel(UUID id) {
        var j = find(id);
        synchronized (j) {
            if (j.active()) {
                j.cancelled = true;
                if (j.pending != null && pool.remove(j.pending)) j.finish("CANCELLED", "");
            }
            return j.status();
        }
    }

    public interface Destination {
        OutputStream open(String name, long bytes) throws IOException;
    }

    public void download(UUID id, Destination destination) throws IOException {
        var job = find(id);
        if (!job.state.equals("READY")) throw new RequestValidationException("文件尚未生成");
        if (!downloads.tryAcquire()) throw new RequestValidationException("下载繁忙，请稍后重试");
        try {
            job.authorize();
            try (var in = Files.newInputStream(job.path)) {
                var response = destination.open(job.name, job.bytes);
                byte[] buffer = new byte[64 * 1024];
                long started = System.nanoTime(), sent = 0;
                for (int n; (n = in.read(buffer)) != -1; ) {
                    response.write(buffer, 0, n);
                    sent += n;
                    // Limit each response to 8 MiB/s, including fast LAN clients.
                    long wait =
                            TimeUnit.SECONDS.toNanos(sent) / (8 * MIB)
                                    - (System.nanoTime() - started);
                    if (wait > 0) java.util.concurrent.locks.LockSupport.parkNanos(wait);
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                }
                if (sent != job.bytes) throw new EOFException("导出文件不完整");
            }
            LOG.info(
                    "export_downloaded id={} owner={} rows={} bytes={}",
                    id,
                    job.user,
                    job.done,
                    job.bytes);
        } finally {
            downloads.release();
        }
    }

    private void removeFile(Path path) {
        if (path != null)
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                LOG.warn("export_cleanup_failed");
            }
    }

    private void clean() {
        Instant now = Instant.now();
        for (var j : jobs.values())
            if (!j.active() && !now.isBefore(j.expires) && jobs.remove(j.id, j)) removeFile(j.path);
        // Remove abandoned files after a crash, including those from an earlier process.
        if (Files.isDirectory(directory))
            try (var paths =
                    Files.find(
                            directory,
                            3,
                            (p, a) ->
                                    a.isRegularFile()
                                            && p.getFileName().toString().startsWith("job-")
                                            && p.toString().endsWith(".part")
                                            && a.lastModifiedTime()
                                                    .toInstant()
                                                    .plus(TTL)
                                                    .plusSeconds(1800)
                                                    .isBefore(now))) {
                paths.forEach(this::removeFile);
            } catch (IOException | UncheckedIOException e) {
                LOG.warn("export_cleanup_failed");
            }
    }

    @Override
    public void close() {
        janitor.shutdownNow();
        jobs.values().forEach(j -> j.cancelled = true);
        pool.shutdownNow();
        jobs.values().forEach(j -> removeFile(j.path));
    }
}
