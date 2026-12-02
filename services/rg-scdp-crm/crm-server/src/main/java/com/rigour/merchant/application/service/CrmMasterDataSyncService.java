package com.rigour.merchant.application.service;

import com.rigour.integration.api.v1.model.DhbApiModels.SyncTargetView;
import com.rigour.integration.client.ConnectorSyncLeaseClient;
import com.rigour.integration.client.ConnectorSyncLeaseClient.LeaseGuard;
import com.rigour.integration.client.ExternalObjectMappingClient;
import com.rigour.merchant.api.v1.model.SyncCommand;
import com.rigour.merchant.api.v1.model.SyncObjectResult;
import com.rigour.merchant.api.v1.model.SyncResult;
import com.rigour.merchant.application.port.out.CrmMasterDataStore;
import com.rigour.merchant.application.port.out.CrmMasterDataStore.ImportResult;
import com.rigour.merchant.application.port.out.CrmMasterDataStore.RunStatistics;
import com.rigour.merchant.application.port.out.DhbCrmMasterDataClient;
import com.rigour.merchant.application.port.out.DhbCrmMasterDataClient.Collected;
import com.rigour.merchant.application.port.out.DhbCrmMasterDataClient.SourceRecord;
import com.rigour.merchant.application.port.out.DhbCrmSyncTargetDiscoveryClient;
import com.rigour.merchant.application.port.out.HrEmployeeDirectoryClient;
import com.rigour.merchant.application.port.out.HrEmployeeDirectoryClient.ResolvedEmployee;
import com.rigour.merchant.domain.model.CrmMasterDataObjectType;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.core.sync.SyncConflictClassifier;
import com.rigour.settings.client.BusinessDictionaryBatchClient.Audit;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** CRM 手动和定时同步的统一编排用例。 */
@Service
public final class CrmMasterDataSyncService {
    private static final int IMPORT_BATCH_SIZE = 200;
    private static final int MAPPING_BATCH_SIZE = 200;
    static final String CONNECTOR_LEASE_CONFLICT = "CONNECTOR_LEASE_CONFLICT";
    static final String OBJECT_SYNC_ALREADY_RUNNING = "OBJECT_SYNC_ALREADY_RUNNING";
    static final String MULTIPLE_ACTIVE_CONNECTORS = "MULTIPLE_ACTIVE_CONNECTORS";
    static final String MULTIPLE_ACTIVE_SYNC_TASKS = "MULTIPLE_ACTIVE_SYNC_TASKS";
    private static final Logger log = LoggerFactory.getLogger(CrmMasterDataSyncService.class);
    public static final String DEFAULT_CITY_MANAGER = "_defaultCityManager";
    public static final String EMPLOYEE_BY_SOURCE_ID = "_employeeBySourceId";
    private static final UUID SERVICE_ID = UUID.nameUUIDFromBytes(
            "service:rigour-merchant-crm-service".getBytes(StandardCharsets.UTF_8));
    private static final Set<String> DISCOVERY_PERMISSIONS = Set.of("integration:dhb:sync-discovery");
    private static final Set<String> DATA_PERMISSIONS = Set.of("integration:dhb:read", "hr:employee:read", "hr:department:read", "hr:employee:identity-read");

    private final DhbCrmMasterDataClient client;
    private final DhbCrmSyncTargetDiscoveryClient discovery;
    private final CrmMasterDataStore store;
    private final CrmDictionaryCoverageService dictionaryCoverage;
    private final ConnectorSyncLeaseClient connectorLease;
    private final ExternalObjectMappingClient mappingClient;
    private final HrEmployeeDirectoryClient employeeDirectory;

    public CrmMasterDataSyncService(DhbCrmMasterDataClient client,
                                    DhbCrmSyncTargetDiscoveryClient discovery,
                                    CrmMasterDataStore store,
                                    CrmDictionaryCoverageService dictionaryCoverage,
                                    ConnectorSyncLeaseClient connectorLease,
                                    ExternalObjectMappingClient mappingClient,
                                    HrEmployeeDirectoryClient employeeDirectory) {
        this.client = client;
        this.discovery = discovery;
        this.store = store;
        this.dictionaryCoverage = dictionaryCoverage;
        this.connectorLease = connectorLease;
        this.mappingClient = mappingClient;
        this.employeeDirectory = employeeDirectory;
    }

