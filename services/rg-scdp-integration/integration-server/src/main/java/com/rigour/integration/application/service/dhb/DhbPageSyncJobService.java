package com.rigour.integration.application.service.dhb;

import com.rigour.integration.api.v1.model.*;
import com.rigour.integration.application.port.out.DhbPageSyncJobStore;
import com.rigour.integration.application.port.out.CrmDhbDomainSyncClient;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** 持久化状态和唯一活动任务；关闭页面不会取消后台执行。 */
@Service
public class DhbPageSyncJobService {
    private static final Logger log = LoggerFactory.getLogger(DhbPageSyncJobService.class);
    private final DhbSyncOrchestrationService delegate;
    private final DhbPageSyncJobStore store;
    private final Clock clock;
    private final CrmDhbDomainSyncClient crm;
    private final ExecutorService workers =
            new ThreadPoolExecutor(
                    2,
                    2,
                    0L,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(32),
                    r -> new Thread(r, "dhb-page-sync"),
                    new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService heartbeat =
            Executors.newSingleThreadScheduledExecutor(
                    r -> {
                        var t = new Thread(r, "dhb-page-heartbeat");
                        t.setDaemon(true);
                        return t;
                    });
    private final Set<Key> owned = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<Key, Completion> pendingCompletions = new ConcurrentHashMap<>();
    private volatile boolean stopping;

    public DhbPageSyncJobService(
            DhbSyncOrchestrationService delegate, DhbPageSyncJobStore store, Clock clock,
            CrmDhbDomainSyncClient crm) {
        this.delegate = delegate;
        this.store = store;
        this.clock = clock;
        this.crm = crm;
        heartbeat.scheduleWithFixedDelay(this::beat, 15, 15, TimeUnit.SECONDS);
    }

    public DhbPageSyncJob start(CallerIdentity caller, UUID requestId, DhbPageSyncCommand command) {
        DhbSyncOrchestrationService.requireManualCaller(caller);
        if (requestId == null
                || command == null
                || (!Boolean.TRUE.equals(command.incremental())
                        && command.scope() != DhbPageSyncCommand.Scope.SHIPMENT)
                || !Set.of(
                                DhbPageSyncCommand.Scope.CUSTOMER,
                                DhbPageSyncCommand.Scope.ORDER_SALES_PACKAGE,
                                DhbPageSyncCommand.Scope.VOUCHER_BACKFILL,
                                DhbPageSyncCommand.Scope.SHIPMENT)
                        .contains(command.scope()))
            throw new IllegalArgumentException("请选择支持后台同步的业务对象");
        delegate.validatePageTarget(caller, command);
        return submit(caller, requestId, command, false);
    }

    public DhbPageSyncJob startScheduled(UUID tenant, UUID requestId, UUID connector) {
        delegate.validateBusinessChain(tenant, connector);
        return submit(
                DhbSyncOrchestrationService.serviceCaller(tenant),
                requestId,
                new DhbPageSyncCommand(
                        DhbPageSyncCommand.Scope.BUSINESS_CHAIN, connector, null, null, null, true),
                true);
    }

    private DhbPageSyncJob submit(
            CallerIdentity caller, UUID requestId, DhbPageSyncCommand command, boolean scheduled) {
        var job = store.reserve(caller.tenantId(), requestId, command, clock.instant());
        if (!job.jobId().equals(requestId)
                || !store.claim(caller.tenantId(), requestId, clock.instant()))
            return observed(caller.tenantId(), job);
        var key = new Key(caller.tenantId(), requestId);
        owned.add(key);
        try {
            workers.execute(
                    () -> {
                        try {
                            var result =
                                    scheduled
                                            ? delegate.runScheduledChain(
                                                    caller.tenantId(),
                                                    command.connectorId(),
                                                    stage ->
                                                            store.progress(
                                                                    key.tenant(),
                                                                    key.id(),
                                                                    stage,
                                                                    clock.instant()))
                                            : delegate.runPage(
                                                    caller,
                                                    command,
                                                    stage ->
                                                            store.progress(
                                                                    key.tenant(),
                                                                    key.id(),
                                                                    stage,
                                                                    clock.instant()),
                                                    true);
                            complete(key, new Completion(
                                    "FAILED".equals(result.status()) ? "FAILED" : "SUCCEEDED",
                                    "SUCCEEDED".equals(result.status())
                                            ? "同步结束，请查看各项结果"
                                            : "扫描结束，仍有失败或待核对项，请查看各项结果；不代表全部更新成功",
                                    result, clock.instant(), null));
                        } catch (RuntimeException error) {
                            log.error(
                                    "订货宝后台同步结束异常 jobId={} type={}",
                                    key.id(),
                                    error.getClass().getSimpleName(),
                                    error);
                            // 跨服务响应丢失可能仍在执行，不能标记成可立即重试的失败。
                            boolean uncertain =
                                    error
                                            instanceof
                                            com.rigour.integration.application.port.out
                                                    .CrmDhbDomainSyncClient.OutcomeUnknown;
                            UUID dependency = error instanceof CrmDhbDomainSyncClient.OutcomeUnknown lost
                                    ? lost.jobId() : null;
                            complete(key, new Completion(
                                    uncertain ? "UNKNOWN" : "FAILED",
                                    uncertain ? "跨服务状态暂不可确认，请核对后台任务，勿重复提交" : "后台执行失败，请查看同步批次问题后重试",
                                    null, clock.instant(), dependency));
                        } finally {
                            owned.remove(key);
                        }
                    });
        } catch (RejectedExecutionException full) {
            owned.remove(key);
            complete(key, new Completion("FAILED", "后台任务队列已满，本次未执行", null, clock.instant(), null));
        }
        return observed(caller.tenantId(), store.find(caller.tenantId(), requestId).orElseThrow());
    }

    public DhbPageSyncJob get(CallerIdentity caller, UUID jobId) {
        DhbSyncOrchestrationService.requireManualCaller(caller);
        return observed(
                caller.tenantId(),
                store.find(caller.tenantId(), jobId)
                        .orElseThrow(
                                () ->
                                        new BusinessException(
                                                ErrorCode.NOT_FOUND, "同步任务不存在", List.of())));
    }

    public DhbPageSyncJob latest(CallerIdentity caller, UUID connector, String scope) {
        DhbSyncOrchestrationService.requireManualCaller(caller);
        return store.latest(caller.tenantId(), connector, scope)
                .map(j -> observed(caller.tenantId(), j))
                .orElse(null);
    }

    public DhbPageSyncJob reconcile(UUID tenant, DhbPageSyncJob job) {
        if (owned.contains(new Key(tenant, job.jobId()))) return job;
        Key key = new Key(tenant, job.jobId());
        if (pendingCompletions.containsKey(key)) {
            persistCompletion(key);
            return store.find(tenant, job.jobId()).orElse(job);
        }
        if (Set.of("QUEUED", "RUNNING").contains(job.status())) {
            if (!job.heartbeatAt().isBefore(clock.instant().minusSeconds(900))) return job;
            try {
                var caller = DhbSyncOrchestrationService.serviceCaller(tenant);
                // 心跳失联不能证明远程执行结束；核对整个未结束窗口，任何在途依赖都保留占位。
                Instant end = clock.instant();
                for (Instant from = job.startedAt(); from.isBefore(end); ) {
                    Instant to = from.plus(Duration.ofDays(1));
                    if (to.isAfter(end)) to = end;
                    var remote = crm.customerJobs(caller, job.connectorId(), from, to);
                    // CRM 至多返回两条；命中上限时无法证明没有遗漏在途任务。
                    if (remote == null || remote.size() >= 2 || remote.stream().anyMatch(j ->
                            !job.connectorId().equals(j.connectorId())
                                    || !Set.of("SUCCEEDED", "FAILED").contains(j.status()))) return job;
                    from = to;
                }
                if (job.dependencyJobId() != null) {
                    var dependency = crm.customerJob(caller, job.dependencyJobId());
                    if (dependency == null || !job.connectorId().equals(dependency.connectorId())
                            || !Set.of("SUCCEEDED", "FAILED").contains(dependency.status())) return job;
                }
                if (store.finishAbandoned(tenant, job, clock.instant()))
                    return store.find(tenant, job.jobId()).orElse(job);
            } catch (RuntimeException unavailable) {
                log.warn("中断任务依赖暂未核实，保留原任务 jobId={}", job.jobId());
            }
            return job;
        }
        if (!"UNKNOWN".equals(job.status())) return job;
        try {
            var caller = DhbSyncOrchestrationService.serviceCaller(tenant);
            var dependency = job.dependencyJobId();
            var remote = dependency == null ? null : crm.customerJob(caller, dependency);
            if (remote == null) {
                // 兼容未记录依赖编号的旧任务：仅采用原执行窗口内唯一的同连接器客户任务。
                // 不凭“最新一条”猜测；多条或超长窗口继续保留待核实。
                if (job.finishedAt() == null || Duration.between(job.startedAt(), job.finishedAt())
                        .compareTo(Duration.ofDays(1)) > 0) return job;
                var candidates = crm.customerJobs(caller, job.connectorId(), job.startedAt(), job.finishedAt());
                if (candidates.isEmpty()
                        && job.finishedAt().isBefore(clock.instant().minus(Duration.ofMinutes(15)))) {
                    return finishReconciled(tenant, job, "CRM 已核实原提交窗口无对应任务，按原计划继续同步");
                }
                if (dependency != null || candidates.size() != 1) return job;
                remote = candidates.getFirst();
            }
            if (remote == null || !job.connectorId().equals(remote.connectorId())) return job;
            store.dependency(tenant, job.jobId(), remote.jobId());
            if (!Set.of("SUCCEEDED", "FAILED").contains(remote.status())) return job;
            // 客户阶段结束不等于整条业务链成功；余下对象由下一次原计划按游标续处理。
            return finishReconciled(tenant, job, "上次客户同步已结束，后续资料将按原计划继续同步");
        } catch (RuntimeException unavailable) {
            log.warn("原客户同步任务暂未核实，保留原任务 jobId={}", job.jobId());
            return job;
        }
    }

    private DhbPageSyncJob finishReconciled(UUID tenant, DhbPageSyncJob job, String stage) {
        store.finish(tenant, job.jobId(), "FAILED", stage, null, clock.instant());
        return store.find(tenant, job.jobId()).orElse(job);
    }

    private DhbPageSyncJob observed(UUID tenant, DhbPageSyncJob job) {
        if (Set.of("QUEUED", "RUNNING").contains(job.status())
                && job.heartbeatAt().isBefore(clock.instant().minusSeconds(90))) {
            // 只改变展示，不抢占旧任务、不解锁。恢复心跳或最终回执后会显示真实结果。
            return new DhbPageSyncJob(
                    job.jobId(),
                    job.connectorId(),
                    job.scope(),
                    "UNKNOWN",
                    "后台心跳中断，执行结果待核实；请勿重复提交",
                    job.startedAt(),
                    job.heartbeatAt(),
                    null,
                    job.result());
        }
        return job;
    }

    // 结束回执落库失败不能将成功任务改成失败，也不能重执行业务。复用原时间和依赖编号。
    private void complete(Key key, Completion completion) {
        pendingCompletions.put(key, completion);
        persistCompletion(key);
    }

    private void persistCompletion(Key key) {
        pendingCompletions.computeIfPresent(key, (k, completion) -> {
            try {
                if (completion.dependency() != null)
                    store.dependency(k.tenant(), k.id(), completion.dependency());
                store.finish(k.tenant(), k.id(), completion.status(), completion.stage(),
                        completion.result(), completion.finishedAt());
                return null;
            } catch (RuntimeException error) {
                log.warn("同步结束回执暂未落库，将重试 jobId={} status={} type={}",
                        k.id(), completion.status(), error.getClass().getSimpleName());
                return completion;
            }
        });
    }

    private record Completion(String status, String stage, DhbSyncOrchestrationResult result,
            Instant finishedAt, UUID dependency) {}

    private void beat() {
        pendingCompletions.keySet().forEach(this::persistCompletion);
        for (var key : owned)
            try {
                store.heartbeat(key.tenant(), key.id(), clock.instant());
            } catch (RuntimeException e) {
                log.warn("同步任务心跳更新失败 jobId={}", key.id());
            }
    }

    @PreDestroy
    public void close() {
        stopping = true;
        workers.shutdown();
        try {
            if (!workers.awaitTermination(20, TimeUnit.SECONDS)) {
                workers.shutdownNow();
                workers.awaitTermination(5, TimeUnit.SECONDS);
            }
            // 超时仍在途的任务保留占位；重启后由心跳、租约及远程依赖联合核实。
        } catch (InterruptedException interrupted) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            heartbeat.shutdown();
            pendingCompletions.keySet().forEach(this::persistCompletion);
        }
    }

    public boolean isStopping() { return stopping; }

    private record Key(UUID tenant, UUID id) {}
}
