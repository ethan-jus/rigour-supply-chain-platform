package com.rigour.shared.context;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.export.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

class ExportJobsTest {
    @TempDir Path directory;
    final UUID user = UUID.randomUUID(), tenant = UUID.randomUUID();
    final ExportCapacity capacity = mock(ExportCapacity.class);
    ExportJobs jobs;

    void as(UUID tenant, UUID user) {
        AuthorizationContext.set(
                new CallerIdentity(
                        "TENANT",
                        user,
                        tenant,
                        user,
                        null,
                        UUID.randomUUID(),
                        1,
                        1,
                        1,
                        Set.of(),
                        Set.of()));
        TenantContext.setTenantId(tenant.toString());
    }

    @BeforeEach
    void setup() {
        as(tenant, user);
        when(capacity.tryAcquire(anyString(), anyBoolean()))
                .thenReturn(mock(ExportCapacity.Lease.class));
        jobs = new ExportJobs(capacity, directory, () -> true);
    }

    @AfterEach
    void close() {
        jobs.close();
        AuthorizationContext.clear();
        TenantContext.clear();
    }

    ExportJobs.Status await(UUID id, String state) throws Exception {
        for (int i = 0; i < 500; i++) {
            var job = jobs.list().stream().filter(t -> t.id().equals(id)).findFirst().orElseThrow();
            if (state.equals(job.state())) return job;
            Thread.sleep(10);
        }
        throw new AssertionError(jobs.list());
    }

    @Test
    void temporaryPoolPressurePausesWorkerButDoesNotLoseRows() throws Exception {
        jobs.close();
        var stalls = new AtomicInteger();
        jobs =
                new ExportJobs(
                        capacity,
                        directory,
                        () -> true,
                        () -> true,
                        () -> stalls.getAndDecrement() <= 0);
        var job =
                jobs.submit(
                        "a",
                        "q",
                        false,
                        () -> true,
                        (p, out) -> {
                            out.write(1);
                            stalls.set(2);
                            p.update(1, 1);
                        });
        assertEquals(1, await(job.id(), "READY").bytes());
        assertTrue(stalls.get() < 0);
    }

    @Test
    void persistentPoolPressureFailsClosedAndRejectsNewWork() throws Exception {
        jobs.close();
        var busy = new java.util.concurrent.atomic.AtomicBoolean();
        jobs = new ExportJobs(capacity, directory, () -> true, () -> true, () -> !busy.get());
        var job =
                jobs.submit(
                        "a",
                        "q",
                        false,
                        () -> true,
                        (p, out) -> {
                            busy.set(true);
                            p.update(1, 1);
                        });
        assertTrue(await(job.id(), "FAILED").message().contains("负载"));
        assertThrows(
                RequestValidationException.class,
                () -> jobs.submit("b", "q", false, () -> true, (p, out) -> fail()));
    }

    @Test
    void ownerScopeAndReauthorization() throws Exception {
        var policy = new AtomicInteger(1);
        var job =
                jobs.submit(
                        "a",
                        "q",
                        false,
                        policy::get,
                        (progress, out) -> {
                            assertEquals(user, AuthorizationContext.requireCurrent().userId());
                            assertEquals(tenant.toString(), TenantContext.getTenantId());
                            out.write(1);
                            progress.update(1, 1);
                        });
        assertEquals(1, await(job.id(), "READY").bytes());
        var buf = new ByteArrayOutputStream();
        jobs.download(job.id(), (name, n) -> buf);
        assertArrayEquals(new byte[] {1}, buf.toByteArray());
        as(UUID.randomUUID(), user);
        assertTrue(jobs.list().isEmpty());
        assertThrows(
                RequestValidationException.class, () -> jobs.download(job.id(), (name, n) -> buf));
        as(tenant, UUID.randomUUID());
        assertThrows(RequestValidationException.class, () -> jobs.cancel(job.id()));
        as(tenant, user);
        policy.incrementAndGet();
        assertThrows(
                AuthorizationDeniedException.class,
                () -> jobs.download(job.id(), (name, n) -> buf));
    }

    @Test
    void duplicatesQueueLimitAndCancellation() throws Exception {
        var gate = new CountDownLatch(1);
        ExportJobs.Writer work =
                (p, s) -> {
                    gate.await(10, TimeUnit.SECONDS);
                    p.check();
                    s.write(2);
                };
        var job = jobs.submit("a", "1", false, () -> true, work);
        await(job.id(), "RUNNING");
        assertEquals(job.id(), jobs.submit("a", "1", false, () -> true, work).id());
        var queued = jobs.submit("a", "2", false, () -> true, work);
        assertThrows(
                RequestValidationException.class,
                () -> jobs.submit("a", "3", false, () -> true, work));
        assertEquals("CANCELLED", jobs.cancel(queued.id()).state());
        jobs.cancel(job.id());
        gate.countDown();
        await(job.id(), "CANCELLED");
        assertThrows(
                RequestValidationException.class, () -> jobs.download(job.id(), (n, b) -> null));
    }

    @Test
    void incompleteOverLimitAndUnavailableCoordinatorFailClosed() throws Exception {
        for (int total : new int[] {2, 50001}) {
            var job =
                    jobs.submit(
                            "x",
                            total,
                            false,
                            () -> true,
                            (p, out) -> {
                                out.write(1);
                                p.update(1, total);
                            });
            await(job.id(), "FAILED");
        }
        when(capacity.tryAcquire(anyString(), anyBoolean())).thenThrow(new IllegalStateException());
        var job = jobs.submit("x", 3, false, () -> true, (p, out) -> fail("no capacity"));
        await(job.id(), "FAILED");
    }

    @Test
    void saturatedQueueRejectsInsteadOfRunningOnRequestThread() throws Exception {
        var gate = new CountDownLatch(1);
        ExportJobs.Writer work =
                (p, s) -> {
                    gate.await(10, TimeUnit.SECONDS);
                    p.check();
                    s.write(1);
                };
        var job = jobs.submit("a", "first", false, () -> true, work);
        await(job.id(), "RUNNING");
        try {
            for (int i = 0; i < 10; i++) {
                as(tenant, UUID.randomUUID());
                assertEquals("QUEUED", jobs.submit("a", i, false, () -> true, work).state());
            }
            as(tenant, UUID.randomUUID());
            assertThrows(
                    RequestValidationException.class,
                    () -> jobs.submit("a", "extra", false, () -> true, work));
            assertTrue(jobs.list().isEmpty());
        } finally {
            gate.countDown();
        }
    }
}