    public List<com.rigour.merchant.api.v1.model.CustomerSourceReviewModels.Review> customerReviews(CallerIdentity caller, UUID connector) {
        requireCustomerReviewCaller(caller, "crm:customer:read");
        if (!reviewPermission(caller, "integration:dhb:read")) throw new AuthorizationDeniedException("integration:dhb:read");
        // Historical business reviews remain accessible even while a sync task is paused.
        return store.customerReviews(caller.tenantId(), connector);
    }

    public void decideCustomer(CallerIdentity caller, com.rigour.merchant.api.v1.model.CustomerSourceReviewModels.Decision c) {
        requireCustomerReviewCaller(caller, "crm:customer:write");
        if (!reviewPermission(caller, "integration:dhb:write")) throw new AuthorizationDeniedException("integration:dhb:write");
        if (c == null || c.connectorId() == null || c.sourceId() == null || c.sourceId().isBlank()
                || c.sourceId().length() > 128 || c.revision() < 0 || c.reason() == null || c.reason().isBlank()
                || c.reason().length() > 1000 || c.independent() == (c.customerId() != null))
            throw new IllegalArgumentException("请选择关联客户或独立建档，并填写核对说明");
        if (c.independent()) confirmIndependentCustomer(caller, c.connectorId(), c.sourceId(), c.revision(), false, c.reason());
        else {
            if (c.customerId() <= 0) throw new IllegalArgumentException("请选择本系统客户");
            store.linkReviewedCustomer(caller.tenantId(), c.connectorId(), c.sourceId(), c.revision(), c.customerId(), c.reason(), caller.userId());
        }
    }

    private static void requireCustomerReviewCaller(CallerIdentity caller, String permission) {
        if (caller == null || !"TENANT".equals(caller.principalScope()) || caller.tenantId() == null || caller.userId() == null)
            throw new AuthorizationDeniedException("tenant-user-caller");
        if (!reviewPermission(caller, permission)) throw new AuthorizationDeniedException(permission);
    }

    public void confirmIndependentCustomer(CallerIdentity caller, UUID connectorId, String sourceId,
            long revision, boolean allowUnmappedOwner, String evidence) {
        if (caller == null || !"TENANT".equals(caller.principalScope())
                || caller.tenantId() == null || caller.userId() == null)
            throw new AuthorizationDeniedException("tenant-user-caller");
        if (!reviewPermission(caller, "integration:dhb:write"))
            throw new AuthorizationDeniedException("integration:dhb:write");
        if (!reviewPermission(caller, "crm:customer:create"))
            throw new AuthorizationDeniedException("crm:customer:create");
        store.confirmIndependentCustomer(caller.tenantId(), connectorId, sourceId, revision,
                allowUnmappedOwner, evidence, caller.userId());
    }

    private static boolean reviewPermission(CallerIdentity caller, String permission) {
        // Verified application scopes have already removed the global wildcard before this call.
        return caller.permissions().contains(permission) || caller.permissions().contains("*:*:*");
    }

    public SyncResult run(SyncCommand command) {
        CallerIdentity caller = AuthorizationContext.requireCurrent();
        if (caller.tenantId() == null || caller.userId() == null) {
            throw new AuthorizationDeniedException("tenant-user-caller");
        }
        AuthorizationContext.requirePermission("crm:customer:write");
        int maxPages = maxPages(command == null ? null : command.maxPages());
        CrmMasterDataObjectType selected = syncObjectType(
                command == null ? null : command.objectType());
        SyncTargetView target = uniqueTarget(caller.tenantId());
        validateWindow(command == null ? null : command.from(), command == null ? null : command.to());
        return runBatch(caller.tenantId(), target.connectorId(), caller.userId(),
                selected == null ? CrmMasterDataObjectType.SYNC_ORDER : List.of(selected),
                maxPages, "MANUAL", command == null ? null : command.from(),
                command == null ? null : command.to());
    }

    private static CrmMasterDataObjectType syncObjectType(String value) {
        CrmMasterDataObjectType type = CrmMasterDataObjectType.parse(value);
        if (type == CrmMasterDataObjectType.CUSTOMER_AREA)
            throw new IllegalArgumentException("订货宝归属地区已停用同步，请在归属地区中维护");
        return type;
    }

    public SyncResult runScheduled(CallerIdentity caller, UUID connectorId,
                                   UUID sourceTaskId, int maxPages) {
        return runScheduled(caller, connectorId, sourceTaskId, maxPages, null, null);
    }

    public SyncResult runScheduled(CallerIdentity caller, UUID connectorId,
                                   UUID sourceTaskId, int maxPages,
                                   Instant from, Instant to) {
        return runSelected(caller, connectorId, sourceTaskId, maxPages, from, to, null);
    }

    public SyncResult runSelected(CallerIdentity caller, UUID connectorId, UUID sourceTaskId,
            int maxPages, Instant from, Instant to, String objectType) {
        return runSelected(caller, connectorId, sourceTaskId, maxPages, from, to, objectType, false, null);
    }

    public SyncResult runSelected(CallerIdentity caller, UUID connectorId, UUID sourceTaskId,
            int maxPages, Instant from, Instant to, String objectType,
            boolean incremental, Instant createdBefore) {
        return runSelected(caller, connectorId, sourceTaskId, maxPages, from, to, objectType, incremental, createdBefore, null);
    }

    public SyncResult runSelected(CallerIdentity caller, UUID connectorId, UUID sourceTaskId,
            int maxPages, Instant from, Instant to, String objectType,
            boolean incremental, Instant createdBefore, UUID initiatedBy) {
        return runSelected(caller,connectorId,sourceTaskId,maxPages,from,to,objectType,
                incremental,createdBefore,initiatedBy,stage -> {});
    }

    public SyncResult runSelected(CallerIdentity caller, UUID connectorId, UUID sourceTaskId,
            int maxPages, Instant from, Instant to, String objectType,
            boolean incremental, Instant createdBefore, UUID initiatedBy, java.util.function.Consumer<String> progress) {
        requireScheduledCaller(caller);
        CrmMasterDataObjectType selected = syncObjectType(objectType);
        if ((incremental || createdBefore != null) && selected != CrmMasterDataObjectType.CUSTOMER)
            throw new IllegalArgumentException("增量及创建截止范围仅适用于客户");
        if ((incremental || createdBefore != null) && (from != null || to != null))
            throw new IllegalArgumentException("不能混用自动客户同步与手动时间窗口");
        if (incremental && createdBefore != null)
            throw new IllegalArgumentException("增量同步不能指定创建截止范围");
        if (createdBefore != null && createdBefore.isAfter(Instant.now()))
            throw new IllegalArgumentException("创建截止时间不能在未来");
        Objects.requireNonNull(sourceTaskId, "sourceTaskId不能为空");
        int pages = maxPages(maxPages);
        validateWindow(from, to);
        AtomicBoolean leaseAcquired = new AtomicBoolean();
        try {
            return connectorLease.executeWithLeaseGuard(caller.tenantId(), connectorId,
                    guard -> {
                        leaseAcquired.set(true);
                        if (incremental || createdBefore != null) {
                            Instant watermark = incremental ? Instant.now() : createdBefore;
                            Instant cursor = incremental ? store.customerSyncCursor(caller.tenantId(), connectorId) : null;
                            Instant lower = cursor == null ? null : cursor.minusSeconds(300);
                            SyncObjectResult result = runObject(caller.tenantId(), connectorId, initiatedBy,
                                    sourceTaskId, selected, pages, initiatedBy == null ? "SCHEDULED" : "MANUAL", guard,
                                    lower, lower == null ? null : watermark, createdBefore, watermark, progress);
                            return new SyncResult(UUID.randomUUID(), result.status(), List.of(result));
                        }
                        return runBatchUnderLease(caller.tenantId(), connectorId, initiatedBy,
                                sourceTaskId, selected == null ? CrmMasterDataObjectType.SYNC_ORDER : List.of(selected),
                                pages, initiatedBy == null ? "SCHEDULED" : "MANUAL", guard, from, to);
                    });
        } catch (RuntimeException error) {
            if (leaseAcquired.get() || !SyncConflictClassifier.isAlreadyRunning(error)) throw error;
            return recordScheduledSkip(caller, connectorId, sourceTaskId, pages,
                    CONNECTOR_LEASE_CONFLICT, "订货宝连接器已有同步任务运行，本轮未执行");
        }
    }

    private SyncResult runBatch(UUID tenantId, UUID connectorId, UUID actorId,
                                List<CrmMasterDataObjectType> objectTypes,
                                int maxPages, String triggerType,
                                Instant from, Instant to) {
        return connectorLease.executeWithLeaseGuard(tenantId, connectorId,
                guard -> runBatchUnderLease(tenantId, connectorId, actorId, null,
                        objectTypes, maxPages, triggerType, guard, from, to));
    }

    private SyncResult runBatchUnderLease(UUID tenantId, UUID connectorId, UUID actorId,
                                          UUID sourceTaskId,
                                          List<CrmMasterDataObjectType> objectTypes,
                                          int maxPages, String triggerType,
                                          LeaseGuard leaseGuard,
                                          Instant from, Instant to) {
        UUID batchId = UUID.randomUUID();
        List<SyncObjectResult> results = new ArrayList<>();
        for (CrmMasterDataObjectType objectType : objectTypes) {
            results.add(runObject(tenantId, connectorId, actorId, sourceTaskId,
                    objectType, maxPages, triggerType, leaseGuard, from, to));
        }
        boolean skipped = results.stream().anyMatch(item -> "SKIPPED".equals(item.status()));
        boolean completed = results.stream().anyMatch(item -> !"SKIPPED".equals(item.status()));
        String status = skipped && !completed ? "SKIPPED"
                : skipped || results.stream().anyMatch(item -> "SUCCEEDED_WITH_WARNINGS".equals(item.status()))
                ? "SUCCEEDED_WITH_WARNINGS" : "SUCCEEDED";
        return new SyncResult(batchId, status, results);
    }

    private SyncObjectResult runObject(UUID tenantId, UUID connectorId, UUID actorId,
                                       UUID sourceTaskId,
                                       CrmMasterDataObjectType objectType, int maxPages,
                                       String triggerType, LeaseGuard leaseGuard,
                                       Instant from, Instant to) {
        return runObject(tenantId, connectorId, actorId, sourceTaskId, objectType, maxPages,
                triggerType, leaseGuard, from, to, null, null);
    }

    private SyncObjectResult runObject(UUID tenantId, UUID connectorId, UUID actorId,
            UUID sourceTaskId, CrmMasterDataObjectType objectType, int maxPages,
            String triggerType, LeaseGuard leaseGuard, Instant from, Instant to,
            Instant createdBefore, Instant watermark) {
        return runObject(tenantId,connectorId,actorId,sourceTaskId,objectType,maxPages,triggerType,
                leaseGuard,from,to,createdBefore,watermark,stage -> {});
    }

    private SyncObjectResult runObject(UUID tenantId, UUID connectorId, UUID actorId,
            UUID sourceTaskId, CrmMasterDataObjectType objectType, int maxPages,
            String triggerType, LeaseGuard leaseGuard, Instant from, Instant to,
            Instant createdBefore, Instant watermark, java.util.function.Consumer<String> progress) {
        return runObject(tenantId, connectorId, actorId, sourceTaskId, objectType, maxPages,
                triggerType, leaseGuard, from, to, createdBefore, watermark, progress, true);
    }

    private SyncObjectResult runObject(UUID tenantId, UUID connectorId, UUID actorId,
            UUID sourceTaskId, CrmMasterDataObjectType objectType, int maxPages,
            String triggerType, LeaseGuard leaseGuard, Instant from, Instant to,
            Instant createdBefore, Instant watermark, java.util.function.Consumer<String> progress,
            boolean reconcileSourcePresence) {
        UUID runId;
        try {
            runId = store.startRun(tenantId, connectorId, actorId, sourceTaskId,
                    objectType, maxPages, triggerType);
        } catch (RuntimeException error) {
            if (!"SCHEDULED".equals(triggerType)
                    || !SyncConflictClassifier.isAlreadyRunning(error)) throw error;
            return skippedObject(tenantId, connectorId, sourceTaskId, objectType, maxPages,
                    OBJECT_SYNC_ALREADY_RUNNING, "相同对象范围已有同步任务运行，本轮未执行");
        }
        Accumulator counts = new Accumulator();
        try {
            String objectName = switch (objectType) {
                case CUSTOMER_TYPE -> "客户类型";
                case ADDRESS -> "收货地址";
                default -> "客户";
            };
            progress.accept("正在读取订货宝" + objectName + "资料");
            Collected collected = from == null
                    ? client.collect(tenantServiceCaller(tenantId), connectorId, objectType, maxPages)
                    : client.collect(tenantServiceCaller(tenantId), connectorId, objectType, maxPages, from, to);
            // 未匹配客户已经持久保存；每次增量也重试它们，窗口内新资料覆盖旧快照。
            if (watermark != null && createdBefore == null) {
                Map<String, SourceRecord> retry = new LinkedHashMap<>();
                store.pendingCustomerRecords(tenantId, connectorId).forEach(r -> retry.put(r.sourceId(), r));
                collected.items().forEach(r -> retry.put(r.sourceId(), r));
                collected = new Collected(objectType, retry.size(), collected.pages(), List.copyOf(retry.values()));
            }
            if (createdBefore != null) {
                if (collected.items().stream().anyMatch(item -> item.sourceCreatedAt() == null))
                    throw new IllegalStateException("来源缺少创建时间，不能保证截止范围");
                List<SourceRecord> eligible = collected.items().stream()
                        .filter(item -> item.sourceCreatedAt().isBefore(createdBefore)).toList();
                collected = new Collected(objectType, eligible.size(), collected.pages(), eligible);
            }
            counts.pages = collected.pages();
            Map<String, Map<String, Object>> employeeCache = new LinkedHashMap<>();
            Set<String> employeeLookups = new LinkedHashSet<>();
            for (int begin = 0; begin < collected.items().size(); begin += IMPORT_BATCH_SIZE) {
                int end = Math.min(begin + IMPORT_BATCH_SIZE, collected.items().size());
                List<SourceRecord> batch = collected.items().subList(begin, end);
                if (objectType == CrmMasterDataObjectType.CUSTOMER) {
                    batch = enrichEmployee(tenantId, connectorId, batch, employeeCache, employeeLookups);
                }
                store.importRecords(tenantId, connectorId, runId, objectType,
                        batch).forEach(counts::add);
                progress.accept(objectName + "已核对 " + end + " / " + collected.items().size() + " 条");
            }
            progress.accept("正在核对客户字典和登记映射");
            Audit dictionaryAudit = dictionaryCoverage.sync(tenantId, collected);
            MappingRegistration mappings = registerExternalObjectMappings(
                    tenantId, connectorId, runId, objectType);
            leaseGuard.ensureActive();
            // 时间窗口中的未出现对象不等于已被来源删除。
            boolean pendingDurable = counts.unmapped == 0 || (watermark != null
                    && store.pendingCustomerRecords(tenantId, connectorId).size() >= counts.unmapped);
            RunStatistics statistics = watermark != null && counts.rejected == 0 && pendingDurable
                    && dictionaryAudit.unmapped() == 0
                    ? store.completeCustomerWindow(tenantId, connectorId, runId, counts.statistics(), watermark)
                    : store.completeRun(tenantId, connectorId, runId,
                        objectType, counts.statistics(), reconcileSourcePresence && from == null && createdBefore == null
                                && watermark == null && counts.rejected == 0);
            long unmapped = Math.max(counts.unmapped, mappings.pending()) + dictionaryAudit.unmapped();
            String status = unmapped == 0 && statistics.rejected() == 0 ? "SUCCEEDED" : "SUCCEEDED_WITH_WARNINGS";
            log.info("CRM订货宝同步完成 tenantId={} connectorId={} objectType={} runId={} fetched={} created={} changed={} repaired={} duplicates={} absent={} rejected={} pages={} unmapped={} mappingAccepted={} dictionaryRevisions={}",
                    tenantId, connectorId, objectType, runId, statistics.fetched(),
                    statistics.created(), statistics.changed(), statistics.repaired(),
                    statistics.duplicates(), statistics.absent(), statistics.rejected(),
                    statistics.pages(), unmapped, mappings.accepted(),
                    dictionaryAudit.revisions());
            return result(runId, objectType, status, statistics, unmapped, dictionaryAudit);
        } catch (RuntimeException error) {
            RunStatistics statistics = counts.statistics();
            store.failRun(tenantId, connectorId, runId, statistics, error);
            log.error("CRM订货宝同步失败 tenantId={} connectorId={} objectType={} runId={} reason={}",
                    tenantId, connectorId, objectType, runId, oneLine(error.getMessage()), error);
            throw error;
        }
    }

    private List<SourceRecord> enrichEmployee(UUID tenantId, UUID connectorId,
            List<SourceRecord> records, Map<String, Map<String, Object>> cache, Set<String> lookedUp) {
        if (records == null || records.isEmpty()) return List.of();
        LinkedHashSet<String> sourceStaffIds = new LinkedHashSet<>();
        records.forEach(record -> collectStaffSourceIds(record.sourceFields(), sourceStaffIds));
        List<String> missing = sourceStaffIds.stream().filter(id -> !lookedUp.contains(id)).toList();
        List<ResolvedEmployee> resolved = missing.isEmpty() ? List.of() : employeeDirectory.resolveDinghuobaoEmployees(
                tenantServiceCaller(tenantId), connectorId.toString(), missing);
        lookedUp.addAll(missing);
        for (ResolvedEmployee employee : resolved) {
            String sourceStaffId = cleanStaffId(employee.sourceStaffId());
            if (sourceStaffId == null) continue;
            String employeeCode = blankToNull(employee.employeeCode());
            String employeeName = blankToNull(employee.employeeName());
            if (employeeCode == null && employeeName == null) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sourceStaffId", sourceStaffId);
            item.put("employeeCode", employeeCode);
            item.put("employeeName", employeeName);
            cache.put(sourceStaffId, item);
        }
        // 缓存仅限本次执行；每条来源载荷仍只包含当前批次用到的员工，避免污染校验和。
        Map<String, Map<String, Object>> bySourceId = new LinkedHashMap<>();
        sourceStaffIds.forEach(id -> { if(cache.containsKey(id)) bySourceId.put(id,cache.get(id)); });
        var cities = records.stream().filter(record -> missingPrimaryStaff(record.sourceFields()))
                .map(record -> defaultOwnerCity(record.sourceFields())).filter(java.util.Objects::nonNull).distinct().toList();
        var managers = employeeDirectory.cityManagers(tenantServiceCaller(tenantId), cities);
        return records.stream().map(record -> {
            Map<String, Object> fields = new LinkedHashMap<>(record.sourceFields());
            fields.remove(DEFAULT_CITY_MANAGER);
            if (missingPrimaryStaff(fields)) {
                String city = defaultOwnerCity(fields);
                var manager = city == null ? null : managers.get(city);
                if (manager != null) fields.put(DEFAULT_CITY_MANAGER, Map.of(
                        "employeeCode", manager.employeeCode(), "employeeName", manager.employeeName(),
                        "departmentId", manager.departmentId(), "departmentName", manager.departmentName(),
                        "reason", "订货宝业务员未设置，按" + manager.departmentName() + "城市负责人默认归属"));
            }
            fields.put(EMPLOYEE_BY_SOURCE_ID, bySourceId);
            return new SourceRecord(record.sourceId(), record.sourceCode(), record.sourceName(),
                    record.sourceStatus(), record.sourceCreatedAt(), record.sourceUpdatedAt(), fields);
        }).toList();
    }

    private static boolean missingPrimaryStaff(Map<String, Object> fields) {
        return staffValues(fields, "staffID", "staffId", "staff_id").stream().noneMatch(v -> cleanStaffId(v) != null);
    }

    private static String defaultOwnerCity(Map<String, Object> fields) {
        Object area = fields.get("clientAreaName");
        if (area != null && !area.toString().isBlank()) return area.toString().strip();
        return null;
    }

    private static void collectStaffSourceIds(Map<String, Object> fields, Set<String> result) {
        if (fields == null || fields.isEmpty()) return;
        staffValues(fields, "staffID", "staffId", "staff_id",
                "secondaryStaffID", "secondaryStaffId", "secondary_staff_id",
                "assistantStaffID", "assistantStaffId", "assistant_staff_id",
                "auxiliaryStaffID", "auxiliaryStaffId", "auxiliary_staff_id",
                "staffID2", "staffId2", "staff_id2", "staffID_2", "staff_id_2")
                .forEach(value -> {
                    String cleaned = cleanStaffId(value);
                    if (cleaned != null) result.add(cleaned);
                });
        for (String key : List.of("staffs", "staffList", "salesStaffs", "salesmen",
                "businessStaffs", "businessStaffList", "staff_info_list")) {
            Object raw = fields.get(key);
            if (!(raw instanceof Collection<?> collection)) continue;
            for (Object item : collection) {
                if (!(item instanceof Map<?, ?> map)) continue;
                Map<String, Object> nested = new LinkedHashMap<>();
                map.forEach((name, value) -> nested.put(String.valueOf(name), value));
                String sourceStaffId = blankToNull(firstValue(nested, "staffID", "staffId",
                        "staff_id", "sourceStaffId", "source_staff_id"));
                sourceStaffId = cleanStaffId(sourceStaffId);
                if (sourceStaffId != null) result.add(sourceStaffId);
            }
        }
    }

    private static List<String> staffValues(Map<String, Object> fields, String... keys) {
        List<String> result = new ArrayList<>();
        for (String key : keys) {
            if (!fields.containsKey(key)) continue;
            Object raw = fields.get(key);
            if (raw instanceof Collection<?> collection) {
                collection.forEach(value -> addStaffTokens(result, value));
            } else addStaffTokens(result, raw);
        }
        return List.copyOf(result);
    }

    private static void addStaffTokens(List<String> values, Object raw) {
        String text = blankToNull(raw == null ? null : String.valueOf(raw));
        if (text == null) return;
        Arrays.stream(text.split("[,，;；|、\\n]"))
                .map(CrmMasterDataSyncService::blankToNull)
                .filter(Objects::nonNull)
                .forEach(values::add);
    }

    private static String firstValue(Map<String, Object> fields, String... keys) {
        for (String key : keys) {
            if (fields.containsKey(key)) return fields.get(key) == null ? null : String.valueOf(fields.get(key));
        }
        return null;
    }

    private static String cleanStaffId(String value) {
        String cleaned = blankToNull(value);
        return cleaned == null || "0".equals(cleaned) ? null : cleaned;
    }

    private static String blankToNull(String value) {
        if (value == null) return null;
        String cleaned = value.strip();
        return cleaned.isEmpty() || "null".equalsIgnoreCase(cleaned) ? null : cleaned;
    }

    private MappingRegistration registerExternalObjectMappings(UUID tenantId, UUID connectorId, UUID runId,
                                               CrmMasterDataObjectType objectType) {
        var mappings = store.externalObjectMappings(tenantId, connectorId, runId, objectType);
        if (mappings.isEmpty()) return new MappingRegistration(0, 0);
        int accepted = 0;
        for (int begin = 0; begin < mappings.size(); begin += MAPPING_BATCH_SIZE) {
            int end = Math.min(begin + MAPPING_BATCH_SIZE, mappings.size());
            var result = mappingClient.upsert(tenantId, mappings.subList(begin, end));
            if (result == null || result.accepted() != end - begin)
                throw new IllegalStateException("客户映射未全部登记，暂停本轮订单同步以避免使用旧关联");
            accepted += result.accepted();
        }
        return new MappingRegistration(accepted,
                mappings.stream().filter(mapping -> "CONFLICT".equals(mapping.mappingStatus())).count());
    }

    private record MappingRegistration(int accepted, long pending) {}

    SyncResult recordScheduledSkip(CallerIdentity caller, UUID connectorId,
                                   UUID sourceTaskId, int maxPages,
                                   String reasonCode, String reasonMessage) {
        requireScheduledCaller(caller);
        Objects.requireNonNull(sourceTaskId, "sourceTaskId不能为空");
        int pages = maxPages(maxPages);
        List<UUID> runIds;
        try {
            runIds = store.recordSkippedRuns(caller.tenantId(), connectorId, sourceTaskId,
                    CrmMasterDataObjectType.SYNC_ORDER, pages, reasonCode, reasonMessage);
        } catch (RuntimeException error) {
            throw new ScheduledSkipAuditException(error);
        }
        if (runIds.size() != CrmMasterDataObjectType.SYNC_ORDER.size()) {
            throw new ScheduledSkipAuditException(
                    new IllegalStateException("CRM跳过审计返回数量不完整"));
        }
        List<SyncObjectResult> results = new ArrayList<>(runIds.size());
        for (int index = 0; index < runIds.size(); index++) {
            results.add(skippedResult(runIds.get(index),
                    CrmMasterDataObjectType.SYNC_ORDER.get(index)));
        }
        log.info("CRM定时同步已记录跳过 tenantId={} connectorId={} reasonCode={} reason={}",
                caller.tenantId(), connectorId, reasonCode, oneLine(reasonMessage));
        return new SyncResult(UUID.randomUUID(), "SKIPPED", results);
    }

    private SyncObjectResult skippedObject(UUID tenantId, UUID connectorId, UUID sourceTaskId,
                                           CrmMasterDataObjectType objectType, int maxPages,
                                           String reasonCode, String reasonMessage) {
        try {
            UUID runId = store.recordSkippedRun(tenantId, connectorId, sourceTaskId,
                    objectType, maxPages, reasonCode, reasonMessage);
            return skippedResult(runId, objectType);
        } catch (RuntimeException error) {
            throw new ScheduledSkipAuditException(error);
        }
    }

    private static SyncObjectResult skippedResult(UUID runId,
                                                   CrmMasterDataObjectType objectType) {
        return new SyncObjectResult(runId, objectType.name(), "SKIPPED", 0, 0,
                0, 0, 0, 0, 0, 0, Instant.now(), 0, Map.of());
    }

    private SyncTargetView uniqueTarget(UUID tenantId) {
        List<SyncTargetView> values = discovery.discover(discoveryCaller()).stream()
                .filter(target -> target != null && tenantId.equals(target.tenantId())
                        && target.connectorId() != null)
                .collect(Collectors.collectingAndThen(
                        Collectors.toMap(SyncTargetView::connectorId, value -> value,
                                (first, ignored) -> first, LinkedHashMap::new),
                        map -> List.copyOf(map.values())));
        if (values.isEmpty()) {
            throw new AuthorizationDeniedException("integration:dhb:crm-sync-target-not-found");
        }
        if (values.size() > 1) {
            throw new IllegalStateException("当前租户存在多个启用的订货宝CRM连接器，无法自动确定同步目标");
        }
        return values.getFirst();
    }

    private static SyncObjectResult result(UUID runId, CrmMasterDataObjectType type,
                                           String status, RunStatistics value, long unmapped,
                                           Audit audit) {
        return new SyncObjectResult(runId, type.name(), status, value.fetched(), value.created(),
                value.changed(), value.repaired(), value.duplicates(), value.absent(),
                value.rejected(), value.pages(), Instant.now(), unmapped, audit.revisions());
    }

    private static int maxPages(Integer value) {
        int result = value == null ? 100 : value;
        if (result < 1 || result > 500) {
            throw new IllegalArgumentException("maxPages必须在1到500之间");
        }
        return result;
    }

    static void requireScheduledCaller(CallerIdentity caller) {
        if (caller == null || caller.tenantId() == null || caller.userId() != null
                || !"SERVICE".equals(caller.principalScope())
                || (!caller.permissions().contains("integration:dhb:read")
                && !caller.permissions().contains("*:*:*"))) {
            throw new AuthorizationDeniedException("tenant-service-caller");
        }
    }

    private static void validateWindow(Instant from, Instant to) {
        if ((from == null) != (to == null)) {
            throw new IllegalArgumentException("同步窗口from和to必须同时提供");
        }
        if (from != null && !from.isBefore(to)) {
            throw new IllegalArgumentException("同步窗口from必须早于to");
        }
    }

    public static CallerIdentity discoveryCaller() {
        return serviceCaller(null, DISCOVERY_PERMISSIONS);
    }

    public static CallerIdentity tenantServiceCaller(UUID tenantId) {
        return serviceCaller(tenantId, DATA_PERMISSIONS);
    }

    private static CallerIdentity serviceCaller(UUID tenantId, Set<String> permissions) {
        return new CallerIdentity("SERVICE", SERVICE_ID, tenantId, null, null,
                UUID.randomUUID(), 0, 0, 0, Set.of("CRM_SYNC_SERVICE"), permissions);
    }

    private static String oneLine(String value) {
        return value == null ? "-" : value.replace('\r', ' ').replace('\n', ' ');
    }

    static final class ScheduledSkipAuditException extends RuntimeException {
        ScheduledSkipAuditException(RuntimeException cause) {
            super("CRM定时同步跳过审计持久化失败", cause);
        }
    }

    private static final class Accumulator {
        long fetched;
        long created;
        long changed;
        long repaired;
        long duplicates;
        long absent;
        long rejected;
        long unmapped;
        int pages;

        void add(ImportResult result) {
            created += result.created();
            changed += result.changed();
            repaired += result.repaired();
            duplicates += result.duplicates();
            rejected += result.rejected();
            unmapped += result.unmapped();
            fetched++;
        }

        RunStatistics statistics() {
            return new RunStatistics(fetched, created, changed, repaired,
                    duplicates, absent, rejected, pages);
        }
    }
}
