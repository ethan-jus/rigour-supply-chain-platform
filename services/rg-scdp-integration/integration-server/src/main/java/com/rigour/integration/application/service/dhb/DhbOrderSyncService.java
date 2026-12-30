package com.rigour.integration.application.service.dhb;

import com.rigour.erp.api.v1.model.ExternalGenericStockOutProjectionCommand;
import com.rigour.erp.api.v1.model.ExternalGenericStockOutProjectionLineCommand;
import com.rigour.erp.api.v1.model.ExternalStockOutProjectionCommand;
import com.rigour.erp.api.v1.model.ExternalStockOutProjectionLineCommand;
import com.rigour.erp.api.v1.model.ExternalTransferOrderProjectionCommand;
import com.rigour.erp.api.v1.model.ExternalTransferOrderProjectionLineCommand;
import com.rigour.erp.api.v1.model.ExternalTransferStockInProjectionCommand;
import com.rigour.erp.api.v1.model.ExternalTransferStockOutProjectionCommand;
import com.rigour.erp.api.v1.model.ExternalTransferStockOutProjectionLineCommand;
import com.rigour.erp.api.v1.model.InternalStockOutOrderDetailView;
import com.rigour.erp.api.v1.model.InternalTransferOrderDetailView;
import com.rigour.integration.api.v1.model.DhbApiModels.SyncRunCommand;
import com.rigour.integration.api.v1.model.DhbApiModels.SyncRunView;
import com.rigour.integration.api.v1.model.DhbApiModels.CachedOrderFacts;
import com.rigour.integration.application.port.out.CrmCustomerAttributionClient;
import com.rigour.integration.application.port.out.DhbClient;
import com.rigour.integration.application.port.out.DhbClient.Connector;
import com.rigour.integration.application.port.out.DhbClient.DownloadedFile;
import com.rigour.integration.application.port.out.DhbClient.OrderDetail;
import com.rigour.integration.application.port.out.DhbClient.OrderQuery;
import com.rigour.integration.application.port.out.DhbClient.OrderSummary;
import com.rigour.integration.application.port.out.DhbClient.Page;
import com.rigour.integration.application.port.out.DhbClient.PageRequest;
import com.rigour.integration.application.port.out.DhbClient.Payment;
import com.rigour.integration.application.port.out.DhbClient.PaymentQuery;
import com.rigour.integration.application.port.out.DhbClient.Receipt;
import com.rigour.integration.application.port.out.DhbClient.ReceiptQuery;
import com.rigour.integration.application.port.out.DhbClient.Shipment;
import com.rigour.integration.application.port.out.DhbClient.ShipmentDetail;
import com.rigour.integration.application.port.out.DhbClient.ShipmentQuery;
import com.rigour.integration.application.port.out.DhbClient.TimeWindow;
import com.rigour.integration.application.port.out.DhbClient.TransferOrder;
import com.rigour.integration.application.port.out.DhbClient.TransferOrderLine;
import com.rigour.integration.application.port.out.DhbClient.TransferOrderQuery;
import com.rigour.integration.application.port.out.DhbClient.TransferStockInVoucher;
import com.rigour.integration.application.port.out.DhbClient.TransferStockInVoucherLine;
import com.rigour.integration.application.port.out.DhbClient.TransferStockOutVoucher;
import com.rigour.integration.application.port.out.DhbClient.TransferStockOutVoucherLine;
import com.rigour.integration.application.port.out.DhbIncrementalWorkStore;
import com.rigour.integration.application.port.out.DhbSyncStore;
import com.rigour.integration.application.port.out.DhbSyncStore.DeadLetterWrite;
import com.rigour.integration.application.port.out.DhbSyncStore.ExternalObjectMapping;
import com.rigour.integration.application.port.out.DhbSyncStore.ExternalObjectMappingWrite;
import com.rigour.integration.application.port.out.DhbSyncStore.ManualResolution;
import com.rigour.integration.application.port.out.DhbSyncStore.RawObjectPersistResult;
import com.rigour.integration.application.port.out.DhbSyncStore.ReconciliationCaseWrite;
import com.rigour.integration.application.port.out.DhbSyncStore.SyncCheckpoint;
import com.rigour.integration.application.port.out.DhbSyncStore.SyncRunStarted;
import com.rigour.integration.application.port.out.DhbSyncStore.SyncTaskContext;
import com.rigour.integration.application.port.out.DhbSyncStore.TransferInboundReceiptCandidate;
import com.rigour.integration.application.port.out.ErpStockOutProjectionClient;
import com.rigour.integration.application.port.out.HrDhbStaffSyncClient;
import com.rigour.integration.application.port.out.HrDhbStaffSyncClient.ResolvedEmployee;
import com.rigour.integration.application.port.out.OrderSalesOrderProjectionClient;
import com.rigour.integration.application.port.out.ProductMediaStorage;
import com.rigour.order.api.v1.model.FundDocumentCommand;
import com.rigour.order.api.v1.model.FundDocumentDetailView;
import com.rigour.order.api.v1.model.SalesOrderCommand;
import com.rigour.order.api.v1.model.SalesOrderDetailView;
import com.rigour.order.api.v1.model.SalesOrderLineCommand;
import com.rigour.order.api.v1.model.SalesOrderLineView;
import com.rigour.order.api.v1.model.SalesOrderSourceProjectionCommand;
import com.rigour.order.api.v1.model.SalesOrderSourceStatusCommand;
import com.rigour.order.api.v1.model.SalesPaymentRecordCommand;
import com.rigour.order.api.v1.model.SalesPaymentRecordDetailView;
import com.rigour.order.api.v1.model.SalesShipmentCommand;
import com.rigour.order.api.v1.model.SalesShipmentDetailView;
import com.rigour.order.api.v1.model.SalesShipmentLineCommand;
import com.rigour.settings.client.BusinessDictionaryBatchClient;
import com.rigour.settings.client.BusinessDictionaryBatchClient.Audit;
import com.rigour.settings.client.BusinessDictionaryBatchClient.Observation;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.shared.core.sync.ExternalSourceCodes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 订货宝订单同步用例。
 *
 * <p>订货宝只作为来源系统：订单列表和详情先落 Integration Raw Landing，再通过统一外部对象映射 定位客户、商品和规格，最终调用 Order 自研销售订单
 * API。订货宝原始状态、同步批次和 Raw 字段 不写入销售订单业务主表。
 */
public final class DhbOrderSyncService {

    private static final Logger log = LoggerFactory.getLogger(DhbOrderSyncService.class);
    private static final InheritableThreadLocal<
                    ConcurrentMap<MappingLookupKey, Optional<ExternalObjectMapping>>>
            MAPPING_LOOKUP_CACHE = new InheritableThreadLocal<>();
    private static final InheritableThreadLocal<Set<String>> UNIT_DICTIONARY_SYNC_CACHE =
            new InheritableThreadLocal<>();
    private static final AtomicInteger DETAIL_EXECUTOR_SEQUENCE = new AtomicInteger();
    private static final UUID SERVICE_PRINCIPAL_ID =
            UUID.fromString("019fb700-0000-7000-8000-00000000d0b0");

    /** 同步落库时写入订单/回款「同步人」列的可读文案；定时与人工触发都由同步服务执行。 */
    private static final String SYNC_ACTOR = "系统自动同步";

    private static final Set<String> DOMAIN_PERMISSIONS =
            Set.of(
                    "order:read",
                    "order:write",
                    "order:logistics-cost:read",
                    "order:logistics-cost:sync-source",
                    "hr:employee:read",
                    "erp:supply:read",
                    "erp:supply:write");
    private static final int DEFAULT_PAGE_SIZE = 100;
    private static final int DEFAULT_MAX_PAGES = 100;
    private static final int DEFAULT_DETAIL_CONCURRENCY = 3;
    private static final int MAX_DETAIL_CONCURRENCY = 16;

    /** 运营明确标记为 NEW 的历史来源统一使用的业务日期；订货宝录入时间仍保留在来源审计字段。 */
    private static final Instant HISTORICAL_STAGED_BUSINESS_DATE =
            OffsetDateTime.parse("2026-08-31T00:00:00+08:00").toInstant();

    private static final Instant HISTORY_CUTOVER =
            OffsetDateTime.parse("2026-09-04T00:00:00+08:00").toInstant();
    private static final long DETAIL_PROJECTION_TIMEOUT_SECONDS = 180;
    private static final int DEFAULT_INCREMENTAL_OVERLAP_SECONDS = 600;
    private static final Duration SCHEDULED_WINDOW_SAFETY_LAG = Duration.ofMinutes(2);
    private static final Duration SCHEDULED_BOOTSTRAP_LOOKBACK = Duration.ofDays(3);
    private static final String SOURCE_SYSTEM_DINGHUOBAO = ExternalSourceCodes.DOMAIN_DINGHUOBAO;
    private static final String SOURCE_OBJECT_SALES_ORDER = "SALES_ORDER";
    private static final String SOURCE_OBJECT_SALES_PAYMENT = "SALES_PAYMENT";
    private static final String SOURCE_OBJECT_FUND_RECEIPT = "FUND_RECEIPT";
    private static final String SOURCE_OBJECT_FUND_PAYMENT = "FUND_PAYMENT";
    private static final String SOURCE_OBJECT_SALES_SHIPMENT = "SALES_SHIPMENT";
    private static final String SOURCE_OBJECT_ERP_STOCK_OUT = "ERP_STOCK_OUT";
    private static final String SOURCE_OBJECT_ERP_STOCK_IN = "ERP_STOCK_IN";
    private static final String SOURCE_OBJECT_ERP_TRANSFER_ORDER = "ERP_TRANSFER_ORDER";
    private static final String MANUAL_RESOLUTION_TRANSFER_INBOUND_RECEIPT =
            "TRANSFER_INBOUND_RECEIPT";
    private static final String RAW_OBJECT_ORDER_DETAIL = "ORDER_DETAIL";
    private static final String RAW_OBJECT_RECEIPT = "RECEIPT";
    private static final String RAW_OBJECT_PAYMENT = "PAYMENT";
    private static final String RAW_OBJECT_SHIPMENT_DETAIL = "SHIPMENT_CONTENT";
    private static final String RAW_OBJECT_TRANSFER_ORDER = "TRANSFER_ORDER";
    private static final String RAW_OBJECT_WAREHOUSING_RECEIPT = "WAREHOUSING_RECEIPT";
    private static final String[] SOURCE_UNIT_FIELD_NAMES = {
        "order_units_name",
        "base_units_name",
        "Units",
        "UnitsName",
        "Unit",
        "unit_name",
        "UnitName",
        "unitName"
    };

    /**
     * 订货宝明细可能按订单单位（箱）下单、也可能按基础单位（桶）下单；单位的展示口径由 order_units_name 决定， 数量和单价必须取同一口径，否则会出现「12 桶的数字配 箱
     * 的单位」这类错账。
     */
    private static boolean orderUnitIsContainer(Map<String, Object> row) {
        String orderUnit = text(first(row, "order_units_name"));
        String baseUnit = text(first(row, "base_units_name", "Units", "UnitsName", "Unit"));
        if (orderUnit != null && baseUnit != null) return !orderUnit.equalsIgnoreCase(baseUnit);
        return "container_units".equalsIgnoreCase(text(first(row, "orders_units")));
    }

    private static BigDecimal orderUnitQuantity(Map<String, Object> row, BigDecimal baseQuantity) {
        if (!orderUnitIsContainer(row)) return baseQuantity;
        BigDecimal unitQuantity = decimal(firstObject(row, "orders_units_number"));
        if (unitQuantity != null && unitQuantity.compareTo(BigDecimal.ZERO) > 0)
            return unitQuantity;
        BigDecimal rate = conversionRate(row);
        if (rate != null && baseQuantity != null) {
            return baseQuantity.divide(rate, 6, RoundingMode.HALF_UP);
        }
        return baseQuantity;
    }

    private static BigDecimal orderUnitPrice(Map<String, Object> row, BigDecimal basePrice) {
        if (!orderUnitIsContainer(row)) return basePrice;
        BigDecimal unitPrice = decimal(firstObject(row, "order_units_price"));
        if (unitPrice != null) return unitPrice;
        BigDecimal rate = conversionRate(row);
        if (rate != null && basePrice != null) return basePrice.multiply(rate);
        return basePrice;
    }

    private static BigDecimal conversionRate(Map<String, Object> row) {
        BigDecimal rate = decimal(firstObject(row, "ConversionNumber", "conversion_number"));
        return rate != null && rate.compareTo(BigDecimal.ZERO) > 0 ? rate : null;
    }

    private static final Pattern INTERNAL_CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    private static final DateTimeFormatter D_HMS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final ZoneId SOURCE_ZONE = ZoneId.of("Asia/Shanghai");
    private static final List<Observation> PRODUCT_UNIT_DICTIONARY_ITEMS =
            List.of(
                    new Observation("PRODUCT_UNIT", "orderLine.unitCode", "BOX", "箱"),
                    new Observation("PRODUCT_UNIT", "orderLine.unitCode", "BUCKET", "桶"),
                    new Observation("PRODUCT_UNIT", "orderLine.unitCode", "PORTION", "份"),
                    new Observation("PRODUCT_UNIT", "orderLine.unitCode", "SET", "套"),
                    new Observation("PRODUCT_UNIT", "orderLine.unitCode", "BED", "床"),
                    new Observation("PRODUCT_UNIT", "orderLine.unitCode", "PAIR", "副"),
                    new Observation("PRODUCT_UNIT", "orderLine.unitCode", "BOTTLE", "瓶"),
                    new Observation("PRODUCT_UNIT", "orderLine.unitCode", "STRIP", "条"),
                    new Observation("PRODUCT_UNIT", "orderLine.unitCode", "GRAIN", "颗"),
                    new Observation("PRODUCT_UNIT", "orderLine.unitCode", "PIECE", "件"));
    private static final List<Observation> DHB_UNIT_DICTIONARY_ITEMS =
            List.of(
                    new Observation("DHB_UNIT", "orderLine.sourceUnit", "箱", "箱"),
                    new Observation("DHB_UNIT", "orderLine.sourceUnit", "桶", "桶"),
                    new Observation("DHB_UNIT", "orderLine.sourceUnit", "份", "份"),
                    new Observation("DHB_UNIT", "orderLine.sourceUnit", "套", "套"),
                    new Observation("DHB_UNIT", "orderLine.sourceUnit", "床", "床"),
                    new Observation("DHB_UNIT", "orderLine.sourceUnit", "副", "副"),
                    new Observation("DHB_UNIT", "orderLine.sourceUnit", "瓶", "瓶"),
                    new Observation("DHB_UNIT", "orderLine.sourceUnit", "条", "条"),
                    new Observation("DHB_UNIT", "orderLine.sourceUnit", "颗", "颗"),
                    new Observation("DHB_UNIT", "orderLine.sourceUnit", "个", "个"),
                    new Observation("DHB_UNIT", "orderLine.sourceUnit", "件", "件"));

    /** 订货宝订单状态 → 内部状态码；字典以内部码为键，页面按内部码解析展示名称。 */
    private static final List<Observation> ORDER_STATUS_DICTIONARY_ITEMS =
            List.of(
                    new Observation("DHB_ORDER_STATUS", "order.status", "PENDING_PRICING", "待核价"),
                    new Observation("DHB_ORDER_STATUS", "order.status", "PENDING_REVIEW", "待审核"),
                    new Observation("DHB_ORDER_STATUS", "order.status", "PENDING_OUTBOUND", "待出库"),
                    new Observation("DHB_ORDER_STATUS", "order.status", "PENDING_SHIPPED", "待发货"),
                    new Observation("DHB_ORDER_STATUS", "order.status", "RECEIVED", "待收货"),
                    new Observation("DHB_ORDER_STATUS", "order.status", "COMPLETED", "已完成"),
                    new Observation("DHB_ORDER_STATUS", "order.status", "FORCE_COMPLETED", "强制完成"),
                    new Observation("DHB_ORDER_STATUS", "order.status", "CANCELLED", "已取消"),
                    new Observation("DHB_ORDER_STATUS", "order.status", "RETURNED", "已退货"),
                    new Observation("DHB_ORDER_STATUS", "order.status", "DELETED", "已删除"));

    private static final List<Observation> UNIT_DICTIONARY_ITEMS = unitDictionaryItems();
    private static final Map<String, String> UNIT_ALIASES =
            Map.ofEntries(
                    Map.entry("箱", "BOX"),
                    Map.entry("桶", "BUCKET"),
                    Map.entry("份", "PORTION"),
                    Map.entry("套", "SET"),
                    Map.entry("床", "BED"),
                    Map.entry("副", "PAIR"),
                    Map.entry("瓶", "BOTTLE"),
                    Map.entry("条", "STRIP"),
                    Map.entry("颗", "GRAIN"),
                    Map.entry("个", "PIECE"),
                    Map.entry("件", "PIECE"));
    private static final Set<String> SUPPORTED_PRODUCT_UNIT_CODES =
            Set.copyOf(UNIT_ALIASES.values());

    private final DhbSyncStore store;

    @org.springframework.beans.factory.annotation.Autowired
    private DhbIncrementalWorkStore incrementalWork;

    @org.springframework.beans.factory.annotation.Autowired
    private DhbShipmentDependencyRepair shipmentDependencyRepair;

    @org.springframework.beans.factory.annotation.Autowired
    private DhbShipmentRecoveryReview shipmentRecoveryReview;

    private static final InheritableThreadLocal<DhbShipmentDependencyRepair.Session>
            DOCUMENT_DEPENDENCIES = new InheritableThreadLocal<>();

    private static final InheritableThreadLocal<Set<String>> MANUAL_SHIPMENT_IDS =
            new InheritableThreadLocal<>();

    private static final tools.jackson.databind.json.JsonMapper WORK_JSON =
            tools.jackson.databind.json.JsonMapper.builder().build();
    private final DhbClient client;
    private final OrderSalesOrderProjectionClient orderProjectionClient;
    private final ErpStockOutProjectionClient erpStockOutProjectionClient;
    private final HrDhbStaffSyncClient hrEmployeeClient;
    private final BusinessDictionaryBatchClient dictionaryClient;

    @org.springframework.beans.factory.annotation.Autowired
    private com.rigour.integration.application.service.DictionarySourceMappingService
            dictionaryMappings;

    private final int detailConcurrency;

    @org.springframework.beans.factory.annotation.Value(
            "${rigour.integration.dhb.voucher-backfill.enabled:true}")
    private boolean voucherBackfillEnabled = true;

    @org.springframework.beans.factory.annotation.Value(
            "${rigour.integration.dhb.voucher-backfill.run-limit:2147483647}")
    private int voucherBackfillRunLimit = Integer.MAX_VALUE;

    private final ProductMediaStorage fundAttachmentStorage;
    private final DhbAttachmentObjectKeyFactory fundAttachmentKeyFactory;
    private final CrmCustomerAttributionClient crmCustomerAttributionClient;

    public DhbOrderSyncService(
            DhbSyncStore store,
            DhbClient client,
            OrderSalesOrderProjectionClient orderProjectionClient,
            HrDhbStaffSyncClient hrEmployeeClient) {
        this(
                store,
                client,
                orderProjectionClient,
                null,
                hrEmployeeClient,
                DEFAULT_DETAIL_CONCURRENCY);
    }

    public DhbOrderSyncService(
            DhbSyncStore store,
            DhbClient client,
            OrderSalesOrderProjectionClient orderProjectionClient,
            HrDhbStaffSyncClient hrEmployeeClient,
            int detailConcurrency) {
        this(store, client, orderProjectionClient, null, hrEmployeeClient, null, detailConcurrency);
    }

    public DhbOrderSyncService(
            DhbSyncStore store,
            DhbClient client,
            OrderSalesOrderProjectionClient orderProjectionClient,
            ErpStockOutProjectionClient erpStockOutProjectionClient,
            HrDhbStaffSyncClient hrEmployeeClient,
            int detailConcurrency) {
        this(
                store,
                client,
                orderProjectionClient,
                erpStockOutProjectionClient,
                hrEmployeeClient,
                null,
                detailConcurrency);
    }

    public DhbOrderSyncService(
            DhbSyncStore store,
            DhbClient client,
            OrderSalesOrderProjectionClient orderProjectionClient,
            ErpStockOutProjectionClient erpStockOutProjectionClient,
            HrDhbStaffSyncClient hrEmployeeClient,
            BusinessDictionaryBatchClient dictionaryClient,
            int detailConcurrency) {
        this(
                store,
                client,
                orderProjectionClient,
                erpStockOutProjectionClient,
                hrEmployeeClient,
                dictionaryClient,
                detailConcurrency,
                null,
                null);
    }

    public DhbOrderSyncService(
            DhbSyncStore store,
            DhbClient client,
            OrderSalesOrderProjectionClient orderProjectionClient,
            ErpStockOutProjectionClient erpStockOutProjectionClient,
            HrDhbStaffSyncClient hrEmployeeClient,
            BusinessDictionaryBatchClient dictionaryClient,
            int detailConcurrency,
            ProductMediaStorage fundAttachmentStorage,
            DhbAttachmentObjectKeyFactory fundAttachmentKeyFactory) {
        this(
                store,
                client,
                orderProjectionClient,
                erpStockOutProjectionClient,
                hrEmployeeClient,
                dictionaryClient,
                detailConcurrency,
                fundAttachmentStorage,
                fundAttachmentKeyFactory,
                null);
    }

    public DhbOrderSyncService(
            DhbSyncStore store,
            DhbClient client,
            OrderSalesOrderProjectionClient orderProjectionClient,
            ErpStockOutProjectionClient erpStockOutProjectionClient,
            HrDhbStaffSyncClient hrEmployeeClient,
            BusinessDictionaryBatchClient dictionaryClient,
            int detailConcurrency,
            ProductMediaStorage fundAttachmentStorage,
            DhbAttachmentObjectKeyFactory fundAttachmentKeyFactory,
            CrmCustomerAttributionClient crmCustomerAttributionClient) {
        this.store = Objects.requireNonNull(store, "store cannot be null");
        this.client = Objects.requireNonNull(client, "client cannot be null");
        this.orderProjectionClient =
                Objects.requireNonNull(
                        orderProjectionClient, "orderProjectionClient cannot be null");
        this.erpStockOutProjectionClient = erpStockOutProjectionClient;
        this.hrEmployeeClient =
                Objects.requireNonNull(hrEmployeeClient, "hrEmployeeClient cannot be null");
        this.dictionaryClient = dictionaryClient;
        this.detailConcurrency = normalizeDetailConcurrency(detailConcurrency);
        this.fundAttachmentStorage = fundAttachmentStorage;
        this.fundAttachmentKeyFactory = fundAttachmentKeyFactory;
        this.crmCustomerAttributionClient = crmCustomerAttributionClient;
    }

    public SyncRunView runOrderPull(CallerIdentity caller, UUID taskId, SyncRunCommand command) {
        return runOrderPull(caller, taskId, command, null);
    }

    public SyncRunView runOrderPull(
            CallerIdentity caller, UUID taskId, SyncRunCommand command, Integer maxPages) {
        return runOrderPull(caller, taskId, command, maxPages, stage -> {});
    }

    public SyncRunView runOrderPull(
            CallerIdentity caller,
            UUID taskId,
            SyncRunCommand command,
            Integer maxPages,
            java.util.function.Consumer<String> progress) {
        Objects.requireNonNull(caller, "caller cannot be null");
        Objects.requireNonNull(taskId, "taskId cannot be null");

        SyncTaskContext task = store.loadTask(caller.tenantId(), taskId);
        validateTask(task);
        String selectedScope = command == null ? null : command.syncScope();
        if (selectedScope != null
                && !Set.of("SALES_ORDER", "RECEIPT", "PAYMENT", "SHIPMENT", "TRANSFER", "SHIPMENT_LOGISTICS")
                        .contains(selectedScope)) throw new IllegalArgumentException("不支持的订单同步范围");
        if (selectedScope != null
                && (command.from() == null || command.to() == null || command.sourceId() != null))
            throw new IllegalArgumentException("单页同步必须指定时间窗口且不能混入单对象重放");
        ReplayTarget replayTarget = replayTarget(command);
        Window window = replayTarget == null ? resolveWindow(task, command) : null;
        int pageSize = replayTarget == null ? resolvePageSize(task, command) : DEFAULT_PAGE_SIZE;
        int pageLimit = replayTarget == null ? resolveMaxPages(maxPages) : 1;
        Instant windowFrom = windowFrom(window);
        Instant windowTo = windowTo(window);
        Counts counts = new Counts();
        ExecutorService detailExecutor = null;
        SyncRunStarted started =
                store.beginRun(caller.tenantId(), caller.userId(), taskId, windowFrom, windowTo);
        try {
            if (replayTarget == null) {
                // 单对象重放成功后会精确关闭该来源问题，无需扫描整个租户的历史死信。
                store.resolveRecoveredProjectionIssues(caller.tenantId(), caller.userId());
                store.recordSyncLog(
                        caller.tenantId(),
                        taskId,
                        started.runId(),
                        "INFO",
                        "订货宝订单同步开始：Raw落库、映射校验、投影到Order销售订单 detailConcurrency=" + detailConcurrency,
                        null);
                if (selectedScope == null
                        || Set.of("SALES_ORDER", "SHIPMENT", "TRANSFER").contains(selectedScope))
                    ensureProductUnitDictionary(caller.tenantId(), taskId, started.runId());
                if (selectedScope == null || "SALES_ORDER".equals(selectedScope))
                    ensureOrderStatusDictionary(caller.tenantId(), taskId, started.runId());
            } else {
                store.recordSyncLog(
                        caller.tenantId(),
                        taskId,
                        started.runId(),
                        "INFO",
                        "订货宝单对象重放开始 sourceObjectType="
                                + replayTarget.sourceObjectType()
                                + " sourceId="
                                + replayTarget.sourceId(),
                        null);
            }

            Map<String, EmployeeProjection> employeeCache = new ConcurrentHashMap<>();
            Map<Long, Optional<String>> customerRegionCache = new ConcurrentHashMap<>();
            Map<String, Object> sourceOrderLocks = new ConcurrentHashMap<>();
            MAPPING_LOOKUP_CACHE.set(new ConcurrentHashMap<>());
            UNIT_DICTIONARY_SYNC_CACHE.set(ConcurrentHashMap.newKeySet());
            if (shipmentDependencyRepair != null
                    && (replayTarget == null
                            ? selectedScope == null || "SALES_ORDER".equals(selectedScope) || "SHIPMENT".equals(selectedScope)
                            : Set.of(SOURCE_OBJECT_SALES_ORDER, SOURCE_OBJECT_SALES_SHIPMENT, SOURCE_OBJECT_ERP_STOCK_OUT)
                                    .contains(replayTarget.sourceObjectType())))
                DOCUMENT_DEPENDENCIES.set(
                        shipmentDependencyRepair.session(
                                caller.tenantId(), task.connectorId(), pageLimit));
            MANUAL_SHIPMENT_IDS.set(ConcurrentHashMap.newKeySet());
            detailExecutor = newDetailExecutor();
            Set<String> retriedShipments = Set.of();
            if (replayTarget == null) {
                if (incrementalWork != null && !paymentStatusOnly(caller)
                        // 发货页按所选窗口先留存来源事实，不能先扫描窗口外历史失败项。
                        // 当前窗口保存后再自动复核历史依赖；仍缺资料的原工作项继续保留。
                        && Set.of("SALES_ORDER", "RECEIPT", "PAYMENT", "SHIPMENT_LOGISTICS")
                                .contains(selectedScope == null ? "" : selectedScope))
                    retriedShipments =
                            retryPending(
                                    caller,
                                    task,
                                    started.runId(),
                                    selectedScope,
                                    windowTo,
                                    counts,
                                    progress,
                                    employeeCache,
                                    customerRegionCache,
                                    sourceOrderLocks);
                if (selectedScope == null || "SALES_ORDER".equals(selectedScope)) {
                    PageRequest pageRequest = PageRequest.first(pageSize);
                    int pages = 0;
                    Long expectedTotal = null;
                    while (true) {
                        Page<OrderSummary> page =
                                client.getOrders(
                                        task.connector(),
                                        new OrderQuery(
                                                pageRequest,
                                                "all",
                                                null,
                                                timeWindow(window),
                                                "all",
                                                "all",
                                                null,
                                                null));
                        // 增量窗口中订单被移出时偏移分页会漏单，保留原游标等待下轮重读。
                        if (expectedTotal != null && expectedTotal.longValue() != page.total())
                            throw new IllegalStateException("DHB_PAGE_TOTAL_CHANGED: 来源订单数量在分页期间变化，未推进游标，下次重试原窗口");
                        expectedTotal = page.total();
                        pages++;
                        counts.fetched += page.items().size();
                        store.persistOrderPage(
                                caller.tenantId(),
                                taskId,
                                started.runId(),
                                page.items(),
                                Instant.now());
                        var pageProgress =
                                new DhbPageProgress(
                                        progress,
                                        "订单及明细",
                                        pages,
                                        page.items().size(),
                                        page.request().begin(),
                                        page.total());
                        var items = workItems(page.items());
                        var applied = stageWork(caller, task, "SALES_ORDER", items);
                        counts.addAll(
                                projectDetails(
                                        detailExecutor,
                                        "order-detail",
                                        page.items(),
                                        order -> {
                                            var item = items.get(workId(order));
                                            var outcome =
                                                    applied.contains(item.id())
                                                            ? ProjectionOutcome.DUPLICATE
                                                            : applyWork(
                                                                    caller,
                                                                    task,
                                                                    "SALES_ORDER",
                                                                    item,
                                                                    () ->
                                                                            projectOrder(
                                                                                    caller,
                                                                                    task,
                                                                                    started.runId(),
                                                                                    order,
                                                                                    employeeCache,
                                                                                    customerRegionCache));
                                            pageProgress.completed(outcome);
                                            return outcome;
                                        }));
                        if (page.hasNext() && pages >= pageLimit)
                            throw new IllegalStateException(
                                    "DHB_PAGE_LIMIT_REACHED: 分页未读取完毕，未推进游标，请缩小时间范围");
                        if (!page.hasNext()) {
                            break;
                        }
                        pageRequest = page.nextRequest();
                    }
                }
                if ("TRANSFER".equals(selectedScope))
                    syncTransferOrders(
                            caller,
                            task,
                            started.runId(),
                            window,
                            pageSize,
                            pageLimit,
                            counts,
                            employeeCache,
                            detailExecutor);
                if ("SHIPMENT".equals(selectedScope) || "SHIPMENT_LOGISTICS".equals(selectedScope))
                    syncShipments(
                            caller,
                            task,
                            started.runId(),
                            window,
                            pageSize,
                            pageLimit,
                            counts,
                            employeeCache,
                            sourceOrderLocks,
                            detailExecutor,
                            retriedShipments,
                            selectedScope,
                            progress);
                if (incrementalWork != null && "SHIPMENT".equals(selectedScope)) {
                    progress.accept("正在自动复核已补齐资料的历史发货单");
                    if (shipmentRecoveryReview != null)
                        shipmentRecoveryReview.reconsider(caller.tenantId(), task.connectorId(), Instant.now());
                    retryPending(caller, task, started.runId(), "SHIPMENT", null, counts, progress,
                            employeeCache, customerRegionCache, sourceOrderLocks);
                }
                if (selectedScope == null || "RECEIPT".equals(selectedScope))
                    syncReceipts(
                            caller,
                            task,
                            started.runId(),
                            window,
                            pageSize,
                            pageLimit,
                            counts,
                            progress);
                if (selectedScope == null || "PAYMENT".equals(selectedScope))
                    syncPayments(
                            caller,
                            task,
                            started.runId(),
                            window,
                            pageSize,
                            pageLimit,
                            counts,
                            progress);
            } else {
                counts.fetched = 1;
                counts.add(
                        projectReplayTarget(
                                caller,
                                task,
                                started.runId(),
                                replayTarget,
                                employeeCache,
                                customerRegionCache,
                                sourceOrderLocks));
            }

            if (voucherBackfillEnabled && !paymentStatusOnly(caller)
                    && replayTarget == null
                    && (selectedScope == null || "PAYMENT".equals(selectedScope))) {
                try {
                    var repaired = backfillVouchers(caller, taskId, 20, progress);
                    store.recordSyncLog(
                            caller.tenantId(),
                            taskId,
                            started.runId(),
                            "INFO",
                            repaired.message(),
                            null);
                } catch (RuntimeException error) {
                    store.recordSyncLog(
                            caller.tenantId(),
                            taskId,
                            started.runId(),
                            "WARN",
                            "缺图补查暂未完成，下次继续",
                            "DHB_VOUCHER_BACKFILL_PENDING");
                }
            }

            boolean durable =
                    incrementalWork != null && !paymentStatusOnly(caller)
                            && replayTarget == null
                            && Set.of("SALES_ORDER", "RECEIPT", "PAYMENT", "SHIPMENT", "SHIPMENT_LOGISTICS")
                                    .contains(selectedScope == null ? "" : selectedScope);
            long remaining =
                    incrementalWork != null && replayTarget == null && selectedScope == null
                            ? List.of("SALES_ORDER", "RECEIPT", "PAYMENT").stream()
                                    .mapToLong(
                                            type ->
                                                    incrementalWork.pendingCount(
                                                            caller.tenantId(),
                                                            task.connectorId(),
                                                            type))
                                    .sum()
                            : durable
                                    ? incrementalWork.pendingCount(
                                            caller.tenantId(), task.connectorId(), selectedScope)
                                    : 0;
            String status = remaining > 0 ? "PARTIAL" : counts.status();
            String errorCode =
                    counts.rejected == 0
                            ? null
                            : replayTarget == null
                                    ? "DHB_ORDER_PROJECTION_PARTIAL"
                                    : "DHB_ORDER_REPLAY_PARTIAL";
            String errorMessage =
                    counts.rejected == 0
                            ? null
                            : replayTarget == null
                                    ? "部分订货宝单据未处理，请先同步或核对原销售单、客户及商品资料，再重试未完成的单据"
                                    : "订货宝单据重试未完成，请核对未完成原因后重试";
            if (counts.logisticsPreserved > 0)
                errorMessage = counts.logisticsPreserved + "张销售发货的物流已保存，已出库发货；部分资料关联或库存台账待补齐，请按单核对";
            if ((durable || remaining > 0)
                    && (remaining > 0 || counts.rejected > 0 || counts.review > 0)) {
                // 到这里列表已完整读取且每项已可靠保存。业务待处理不能误称全部成功。
                status = "PARTIAL";
                errorCode = "DHB_DURABLE_PROJECTION_PENDING";
                errorMessage = "SHIPMENT_LOGISTICS".equals(selectedScope)
                        ? "发货资料已扫描，仍有 " + remaining + " 张等待补齐快递单号或核对销售订单，下次继续检查"
                        :
                        (counts.logisticsPreserved > 0
                                        ? counts.logisticsPreserved + "张销售发货的物流已保存；"
                                        : "来源已保存；")
                                + "仍有 "
                                + remaining
                                + " 条单据待处理；缺少资料的请手工补录，再按原单号继续关联";
            }
            long pendingCount =
                    durable || remaining > 0
                            ? Math.max(remaining, counts.rejected + counts.review)
                            : counts.rejected;
            store.recordSyncLog(
                    caller.tenantId(),
                    taskId,
                    started.runId(),
                    counts.rejected == 0 ? "INFO" : "WARN",
                    (replayTarget == null ? "订货宝订单同步结束 " : "订货宝单对象重放结束 ")
                            + "status="
                            + status
                            + " fetched="
                            + counts.fetched
                            + " accepted="
                            + counts.accepted
                            + " duplicate="
                            + counts.duplicate
                            + " review="
                            + counts.review
                            + " rejected="
                            + counts.rejected,
                    errorCode);
            store.finishRun(
                    caller.tenantId(),
                    caller.userId(),
                    taskId,
                    started.runId(),
                    windowFrom,
                    selectedScope == null ? windowTo : null,
                    status,
                    counts.fetched,
                    counts.accepted,
                    counts.duplicate,
                    pendingCount,
                    windowTo == null ? null : windowTo.toString(),
                    errorCode,
                    errorMessage);
            return new SyncRunView(
                    started.runId(),
                    taskId,
                    status,
                    windowFrom,
                    windowTo,
                    counts.fetched,
                    counts.accepted,
                    counts.duplicate,
                    pendingCount,
                    counts.created,
                    counts.changed,
                    counts.repaired,
                    errorCode,
                    errorMessage);
        } catch (RuntimeException error) {
            String errorCode = "DHB_SYNC_FAILED";
            String errorMessage = safeMessage(error);
            try {
                store.recordSyncLog(
                        caller.tenantId(),
                        taskId,
                        started.runId(),
                        "ERROR",
                        "订货宝订单同步失败：" + errorMessage,
                        errorCode);
            } catch (RuntimeException logError) {
                log.error(
                        "订货宝同步失败后无法写入失败日志 tenantId={} taskId={} runId={}",
                        caller.tenantId(),
                        taskId,
                        started.runId(),
                        logError);
            }
            // 失败日志可能使用了断开的连接；仍须独立尝试结束批次，释放任务运行占位。
            try {
                store.finishRun(
                        caller.tenantId(),
                        caller.userId(),
                        taskId,
                        started.runId(),
                        windowFrom,
                        windowTo,
                        "FAILED",
                        counts.fetched,
                        counts.accepted,
                        counts.duplicate,
                        counts.rejected,
                        null,
                        errorCode,
                        errorMessage);
            } catch (RuntimeException persistError) {
                log.error(
                        "订货宝同步失败后无法写入同步批次 tenantId={} taskId={} runId={}",
                        caller.tenantId(),
                        taskId,
                        started.runId(),
                        persistError);
            }
            throw error;
        } finally {
            shutdownDetailExecutor(detailExecutor);
            MAPPING_LOOKUP_CACHE.remove();
            UNIT_DICTIONARY_SYNC_CACHE.remove();
            DOCUMENT_DEPENDENCIES.remove();
            MANUAL_SHIPMENT_IDS.remove();
        }
    }

    private static String workId(Object value) {
        String id =
                value instanceof OrderSummary o
                        ? firstNonBlank(o.orderNumber(), o.sourceId())
                        : value instanceof Receipt r
                                ? firstNonBlank(r.receiptNumber(), r.sourceId())
                                : value instanceof Payment p
                                        ? firstNonBlank(p.paymentNumber(), p.sourceId())
                                        : value instanceof Shipment s
                                                ? firstNonBlank(s.shipmentNumber(), s.sourceId())
                                                : null;
        return id == null ? "missing-" + fingerprint(WORK_JSON.writeValueAsString(value)) : id;
    }

    private static String fingerprint(String payload) {
        try {
            return java.util.HexFormat.of()
                    .formatHex(
                            java.security.MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            payload.getBytes(
                                                    java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, DhbIncrementalWorkStore.Item> workItems(List<?> values) {
        var items = new LinkedHashMap<String, DhbIncrementalWorkStore.Item>();
        for (var value : values) {
            String payload = WORK_JSON.writeValueAsString(value), id = workId(value);
            Instant updated =
                    value instanceof OrderSummary o
                            ? o.updatedAt()
                            : value instanceof Receipt r
                                    ? r.updatedAt()
                                    : value instanceof Shipment s
                                            ? s.updatedAt()
                                            : ((Payment) value).updatedAt();
            items.put(
                    id,
                    new DhbIncrementalWorkStore.Item(
                            id,
                            fingerprint(
                                    (value instanceof Shipment ? "source-facts-v2:"
                                            : value instanceof Payment ? "payment-status-v2:"
                                            : value instanceof Receipt ? "receipt-state-v2:" : "")
                                            + payload),
                            payload,
                            updated));
        }
        return items;
    }

    private Set<String> stageWork(
            CallerIdentity caller,
            SyncTaskContext task,
            String type,
            Map<String, DhbIncrementalWorkStore.Item> items) {
        return incrementalWork == null
                ? Set.of()
                : incrementalWork.stage(
                        caller.tenantId(),
                        task.connectorId(),
                        type,
                        List.copyOf(items.values()),
                        Instant.now());
    }

    private ProjectionOutcome applyWork(
            CallerIdentity caller,
            SyncTaskContext task,
            String type,
            DhbIncrementalWorkStore.Item item,
            java.util.function.Supplier<ProjectionOutcome> apply) {
        var result = apply.get();
        boolean waitForReview = result == ProjectionOutcome.MANUAL_RECEIPT_REVIEW
                || ("SHIPMENT".equals(type) && MANUAL_SHIPMENT_IDS.get() != null
                        && MANUAL_SHIPMENT_IDS.get().contains(item.id()));
        if (incrementalWork != null && result == ProjectionOutcome.WAIT_RECEIPT) {
            incrementalWork.waitForReceipt(caller.tenantId(), task.connectorId(), item, Instant.now());
        } else if (incrementalWork != null && waitForReview) {
            incrementalWork.waitForManual(
                    caller.tenantId(), task.connectorId(), type, item, Instant.now());
        } else if (incrementalWork != null)
            incrementalWork.complete(
                    caller.tenantId(),
                    task.connectorId(),
                    type,
                    item,
                    result != ProjectionOutcome.REJECTED
                            && result != ProjectionOutcome.REVIEW
                            && result != ProjectionOutcome.LOGISTICS_PRESERVED,
                    Instant.now());
        return result;
    }

    private Set<String> retryPending(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            String type,
            Instant upperBound,
            Counts counts,
            java.util.function.Consumer<String> progress,
            Map<String, EmployeeProjection> employees,
            Map<Long, Optional<String>> regions,
            Map<String, Object> sourceOrderLocks) {
        var pending =
                incrementalWork
                        .pending(caller.tenantId(), task.connectorId(), type, 100, Instant.now())
                        .stream()
                        .filter(
                                i ->
                                        upperBound == null
                                                || i.sourceUpdatedAt() == null
                                                || !i.sourceUpdatedAt().isAfter(upperBound))
                        .toList();
        if (pending.isEmpty()) return Set.of();
        var page =
                new DhbPageProgress(
                        progress, "单笔重试（" + type + "）", 1, pending.size(), 0, pending.size());
        for (var item : pending) {
            if ("SHIPMENT".equals(type) && MANUAL_SHIPMENT_IDS.get() != null)
                MANUAL_SHIPMENT_IDS.get().remove(item.id());
            var outcome =
                    applyWork(
                            caller,
                            task,
                            type,
                            item,
                            () ->
                                    switch (type) {
                                        case "SALES_ORDER" ->
                                                projectOrder(
                                                        caller,
                                                        task,
                                                        runId,
                                                        WORK_JSON.readValue(
                                                                item.payload(), OrderSummary.class),
                                                        employees,
                                                        regions);
                                        case "RECEIPT" ->
                                                projectReceipt(
                                                        caller,
                                                        task,
                                                        runId,
                                                        WORK_JSON.readValue(
                                                                item.payload(), Receipt.class));
                                        case "PAYMENT" ->
                                                retryPayment(
                                                        caller,
                                                        task,
                                                        runId,
                                                        WORK_JSON.readValue(
                                                                item.payload(), Payment.class));
                                        case "SHIPMENT" ->
                                                projectShipment(
                                                        caller,
                                                        task,
                                                        runId,
                                                        WORK_JSON.readValue(
                                                                item.payload(), Shipment.class),
                                                        employees,
                                                        sourceOrderLocks);
                                        case "SHIPMENT_LOGISTICS" ->
                                                projectShipmentLogistics(
                                                        caller, task, runId,
                                                        replayShipmentSummary(item.id()));
                                        default -> throw new IllegalArgumentException("不支持的重试对象");
                                    });
            counts.fetched++;
            counts.add(outcome);
            page.completed(outcome);
        }
        return Set.of("SHIPMENT", "SHIPMENT_LOGISTICS").contains(type)
                ? pending.stream()
                        .map(DhbIncrementalWorkStore.Item::id)
                        .collect(java.util.stream.Collectors.toSet())
                : Set.of();
    }

    private ProjectionOutcome retryPayment(
            CallerIdentity caller, SyncTaskContext task, UUID runId, Payment previous) {
        try {
            return projectPayment(
                    caller,
                    task,
                    runId,
                    refreshPayment(
                            task.connector(),
                            firstNonBlank(previous.paymentNumber(), previous.sourceId()),
                            previous.orderNumber()));
        } catch (RuntimeException error) {
            String paymentNo = firstNonBlank(previous.paymentNumber(), previous.sourceId());
            recordFundPaymentRejected(
                    caller,
                    task,
                    runId,
                    null,
                    paymentNo,
                    "DHB_PAYMENT_REFRESH_FAILED",
                    safeMessage(error),
                    "PROJECTION",
                    Map.of("sourcePaymentNo", paymentNo),
                    Map.of());
            return ProjectionOutcome.REJECTED;
        }
    }

    private Payment refreshPayment(Connector connector, String paymentNo, String orderNumber) {
        // Raw 中的签名链接只作审计；重试重新读取来源，并按付款单号精确匹配。
        for (String status : List.of("pend_receipted", "pend_receipt", "canceled")) {
            PageRequest request = PageRequest.first(DEFAULT_PAGE_SIZE);
            for (int pageNo = 0; pageNo < 100; pageNo++) {
                var page =
                        client.getPayments(
                                connector, new PaymentQuery(request, orderNumber, null, status));
                var matches =
                        page.items().stream()
                                .filter(
                                        p ->
                                                Objects.equals(
                                                        paymentNo,
                                                        firstNonBlank(
                                                                p.paymentNumber(), p.sourceId())))
                                .toList();
                if (matches.size() > 1)
                    throw new IllegalStateException("DHB_PAYMENT_REFRESH_AMBIGUOUS: 来源付款单号不唯一");
                if (matches.size() == 1) return matches.getFirst();
                if (!page.hasNext()) break;
                if (pageNo == 99)
                    throw new IllegalStateException("DHB_PAYMENT_REFRESH_PAGE_LIMIT: 刷新来源尚未读取完毕");
                request = page.nextRequest();
            }
        }
        throw new IllegalStateException("DHB_PAYMENT_REFRESH_MISSING: 未找到来源付款单，保留待重试，不能使用过期附件链接");
    }

    private void ensureProductUnitDictionary(UUID tenantId, UUID taskId, UUID runId) {
        if (dictionaryClient == null) return;
        try {
            Audit audit =
                    syncDictionaryValues(
                            BusinessDictionaryBatchClient.serviceCaller(
                                    "rigour-integration-migration-service",
                                    "DHB_ORDER_DICTIONARY_SYNC",
                                    tenantId),
                            "ORDER",
                            UNIT_DICTIONARY_ITEMS);
            if (audit.unmapped() > 0) {
                store.recordSyncLog(
                        tenantId,
                        taskId,
                        runId,
                        "WARN",
                        "订货宝订单同步单位字典补齐存在未解析项 count="
                                + audit.unmapped()
                                + " issues="
                                + audit.issues(),
                        "DHB_ORDER_DICTIONARY_SYNC_PARTIAL");
            } else {
                store.recordSyncLog(
                        tenantId,
                        taskId,
                        runId,
                        "INFO",
                        "订货宝订单同步单位字典补齐完成 revisions=" + audit.revisions(),
                        null);
            }
        } catch (RuntimeException error) {
            store.recordSyncLog(
                    tenantId,
                    taskId,
                    runId,
                    "WARN",
                    "订货宝订单同步单位字典补齐不可用 reason=" + safeMessage(error),
                    "DHB_ORDER_DICTIONARY_SYNC_UNAVAILABLE");
        }
    }

    private void ensureOrderStatusDictionary(UUID tenantId, UUID taskId, UUID runId) {
        if (dictionaryClient == null) return;
        try {
            Audit audit =
                    syncDictionaryValues(
                            BusinessDictionaryBatchClient.serviceCaller(
                                    "rigour-integration-migration-service",
                                    "DHB_ORDER_DICTIONARY_SYNC",
                                    tenantId),
                            "ORDER",
                            ORDER_STATUS_DICTIONARY_ITEMS);
            if (audit.unmapped() > 0) {
                store.recordSyncLog(
                        tenantId,
                        taskId,
                        runId,
                        "WARN",
                        "订货宝订单状态字典补齐存在未解析项 count=" + audit.unmapped() + " issues=" + audit.issues(),
                        "DHB_ORDER_STATUS_SYNC_PARTIAL");
            } else {
                store.recordSyncLog(
                        tenantId,
                        taskId,
                        runId,
                        "INFO",
                        "订货宝订单状态字典补齐完成 revisions=" + audit.revisions(),
                        null);
            }
        } catch (RuntimeException error) {
            store.recordSyncLog(
                    tenantId,
                    taskId,
                    runId,
                    "WARN",
                    "订货宝订单状态字典补齐不可用 reason=" + safeMessage(error),
                    "DHB_ORDER_STATUS_SYNC_UNAVAILABLE");
        }
    }

    private void syncObservedUnitDictionaries(
            UUID tenantId, UUID taskId, UUID runId, String fieldCode, Map<String, Object> payload) {
        if (dictionaryClient == null) return;
        List<Observation> observations = sourceUnitDictionaryObservations(fieldCode, payload);
        if (observations.isEmpty()) return;
        Set<String> synced = UNIT_DICTIONARY_SYNC_CACHE.get();
        if (synced != null) {
            observations =
                    observations.stream()
                            .filter(
                                    value ->
                                            synced.add(
                                                    value.dictionaryCode()
                                                            + '\0'
                                                            + value.sourceValue()))
                            .toList();
            if (observations.isEmpty()) return;
        }
        try {
            Audit audit =
                    syncDictionaryValues(
                            BusinessDictionaryBatchClient.serviceCaller(
                                    "rigour-integration-migration-service",
                                    "DHB_ORDER_DICTIONARY_SYNC",
                                    tenantId),
                            "ORDER",
                            observations);
            if (audit.unmapped() > 0) {
                store.recordSyncLog(
                        tenantId,
                        taskId,
                        runId,
                        "WARN",
                        "订货宝订单同步发现未解析单位来源值 count=" + audit.unmapped() + " issues=" + audit.issues(),
                        "DHB_ORDER_UNIT_SOURCE_SYNC_PARTIAL");
            }
        } catch (RuntimeException error) {
            store.recordSyncLog(
                    tenantId,
                    taskId,
                    runId,
                    "WARN",
                    "订货宝订单同步单位来源值补齐不可用 reason=" + safeMessage(error),
                    "DHB_ORDER_UNIT_SOURCE_SYNC_UNAVAILABLE");
        }
    }

    private static List<Observation> sourceUnitDictionaryObservations(
            String fieldCode, Map<String, Object> payload) {
        Map<String, Object> content =
                map(payload == null ? null : mapObject(payload.get("detail")));
        List<Map<String, Object>> rows =
                rows(
                        content,
                        "OrderProduct",
                        "OrderProducts",
                        "OrderGoods",
                        "Goods",
                        "Products",
                        "body",
                        "Body",
                        "list",
                        "details");
        if (rows.isEmpty()) return List.of();
        List<Observation> observations = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            addSourceUnitObservation(observations, fieldCode, first(row, SOURCE_UNIT_FIELD_NAMES));
        }
        return List.copyOf(observations);
    }

    private static void addSourceUnitObservation(
            List<Observation> observations, String fieldCode, String sourceUnit) {
        String rawUnit = text(sourceUnit);
        if (rawUnit == null) return;
        observations.add(new Observation("DHB_UNIT", fieldCode, rawUnit, rawUnit));
        String productUnitCode = productUnitCode(rawUnit);
        if (productUnitCode != null) {
            observations.add(new Observation("PRODUCT_UNIT", fieldCode, productUnitCode, rawUnit));
        }
    }

    private ProjectionOutcome projectOrder(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            OrderSummary summary,
            Map<String, EmployeeProjection> employeeCache,
            Map<Long, Optional<String>> customerRegionCache) {
        return projectOrder(caller, task, runId, summary, employeeCache, customerRegionCache, null);
    }

    private ProjectionOutcome projectOrder(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            OrderSummary summary,
            Map<String, EmployeeProjection> employeeCache,
            Map<Long, Optional<String>> customerRegionCache,
            OrderDetail dependencyDetail) {
        String sourceOrderNo =
                firstNonBlank(
                        summary == null ? null : summary.orderNumber(),
                        summary == null ? null : summary.sourceId(),
                        first(
                                map(summary == null ? null : summary.attributes()),
                                "OrderSN",
                                "orders_num"));
        if (blank(sourceOrderNo)) {
            store.recordSyncLog(
                    caller.tenantId(),
                    task.taskId(),
                    runId,
                    "WARN",
                    "订货宝订单缺少订单号，已拒绝投影",
                    "DHB_ORDER_NO_MISSING");
            return ProjectionOutcome.REJECTED;
        }

        RawObjectPersistResult raw = null;
        try {
            String summaryState = inactiveOrderStatus(summary.status(), map(summary.attributes()));
            if (protectHistory(caller)) {
                Instant business =
                        firstInstant(
                                Map.of(),
                                map(summary.attributes()),
                                null,
                                "OrderDate",
                                "order_date");
                if (business == null && summaryState == null)
                    throw new ProjectionRejected(
                            "DHB_ORDER_BUSINESS_TIME_MISSING",
                            "定时同步缺少原下单日期，需核对后处理",
                            "DETAIL",
                            Map.of(),
                            Map.of("sourceOrderNo", sourceOrderNo));
                if (business != null && business.isBefore(HISTORY_CUTOVER)) {
                    var mapped =
                            store.findActiveMapping(
                                    caller.tenantId(),
                                    task.connectorId(),
                                    SOURCE_OBJECT_SALES_ORDER,
                                    sourceOrderNo);
                    // 已关联历史单仍接收金额和状态变化；Order 保留原业务日期和回款凭证。
                    if ((mapped == null || mapped.internalObjectId() == null)
                            && orderProjectionClient
                                    .knownSourceOrders(
                                            orderServiceCaller(caller.tenantId()),
                                            task.connectorId(),
                                            sourceOrderNo)
                                    .isEmpty()) return ProjectionOutcome.DUPLICATE;
                }
            }
            if (summaryState != null) {
                OrderDetail inactiveDetail = null;
                try {
                    inactiveDetail = client.getOrderContent(task.connector(), sourceOrderNo);
                } catch (RuntimeException error) {
                    // 已删除的来源可能无法读取；不能因此漏掉取消状态或清空原归属。
                    store.recordSyncLog(
                            caller.tenantId(),
                            task.taskId(),
                            runId,
                            "WARN",
                            "失效订单详情暂不可读，保留现有归属 orderNo=" + sourceOrderNo,
                            "DHB_INACTIVE_DETAIL_UNAVAILABLE");
                }
                raw =
                        store.persistRawObject(
                                caller.tenantId(),
                                task.connectorId(),
                                runId,
                                "ORDER",
                                sourceOrderNo,
                                summary.updatedAt() == null ? null : summary.updatedAt().toString(),
                                summary.updatedAt(),
                                inactiveDetail == null
                                        ? map(summary.attributes())
                                        : combinedPayload(summary, inactiveDetail),
                                Instant.now());
                return cancelSourceOrder(
                        caller,
                        task,
                        runId,
                        sourceOrderNo,
                        raw,
                        summaryState,
                        summary,
                        inactiveDetail,
                        employeeCache,
                        customerRegionCache);
            }
            OrderDetail detail =
                    dependencyDetail == null
                            ? client.getOrderContent(task.connector(), sourceOrderNo)
                            : dependencyDetail;
            Map<String, Object> payload = combinedPayload(summary, detail);
            raw =
                    store.persistRawObject(
                            caller.tenantId(),
                            task.connectorId(),
                            runId,
                            RAW_OBJECT_ORDER_DETAIL,
                            sourceOrderNo,
                            summary == null || summary.updatedAt() == null
                                    ? null
                                    : summary.updatedAt().toString(),
                            summary == null ? null : summary.updatedAt(),
                            payload,
                            Instant.now());
            String detailState = inactiveOrderStatus(detail.status(), map(detail.attributes()));
            if (detailState != null) {
                return cancelSourceOrder(
                        caller,
                        task,
                        runId,
                        sourceOrderNo,
                        raw,
                        detailState,
                        summary,
                        detail,
                        employeeCache,
                        customerRegionCache);
            }
            // 只有来源明确的零结算额才取消；缺失金额不能默认为零。
            BigDecimal settlement = sourceSettlementAmount(detail, summary);
            if (settlement != null && settlement.signum() == 0) {
                return cancelSourceOrder(
                        caller,
                        task,
                        runId,
                        sourceOrderNo,
                        raw,
                        "CANCELLED",
                        summary,
                        detail,
                        employeeCache,
                        customerRegionCache);
            }
            syncObservedUnitDictionaries(
                    caller.tenantId(), task.taskId(), runId, "orderLine.sourceUnit", payload);
            ExternalObjectMapping existing =
                    store.findActiveMapping(
                            caller.tenantId(),
                            task.connectorId(),
                            SOURCE_OBJECT_SALES_ORDER,
                            sourceOrderNo);
            SalesOrderDetailView current =
                    existing == null || existing.internalObjectId() == null
                            ? null
                            : orderProjectionClient.salesOrder(
                                    orderServiceCaller(caller.tenantId()),
                                    existing.internalObjectId());
            PreparedSalesOrder prepared =
                    prepareSalesOrder(
                            caller.tenantId(),
                            task.connectorId(),
                            sourceOrderNo,
                            summary,
                            detail,
                            employeeCache,
                            current == null
                                    || current.regionCode() == null
                                    || current.regionCode().isBlank(),
                            current == null || blank(current.ownerEmployeeCode()),
                            customerRegionCache);
            var intake =
                    orderProjectionClient.registerSourceOrder(
                            orderServiceCaller(caller.tenantId()),
                            new com.rigour.order.api.v1.model.HistorySyncModels.SourceOrder(
                                    task.connectorId(),
                                    sourceOrderNo,
                                    prepared.command(),
                                    sourceSalesAmount(
                                            detail.attributes(), prepared.command().lines()),
                                    raw.payloadChecksum()));
            if (intake == null) throw new IllegalStateException("历史订单保护接口未返回结果");
            if (!"NEW".equals(intake.state())) {
                if ("UPDATED".equals(intake.state())) {
                    store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
                    resolveProjectionIssues(caller, SOURCE_OBJECT_SALES_ORDER, sourceOrderNo);
                    return ProjectionOutcome.CHANGED;
                }
                if (Set.of("BOUND", "STALE", "MANUAL_PROTECTED").contains(intake.state())) {
                    store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
                    resolveProjectionIssues(caller, SOURCE_OBJECT_SALES_ORDER, sourceOrderNo);
                    return ProjectionOutcome.DUPLICATE;
                }
                // 9/4 前的订货宝订单以飞书历史订单为主体（需求文档 9.2）：这里只登记来源、
                // 等待门店在"门店历史关联与回款核对"里关联，绝不新建/覆盖订单主体。
                // 这是稳定的业务等待态，重试不会改变结果，因此记录待核对但不阻塞增量游标推进。
                recordRejected(
                        caller,
                        task,
                        runId,
                        raw,
                        sourceOrderNo,
                        "DHB_HISTORY_" + intake.state(),
                        intake.reason() == null ? "来源订单需门店核对" : intake.reason(),
                        "MAPPING",
                        Map.of("required", "历史关联或新单确认"),
                        Map.of("sourceOrderNo", sourceOrderNo));
                return ProjectionOutcome.REVIEW;
            }
            // 只有运维明确把来源状态置为 NEW 的历史单才允许暂存为订货宝新单；
            // 这一步不会删除或覆盖原飞书订单，后续仍需单独处理替换关系。
            PreparedSalesOrder projection = stagedHistoricalDate(prepared, intake.state());
            if (current != null && "FEISHU".equalsIgnoreCase(current.sourceSystemCode()))
                throw new IllegalStateException("飞书历史订单不能通过订货宝整单更新");
            if (existing != null
                    && existing.internalObjectId() != null
                    && Objects.equals(existing.payloadChecksum(), raw.payloadChecksum())
                    && projectionComplete(current, projection.command(), projection.cancelled())) {
                store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
                resolveProjectionIssues(caller, SOURCE_OBJECT_SALES_ORDER, sourceOrderNo);
                store.recordSyncLog(
                        caller.tenantId(),
                        task.taskId(),
                        runId,
                        "DEBUG",
                        "订货宝订单未变化，跳过业务投影 orderNo=" + sourceOrderNo,
                        null);
                return ProjectionOutcome.DUPLICATE;
            }

            SalesOrderDetailView projected =
                    upsertSalesOrder(caller.tenantId(), existing, current, projection);
            if (projection.regionFromCustomer()) {
                store.recordSyncLog(
                        caller.tenantId(),
                        task.taskId(),
                        runId,
                        "INFO",
                        "订单按系统客户归属地区入账 orderNo="
                                + sourceOrderNo
                                + " regionCode="
                                + projection.command().regionCode(),
                        "DHB_ORDER_REGION_FROM_CUSTOMER");
            }
            store.upsertExternalObjectMapping(
                    caller.tenantId(),
                    caller.userId(),
                    new ExternalObjectMappingWrite(
                            task.connectorId(),
                            SOURCE_OBJECT_SALES_ORDER,
                            sourceOrderNo,
                            sourceOrderNo,
                            "ORDER",
                            "SALES_ORDER",
                            projected.id(),
                            projected.orderNo(),
                            "ACTIVE",
                            runId,
                            Instant.now(),
                            raw.payloadChecksum(),
                            null,
                            "订货宝订单已投影到自研销售订单"));
            store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
            resolveProjectionIssues(caller, SOURCE_OBJECT_SALES_ORDER, sourceOrderNo);
            store.recordSyncLog(
                    caller.tenantId(),
                    task.taskId(),
                    runId,
                    "INFO",
                    "订货宝订单已投影到Order销售订单 sourceOrderNo="
                            + sourceOrderNo
                            + " salesOrderNo="
                            + projected.orderNo(),
                    null);
            return current == null ? ProjectionOutcome.CREATED : ProjectionOutcome.CHANGED;
        } catch (ProjectionRejected rejected) {
            recordRejected(
                    caller,
                    task,
                    runId,
                    raw,
                    sourceOrderNo,
                    rejected.code(),
                    rejected.getMessage(),
                    rejected.checkType(),
                    rejected.expected(),
                    rejected.actual());
            if (dependencyDetail != null) throw rejected;
            return ProjectionOutcome.REJECTED;
        } catch (RuntimeException error) {
            recordRejected(
                    caller,
                    task,
                    runId,
                    raw,
                    sourceOrderNo,
                    "DHB_ORDER_PROJECTION_FAILED",
                    safeMessage(error),
                    "PROJECTION",
                    Map.of("sourceOrderNo", sourceOrderNo),
                    Map.of("error", safeMessage(error)));
            if (dependencyDetail != null) throw error;
            return ProjectionOutcome.REJECTED;
        }
    }

    private ProjectionOutcome cancelSourceOrder(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            String sourceOrderNo,
            RawObjectPersistResult raw,
            String status,
            OrderSummary summary,
            OrderDetail detail,
            Map<String, EmployeeProjection> employeeCache,
            Map<Long, Optional<String>> customerRegionCache) {
        Map<String, Object> content = map(detail == null ? null : detail.attributes());
        Map<String, Object> list = map(summary.attributes());
        BigDecimal amount = sourceSettlementAmount(detail, summary);
        boolean zeroSettlement = amount != null && amount.signum() == 0;
        List<SalesOrderLineCommand> originalLines = null;
        if (zeroSettlement) {
            amount = decimal(firstObject(content, "OrderTotal"));
            var sourceLines = rows(content, "OrderProduct", "OrderProducts", "OrderGoods", "Goods", "Products", "list", "body");
            var giftLineIds = sourceLines.stream().filter(row -> "g".equalsIgnoreCase(first(row, "conType")))
                    .map(row -> first(row, "orders_list_id", "OrdersListId", "OrderProductId", "id", "Id", "ID"))
                    .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet());
            if (!sourceLines.isEmpty()) {
                originalLines = salesOrderLines(caller.tenantId(), task.connectorId(), sourceOrderNo, content).stream()
                        .map(line -> new SalesOrderLineCommand(line.productId(), line.productVariantId(),
                                line.productCodeSnapshot(), line.skuCodeSnapshot(), line.productNameSnapshot(),
                                line.specificationSnapshot(), line.unitCode(), line.quantity(),
                                giftLineIds.contains(line.sourceLineId()) ? BigDecimal.ZERO : line.unitPrice(),
                                null, BigDecimal.ZERO, line.remark(), line.sourceLineId())).toList();
            }
        }
        var result =
                orderProjectionClient.cancelSourceOrder(
                        orderServiceCaller(caller.tenantId()),
                        new com.rigour.order.api.v1.model.HistorySyncModels.CancelSourceOrder(
                                task.connectorId(),
                                sourceOrderNo,
                                status,
                                firstInstant(
                                        content,
                                        list,
                                        summary.createdAt(),
                                        "OrderDate",
                                        "order_date",
                                        "createdAt"),
                                amount,
                                first(
                                        content,
                                        list,
                                        "ClientName",
                                        "ClientCompanyName",
                                        "clientName",
                                        "customerName"),
                                summary.updatedAt(),
                                cancelledAttribution(
                                        caller.tenantId(),
                                        task.connectorId(),
                                        sourceOrderNo,
                                        content,
                                        list,
                                        employeeCache,
                                        customerRegionCache),
                                new com.rigour.order.api.v1.model.HistorySyncModels
                                        .SourceLifecycleEvidence(
                                        first(content, list, "CancelUserID", "DeleteUserID"),
                                        first(content, list, "CancelUserName", "DeleteUserName"),
                                        firstInstant(
                                                content, list, null, "CancelTime", "DeleteTime"),
                                        zeroSettlement ? "订货宝特批后成单价为零，按已确认规则取消并保留原金额及商品" : "订货宝明确返回失效状态"),
                                originalLines));
        if (result == null) throw new IllegalStateException("来源取消接口未返回结果");
        if (!Set.of("CANCELLED", "DELETED", "STALE", "MANUAL_PROTECTED").contains(result.state())) {
            recordRejected(
                    caller,
                    task,
                    runId,
                    raw,
                    sourceOrderNo,
                    "DHB_CANCELLATION_REVIEW",
                    result.reason(),
                    "MAPPING",
                    Map.of("required", "取消部分核对"),
                    Map.of("sourceOrderNo", sourceOrderNo));
            return ProjectionOutcome.REVIEW;
        }
        store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
        resolveProjectionIssues(caller, SOURCE_OBJECT_SALES_ORDER, sourceOrderNo);
        store.recordSyncLog(
                caller.tenantId(),
                task.taskId(),
                runId,
                "INFO",
                "订货宝失效订单已保留并排除统计 sourceOrderNo=" + sourceOrderNo,
                null);
        return ProjectionOutcome.CHANGED;
    }

    /** 仅对明确标记为 NEW 的历史来源应用 8 月 31 日兜底业务日期。 HISTORY_PENDING/BOUND 仍保持历史保护流程，避免误把待核对来源投影成新单。 */
    private static PreparedSalesOrder stagedHistoricalDate(
            PreparedSalesOrder prepared, String intakeState) {
        if (!"NEW".equals(intakeState)
                || prepared == null
                || prepared.command() == null
                || prepared.command().orderDate() == null
                || !prepared.command().orderDate().isBefore(HISTORY_CUTOVER)) {
            return prepared;
        }
        return new PreparedSalesOrder(
                prepared.sourceOrderNo(),
                prepared.sourceStatus(),
                withOrderDate(prepared.command(), HISTORICAL_STAGED_BUSINESS_DATE),
                prepared.cancelled(),
                prepared.regionFromCustomer());
    }

    private void syncReceipts(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            Window window,
            int pageSize,
            int pageLimit,
            Counts counts,
            java.util.function.Consumer<String> progress) {
        for (String sourceStatus : List.of("pend_receipt", "pend_receipted", "canceled")) {
            PageRequest pageRequest = PageRequest.first(pageSize);
            int pages = 0;
            while (true) {
                Page<Receipt> page =
                        client.getReceipts(
                                task.connector(),
                                new ReceiptQuery(
                                        pageRequest,
                                        null,
                                        null,
                                        window == null ? null : window.from(),
                                        sourceStatus));
                pages++;
                counts.fetched += page.items().size();
                var selected =
                        page.items().stream()
                                .filter(
                                        receipt ->
                                                receipt.updatedAt() == null
                                                        || window == null
                                                        || window.to() == null
                                                        || !receipt.updatedAt()
                                                                .isAfter(window.to()))
                                .toList();
                var items = workItems(selected);
                var applied = stageWork(caller, task, "RECEIPT", items);
                var pageProgress =
                        selected.isEmpty()
                                ? null
                                : new DhbPageProgress(
                                        progress,
                                        "收款（" + sourceStatus + "）",
                                        pages,
                                        selected.size(),
                                        page.request().begin(),
                                        page.total());
                for (Receipt receipt : selected) {
                    // 来源接口仅支持更新时间下限；本地补上上限，不能把范围以后的款提前纳入本批。
                    if (receipt.updatedAt() != null
                            && window != null
                            && window.to() != null
                            && receipt.updatedAt().isAfter(window.to())) continue;
                    var item = items.get(workId(receipt));
                    var outcome =
                            applied.contains(item.id())
                                    ? ProjectionOutcome.DUPLICATE
                                    : applyWork(
                                            caller,
                                            task,
                                            "RECEIPT",
                                            item,
                                            () -> projectReceipt(caller, task, runId, receipt));
                    counts.add(outcome);
                    pageProgress.completed(outcome);
                }
                progress.accept(
                        "收款第 "
                                + pages
                                + " 页已处理（"
                                + sourceStatus
                                + "）；当前窗口累计读取 "
                                + counts.fetched
                                + " 条");
                if (page.hasNext() && pages >= pageLimit)
                    throw new IllegalStateException(
                            "DHB_PAGE_LIMIT_REACHED: 分页未读取完毕，未推进游标，请缩小时间范围");
                if (!page.hasNext()) {
                    break;
                }
                pageRequest = page.nextRequest();
            }
        }
    }

    private void syncPayments(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            Window window,
            int pageSize,
            int pageLimit,
            Counts counts,
            java.util.function.Consumer<String> progress) {
        for (String sourceStatus : List.of("pend_receipted", "pend_receipt", "canceled")) {
            PageRequest pageRequest = PageRequest.first(pageSize);
            int pages = 0;
            while (true) {
                Page<Payment> page =
                        client.getPayments(
                                task.connector(),
                                new PaymentQuery(
                                        pageRequest, null, timeWindow(window), sourceStatus));
                pages++;
                counts.fetched += page.items().size();
                var items = workItems(page.items());
                var applied = paymentStatusOnly(caller) ? Set.<String>of() : stageWork(caller, task, "PAYMENT", items);
                for (Payment payment : page.items()) {
                    var item = items.get(workId(payment));
                    if (paymentStatusOnly(caller)) {
                        counts.add(projectPayment(caller, task, runId, payment));
                        continue;
                    }
                    counts.add(
                            applied.contains(item.id())
                                    ? ProjectionOutcome.DUPLICATE
                                    : applyWork(
                                            caller,
                                            task,
                                            "PAYMENT",
                                            item,
                                            () -> projectPayment(caller, task, runId, payment)));
                }
                progress.accept("付款第 " + pages + " 页已处理；当前窗口已读取 " + counts.fetched + " 条");
                if (page.hasNext() && pages >= pageLimit)
                    throw new IllegalStateException(
                            "DHB_PAGE_LIMIT_REACHED: 分页未读取完毕，未推进游标，请缩小时间范围");
                if (!page.hasNext()) {
                    break;
                }
                pageRequest = page.nextRequest();
            }
        }
    }

    private void syncTransferOrders(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            Window window,
            int pageSize,
            int pageLimit,
            Counts counts,
            Map<String, EmployeeProjection> employeeCache,
            ExecutorService detailExecutor) {
        PageRequest pageRequest = PageRequest.first(pageSize);
        int pages = 0;
        try {
            while (true) {
                Page<TransferOrder> page =
                        client.getTransferOrders(
                                task.connector(),
                                new TransferOrderQuery(
                                        pageRequest,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null,
                                        timeWindow(window)));
                pages++;
                counts.fetched += page.items().size();
                counts.addAll(
                        projectDetails(
                                detailExecutor,
                                "transfer-order-detail",
                                page.items(),
                                transfer ->
                                        projectTransferOrder(
                                                caller, task, runId, transfer, employeeCache)));
                if (page.hasNext() && pages >= pageLimit)
                    throw new IllegalStateException(
                            "DHB_PAGE_LIMIT_REACHED: 分页未读取完毕，未推进游标，请缩小时间范围");
                if (!page.hasNext()) {
                    break;
                }
                pageRequest = page.nextRequest();
            }
        } catch (RuntimeException error) {
            counts.rejected++;
            String message = "订货宝调拨主单补全不可用，已保留正式API同步但本次不能保证调拨完整：" + safeMessage(error);
            store.recordReconciliationCase(
                    caller.tenantId(),
                    caller.userId(),
                    new ReconciliationCaseWrite(
                            runId,
                            SOURCE_OBJECT_ERP_TRANSFER_ORDER,
                            "DHB_ADMIN_TRANSFERS",
                            "SOURCE_AVAILABILITY",
                            Map.of("required", "DHB admin transfers read source"),
                            Map.of("error", safeMessage(error)),
                            "ERROR",
                            message));
            store.recordSyncLog(
                    caller.tenantId(),
                    task.taskId(),
                    runId,
                    "WARN",
                    message,
                    "DHB_TRANSFER_MASTER_SOURCE_UNAVAILABLE");
        }
    }

    private ProjectionOutcome projectTransferOrder(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            TransferOrder summary,
            Map<String, EmployeeProjection> employeeCache) {
        Map<String, Object> summaryAttributes = map(summary == null ? null : summary.attributes());
        String sourceTransferId =
                firstNonBlank(
                        summary == null ? null : summary.sourceId(),
                        first(summaryAttributes, "transfer_id", "id"),
                        summary == null ? null : summary.transferNumber());
        String summaryTransferNo =
                firstNonBlank(
                        summary == null ? null : summary.transferNumber(),
                        first(summaryAttributes, "transfer_num", "transferNo", "transfer_no"),
                        sourceTransferId);
        if (blank(sourceTransferId) && blank(summaryTransferNo)) {
            store.recordSyncLog(
                    caller.tenantId(),
                    task.taskId(),
                    runId,
                    "WARN",
                    "订货宝调拨单缺少单号，已拒绝投影",
                    "DHB_TRANSFER_NO_MISSING");
            return ProjectionOutcome.REJECTED;
        }

        RawObjectPersistResult raw = null;
        String sourceTransferNo = summaryTransferNo;
        try {
            TransferOrder detail =
                    client.getTransferOrder(
                            task.connector(), firstNonBlank(sourceTransferId, summaryTransferNo));
            sourceTransferNo =
                    firstNonBlank(
                            detail == null ? null : detail.transferNumber(),
                            summaryTransferNo,
                            detail == null ? null : detail.sourceId(),
                            sourceTransferId);
            if (blank(sourceTransferNo)) {
                throw new ProjectionRejected(
                        "DHB_TRANSFER_NO_MISSING",
                        "订货宝调拨单缺少单号，不能生成ERP调拨单",
                        "DETAIL",
                        Map.of("required", "transferNumber"),
                        Map.of("sourceTransferId", sourceTransferId));
            }
            Map<String, Object> payload = combinedTransferPayload(summary, detail);
            Instant sourceUpdatedAt =
                    firstNonNull(
                            detail == null ? null : detail.reviewedAt(),
                            detail == null ? null : detail.createdAt(),
                            summary == null ? null : summary.reviewedAt(),
                            summary == null ? null : summary.createdAt());
            raw =
                    store.persistRawObject(
                            caller.tenantId(),
                            task.connectorId(),
                            runId,
                            RAW_OBJECT_TRANSFER_ORDER,
                            sourceTransferNo,
                            sourceUpdatedAt == null ? null : sourceUpdatedAt.toString(),
                            sourceUpdatedAt,
                            payload,
                            Instant.now());
            syncObservedUnitDictionaries(
                    caller.tenantId(), task.taskId(), runId, "transferLine.sourceUnit", payload);
            ExternalObjectMapping existing =
                    store.findActiveMapping(
                            caller.tenantId(),
                            task.connectorId(),
                            SOURCE_OBJECT_ERP_TRANSFER_ORDER,
                            sourceTransferNo);
            if (existing == null) {
                existing = legacyTransferMapping(caller, task, detail);
            }
            PreparedTransferOrder prepared =
                    prepareTransferOrder(
                            caller.tenantId(),
                            task.connectorId(),
                            sourceTransferNo,
                            detail,
                            payload,
                            employeeCache);
            ProjectedTransferOrder projected =
                    projectExternalTransferOrder(caller, task, runId, raw, existing, prepared);
            boolean changed = !projected.duplicate();
            for (TransferStockOutVoucher voucher : detail.stockOutVouchers()) {
                if (Boolean.TRUE.equals(voucher.cancelled())) {
                    continue;
                }
                String sourceVoucherNo = firstNonBlank(voucher.voucherNumber(), voucher.sourceId());
                ProjectedTransferStockOut stockOut =
                        projectExternalTransferStockOut(
                                caller,
                                task,
                                runId,
                                raw,
                                blank(sourceVoucherNo)
                                        ? null
                                        : store.findActiveMapping(
                                                caller.tenantId(),
                                                task.connectorId(),
                                                SOURCE_OBJECT_ERP_STOCK_OUT,
                                                sourceVoucherNo),
                                prepareTransferStockOutFromTransfer(
                                        caller.tenantId(),
                                        task.connectorId(),
                                        prepared,
                                        projected,
                                        voucher));
                changed = changed || !stockOut.duplicate();
            }
            for (TransferStockInVoucher voucher : detail.stockInVouchers()) {
                if (Boolean.TRUE.equals(voucher.cancelled())) {
                    continue;
                }
                String sourceVoucherNo = firstNonBlank(voucher.voucherNumber(), voucher.sourceId());
                ProjectedTransferStockIn stockIn =
                        projectExternalTransferStockIn(
                                caller,
                                task,
                                runId,
                                raw,
                                blank(sourceVoucherNo)
                                        ? null
                                        : store.findActiveMapping(
                                                caller.tenantId(),
                                                task.connectorId(),
                                                SOURCE_OBJECT_ERP_STOCK_IN,
                                                sourceVoucherNo),
                                prepareTransferStockInFromTransfer(prepared, projected, voucher));
                changed = changed || !stockIn.duplicate();
            }
            store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
            store.recordSyncLog(
                    caller.tenantId(),
                    task.taskId(),
                    runId,
                    "INFO",
                    "订货宝调拨单已投影到ERP sourceTransferNo="
                            + sourceTransferNo
                            + " transferNo="
                            + projected.transferNo()
                            + " stockOutVouchers="
                            + detail.stockOutVouchers().size()
                            + " stockInVouchers="
                            + detail.stockInVouchers().size(),
                    null);
            return changed ? ProjectionOutcome.ACCEPTED : ProjectionOutcome.DUPLICATE;
        } catch (ProjectionRejected rejected) {
            recordRejected(
                    caller,
                    task,
                    runId,
                    raw,
                    SOURCE_OBJECT_ERP_TRANSFER_ORDER,
                    sourceTransferNo,
                    rejected.code(),
                    rejected.getMessage(),
                    rejected.checkType(),
                    rejected.expected(),
                    rejected.actual());
            return ProjectionOutcome.REJECTED;
        } catch (RuntimeException error) {
            recordRejected(
                    caller,
                    task,
                    runId,
                    raw,
                    SOURCE_OBJECT_ERP_TRANSFER_ORDER,
                    sourceTransferNo,
                    "DHB_TRANSFER_PROJECTION_FAILED",
                    safeMessage(error),
                    "PROJECTION",
                    Map.of("sourceTransferNo", safeValue(sourceTransferNo)),
                    Map.of("error", safeMessage(error)));
            return ProjectionOutcome.REJECTED;
        }
    }

    private void syncShipments(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            Window window,
            int pageSize,
            int pageLimit,
            Counts counts,
            Map<String, EmployeeProjection> employeeCache,
            Map<String, Object> sourceOrderLocks,
            ExecutorService detailExecutor,
            Set<String> retried,
            String scope,
            java.util.function.Consumer<String> progress) {
        Set<String> seen = new java.util.HashSet<>(retried);
        boolean logisticsOnly = "SHIPMENT_LOGISTICS".equals(scope);
        // 接口默认只返回未下载单。显式覆盖两种状态，按更新时间增量回查历史发货变更。
        for (String downloaded : List.of("F", "T")) {
            PageRequest pageRequest = PageRequest.first(pageSize);
            int pages = 0;
            while (true) {
                progress.accept("正在读取发货资料，第 " + (pages + 1) + " 页，累计已读取 " + counts.fetched + " 张");
                Page<Shipment> page =
                        client.getShipments(
                                task.connector(),
                                new ShipmentQuery(
                                        pageRequest,
                                        null,
                                        downloaded,
                                        logisticsOnly ? "10" : null,
                                        null,
                                        timeWindow(window),
                                        null,
                                        null,
                                        null));
                pages++;
                var unique =
                        page.items().stream()
                                .filter(
                                        row ->
                                                seen.add(
                                                        firstNonBlank(
                                                                row.shipmentNumber(),
                                                                row.sourceId())))
                                .toList();
                counts.fetched += unique.size();
                var items = workItems(unique);
                var skip = stageWork(caller, task, scope, items);
                counts.duplicate +=
                        unique.stream().filter(row -> skip.contains(workId(row))).count();
                counts.addAll(
                        projectDetails(
                                detailExecutor,
                                "shipment-detail",
                                unique.stream().filter(row -> !skip.contains(workId(row))).toList(),
                                shipment ->
                                        applyWork(
                                                caller,
                                                task,
                                                scope,
                                                items.get(workId(shipment)),
                                                () ->
                                                        logisticsOnly
                                                                ? projectShipmentLogistics(caller, task, runId, shipment)
                                                                : projectShipment(
                                                                caller,
                                                                task,
                                                                runId,
                                                                shipment,
                                                                employeeCache,
                                                                sourceOrderLocks))));
                progress.accept("已读取 " + counts.fetched + " 张发货资料，继续核对来源关联");
                if (page.hasNext() && pages >= pageLimit)
                    throw new IllegalStateException(
                            "DHB_PAGE_LIMIT_REACHED: 分页未读取完毕，未推进游标，请缩小时间范围");
                if (!page.hasNext()) break;
                pageRequest = page.nextRequest();
            }
        }
    }

    private ProjectionOutcome projectShipmentLogistics(
            CallerIdentity caller, SyncTaskContext task, UUID runId, Shipment summary) {
        String no = workId(summary);
        try {
            var detail = client.getShipmentContent(task.connector(), no);
            var payload = combinedShipmentPayload(summary, detail);
            if (!"SALES".equals(stockOutTypeCode(summary, payload))) return ProjectionOutcome.DUPLICATE;
            var facts = DhbShipmentSourceMapper.command(task.connectorId(), no, summary, payload);
            var sourceCaller = orderServiceCaller(caller.tenantId());
            orderProjectionClient.saveShipmentSnapshot(sourceCaller, facts);
            if (!Set.of("SHIPPED", "SIGNED").contains(facts.statusCode()))
                return ProjectionOutcome.DUPLICATE;
            if (blank(facts.trackingNo())
                    && !com.rigour.order.api.v1.model.ShipmentTransportModels.Command
                            .immediateDeliveryCarrier(facts.logisticsCompany()))
                return DhbShipmentTransportMapper.awaitingThirdPartyTracking(payload)
                        ? ProjectionOutcome.REVIEW : ProjectionOutcome.DUPLICATE;
            String orderNo = shipmentSourceOrderNo(summary, payload);
            if (blank(orderNo) || facts.shipTime() == null) return ProjectionOutcome.REVIEW;
            var mapping = store.findActiveMapping(
                    caller.tenantId(), task.connectorId(), SOURCE_OBJECT_SALES_ORDER, orderNo);
            Long orderId = mapping == null || mapping.internalObjectId() == null
                    ? orderProjectionClient.historicalShipmentOrder(sourceCaller, task.connectorId(), no, orderNo)
                    : mapping.internalObjectId();
            if (orderId == null) return ProjectionOutcome.REVIEW;
            var order = orderProjectionClient.salesOrder(sourceCaller, orderId);
            if (order == null) return ProjectionOutcome.REVIEW;
            Long warehouse = warehouseId(caller.tenantId(), task.connectorId(), no, summary,
                    DhbShipmentTransportMapper.map(payload.get("detail")),
                    DhbShipmentTransportMapper.map(payload.get("list")));
            var context = new DhbShipmentTransportMapper.ShippingContext(
                    order.id(), warehouse, order.customerCodeSnapshot(), order.regionCode(),
                    facts.shipTime(), facts.logisticsCompany());
            return projectShipmentTransport(caller, task, runId, no, summary, context, payload)
                    ? ProjectionOutcome.ACCEPTED : ProjectionOutcome.REVIEW;
        } catch (RuntimeException error) {
            store.recordSyncLog(
                    caller.tenantId(), task.taskId(), runId, "WARN",
                    "发货物流待重试 shipmentNo=" + no + " " + safeMessage(error),
                    "DHB_SHIPMENT_LOGISTICS_RETRY");
            return ProjectionOutcome.REJECTED;
        }
    }

    private ProjectionOutcome projectReplayTarget(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            ReplayTarget replayTarget,
            Map<String, EmployeeProjection> employeeCache,
            Map<Long, Optional<String>> customerRegionCache,
            Map<String, Object> sourceOrderLocks) {
        var queued =
                incrementalWork != null
                                && Set.of(SOURCE_OBJECT_SALES_SHIPMENT, SOURCE_OBJECT_ERP_STOCK_OUT)
                                        .contains(replayTarget.sourceObjectType())
                        ? incrementalWork.find(
                                caller.tenantId(),
                                task.connectorId(),
                                "SHIPMENT",
                                replayTarget.sourceId())
                        : null;
        var result =
                switch (replayTarget.sourceObjectType()) {
                    case SOURCE_OBJECT_FUND_PAYMENT ->
                            projectPayment(
                                    caller,
                                    task,
                                    runId,
                                    refreshPayment(
                                            task.connector(), replayTarget.sourceId(), null));
                    case SOURCE_OBJECT_SALES_ORDER ->
                            projectOrder(
                                    caller,
                                    task,
                                    runId,
                                    replayOrderSummary(
                                            caller.tenantId(),
                                            task.connectorId(),
                                            replayTarget.sourceId()),
                                    employeeCache,
                                    customerRegionCache);
                    case SOURCE_OBJECT_ERP_STOCK_OUT, SOURCE_OBJECT_SALES_SHIPMENT ->
                            projectShipment(
                                    caller,
                                    task,
                                    runId,
                                    replayShipmentSummary(replayTarget.sourceId()),
                                    employeeCache,
                                    sourceOrderLocks,
                                    replayTarget.sourceObjectType());
                    default ->
                            throw new IllegalArgumentException(
                                    "当前订货宝单对象重放暂不支持 sourceObjectType="
                                            + replayTarget.sourceObjectType());
                };
        if (queued != null) {
            if (MANUAL_SHIPMENT_IDS.get() != null
                    && MANUAL_SHIPMENT_IDS.get().contains(queued.id()))
                incrementalWork.waitForManual(
                        caller.tenantId(), task.connectorId(), "SHIPMENT", queued, Instant.now());
            else
                incrementalWork.complete(
                        caller.tenantId(),
                        task.connectorId(),
                        "SHIPMENT",
                        queued,
                        result != ProjectionOutcome.REJECTED
                                && result != ProjectionOutcome.REVIEW
                                && result != ProjectionOutcome.LOGISTICS_PRESERVED,
                        Instant.now());
        }
        return result;
    }

    private static Shipment replayShipmentSummary(String sourceId) {
        return new Shipment(
                sourceId,
                sourceId,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of("ShipsNum", sourceId));
    }

    /** 单笔历史订单重放从详情接口读取业务字段，仍复用客户/商品映射与历史日期保护。 */
    private OrderSummary replayOrderSummary(UUID tenantId, UUID connectorId, String sourceId) {
        OrderSummary saved = store.findOrderSummary(tenantId, connectorId, sourceId);
        if (saved != null) return saved;
        return new OrderSummary(
                sourceId,
                sourceId,
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of("OrderSN", sourceId));
    }

    private ProjectionOutcome projectShipment(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            Shipment summary,
            Map<String, EmployeeProjection> employeeCache,
            Map<String, Object> sourceOrderLocks) {
        return projectShipment(caller, task, runId, summary, employeeCache, sourceOrderLocks, null);
    }

    private ProjectionOutcome projectShipment(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            Shipment summary,
            Map<String, EmployeeProjection> employeeCache,
            Map<String, Object> sourceOrderLocks,
            String expectedSourceObjectType) {
        String sourceShipmentNo =
                firstNonBlank(
                        summary == null ? null : summary.shipmentNumber(),
                        summary == null ? null : summary.sourceId(),
                        first(
                                map(summary == null ? null : summary.attributes()),
                                "ShipsNum",
                                "ships_num"));
        if (blank(sourceShipmentNo)) {
            store.recordSyncLog(
                    caller.tenantId(),
                    task.taskId(),
                    runId,
                    "WARN",
                    "订货宝发货单缺少单号，已拒绝投影",
                    "DHB_SHIPMENT_NO_MISSING");
            return ProjectionOutcome.REJECTED;
        }

        RawObjectPersistResult raw = null;
        boolean transportPreserved = false;
        String replaySourceObjectType = text(expectedSourceObjectType);
        String rejectedSourceObjectType =
                replaySourceObjectType == null
                        ? SOURCE_OBJECT_SALES_SHIPMENT
                        : replaySourceObjectType;
        try {
            ShipmentDetail detail;
            try {
                detail = client.getShipmentContent(task.connector(), sourceShipmentNo);
            } catch (RuntimeException failed) {
                // 列表事实先留存，详情失败继续保留在原有重试队列中。
                var listPayload = combinedShipmentPayload(summary, null);
                if ("SALES".equals(stockOutTypeCode(summary, listPayload)))
                    orderProjectionClient.saveShipmentSnapshot(
                            orderServiceCaller(caller.tenantId()),
                            DhbShipmentSourceMapper.command(
                                    task.connectorId(), sourceShipmentNo, summary, listPayload));
                throw failed;
            }
            Map<String, Object> payload = combinedShipmentPayload(summary, detail);
            raw =
                    store.persistRawObject(
                            caller.tenantId(),
                            task.connectorId(),
                            runId,
                            RAW_OBJECT_SHIPMENT_DETAIL,
                            sourceShipmentNo,
                            summary == null || summary.updatedAt() == null
                                    ? null
                                    : summary.updatedAt().toString(),
                            summary == null ? null : summary.updatedAt(),
                            payload,
                            Instant.now());
            syncObservedUnitDictionaries(
                    caller.tenantId(), task.taskId(), runId, "shipmentLine.sourceUnit", payload);
            String stockOutTypeCode = stockOutTypeCode(summary, payload);
            if ("SALES".equals(stockOutTypeCode))
                orderProjectionClient.saveShipmentSnapshot(
                        orderServiceCaller(caller.tenantId()),
                        DhbShipmentSourceMapper.command(
                                task.connectorId(), sourceShipmentNo, summary, payload));
            if ("SALES".equals(stockOutTypeCode)) {
                var facts =
                        DhbShipmentSourceMapper.command(
                                task.connectorId(), sourceShipmentNo, summary, payload);
                if (!blank(facts.trackingNo())
                        && facts.shipTime() != null
                        && store.findActiveMapping(
                                        caller.tenantId(),
                                        task.connectorId(),
                                        SOURCE_OBJECT_SALES_ORDER,
                                        facts.sourceOrderNo())
                                == null)
                    transportPreserved =
                            projectShipmentTransport(
                                    caller,
                                    task,
                                    runId,
                                    sourceShipmentNo,
                                    summary,
                                    new DhbShipmentTransportMapper.ShippingContext(
                                            null,
                                            null,
                                            facts.customerCode(),
                                            null,
                                            facts.shipTime(),
                                            facts.logisticsCompany()),
                                    payload);
            }
            if (replaySourceObjectType == null && incrementalWork != null
                    && "SALES".equals(stockOutTypeCode)
                    && incrementalWork
                            .awaitingManual(
                                    caller.tenantId(),
                                    task.connectorId(),
                                    "SHIPMENT",
                                    Set.of(sourceShipmentNo))
                            .contains(sourceShipmentNo)) {
                if (MANUAL_SHIPMENT_IDS.get() != null)
                    MANUAL_SHIPMENT_IDS.get().add(sourceShipmentNo);
                return ProjectionOutcome.LOGISTICS_PRESERVED;
            }
            String actualSourceObjectType = sourceObjectTypeForShipment(stockOutTypeCode);
            if (replaySourceObjectType != null
                    && !replaySourceObjectType.equals(actualSourceObjectType)) {
                throw new ProjectionRejected(
                        "DHB_REPLAY_SOURCE_OBJECT_TYPE_MISMATCH",
                        "订货宝单对象重放来源类型不匹配",
                        "SOURCE_TYPE",
                        Map.of("sourceObjectType", replaySourceObjectType),
                        Map.of(
                                "sourceObjectType",
                                actualSourceObjectType,
                                "sourceShipmentNo",
                                sourceShipmentNo,
                                "stockOutTypeCode",
                                safeValue(stockOutTypeCode)));
            }
            ExternalObjectMapping existingStockOut =
                    store.findActiveMapping(
                            caller.tenantId(),
                            task.connectorId(),
                            SOURCE_OBJECT_ERP_STOCK_OUT,
                            sourceShipmentNo);
            if ("TRANSFER".equals(stockOutTypeCode)) {
                rejectedSourceObjectType = SOURCE_OBJECT_ERP_STOCK_OUT;
                ProjectedTransferStockOut projected =
                        projectExternalTransferStockOut(
                                caller,
                                task,
                                runId,
                                raw,
                                existingStockOut,
                                prepareTransferStockOut(
                                        caller.tenantId(),
                                        task.connectorId(),
                                        sourceShipmentNo,
                                        summary,
                                        detail,
                                        payload,
                                        employeeCache));
                store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
                store.recordSyncLog(
                        caller.tenantId(),
                        task.taskId(),
                        runId,
                        "INFO",
                        "订货宝调拨出库已投影到ERP调拨单和出库单 shipmentNo="
                                + sourceShipmentNo
                                + " transferNo="
                                + projected.transferNo()
                                + " stockOutNo="
                                + projected.stockOutNo(),
                        null);
                return projected.duplicate()
                        ? ProjectionOutcome.DUPLICATE
                        : ProjectionOutcome.ACCEPTED;
            }
            if (!"SALES".equals(stockOutTypeCode)) {
                rejectedSourceObjectType = SOURCE_OBJECT_ERP_STOCK_OUT;
                ProjectedStockOut projected =
                        projectExternalGenericStockOut(
                                caller,
                                task,
                                runId,
                                raw,
                                existingStockOut,
                                prepareGenericStockOut(
                                        caller.tenantId(),
                                        task.connectorId(),
                                        sourceShipmentNo,
                                        stockOutTypeCode,
                                        summary,
                                        detail,
                                        payload));
                store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
                store.recordSyncLog(
                        caller.tenantId(),
                        task.taskId(),
                        runId,
                        "INFO",
                        "订货宝非销售出库已投影到ERP统一出库单 shipmentNo="
                                + sourceShipmentNo
                                + " stockOutTypeCode="
                                + stockOutTypeCode
                                + " stockOutNo="
                                + projected.stockOutNo(),
                        null);
                return projected.duplicate()
                        ? ProjectionOutcome.DUPLICATE
                        : ProjectionOutcome.ACCEPTED;
            }

            // 物流事实只依赖明确的销售原单；不能被仓库/SKU或库存出库校验挡住。
            // 履约投影继续走原有校验，失败时不伪造仓库映射，也不标记整批成功。
            String sourceOrderNo = shipmentSourceOrderNo(summary, payload);
            if (blank(sourceOrderNo)) {
                throw new ProjectionRejected(
                        "DHB_SHIPMENT_ORDER_NO_MISSING",
                        "订货宝发货单缺少来源销售订单号",
                        "MAPPING",
                        Map.of("required", "OrdersNum"),
                        Map.of("sourceShipmentNo", sourceShipmentNo));
            }
            verifyDependencyMayAutoSync(caller.tenantId(), task.connectorId(),
                    List.of(SOURCE_OBJECT_SALES_ORDER), List.of(sourceOrderNo), sourceOrderNo);
            var salesMapping = store.findActiveMapping(
                    caller.tenantId(), task.connectorId(), SOURCE_OBJECT_SALES_ORDER, sourceOrderNo);
            Long historicalOrderId = salesMapping == null || salesMapping.internalObjectId() == null
                    ? orderProjectionClient.historicalShipmentOrder(
                            orderServiceCaller(caller.tenantId()), task.connectorId(), sourceShipmentNo, sourceOrderNo)
                    : null;
            Long salesOrderId = historicalOrderId;
            if (salesOrderId == null) {
                ensureSalesOrderMapping(caller, task, runId, sourceOrderNo, employeeCache, sourceOrderLocks);
                salesMapping = store.findActiveMapping(
                        caller.tenantId(), task.connectorId(), SOURCE_OBJECT_SALES_ORDER, sourceOrderNo);
                salesOrderId = salesMapping == null ? null : salesMapping.internalObjectId();
            }
            if (salesOrderId == null) {
                throw new ProjectionRejected(
                        "DHB_SHIPMENT_ORDER_MAPPING_MISSING",
                        "订货宝发货单找不到对应销售订单映射，需先同步订单",
                        "MAPPING",
                        Map.of("required", "SALES_ORDER mapping"),
                        Map.of("sourceOrderNo", sourceOrderNo));
            }
            SalesOrderDetailView salesOrder;
            try {
                salesOrder =
                        orderProjectionClient.salesOrder(
                                orderServiceCaller(caller.tenantId()),
                                salesOrderId);
            } catch (RestClientResponseException error) {
                // 已删除的映射目标需要复核，不能作为临时故障无限重试或重新创建订单。
                if (error.getStatusCode().value() != 404) throw error;
                salesOrder = null;
            }
            if (salesOrder == null)
                throw new ProjectionRejected(
                        "DHB_SHIPMENT_ORDER_TARGET_MISSING",
                        "订货宝发货单对应的销售订单不存在，需修复订单映射",
                        "MAPPING",
                        Map.of("sourceOrderNo", sourceOrderNo),
                        Map.of("sourceShipmentNo", sourceShipmentNo));
            var content = map(mapObject(payload.get("detail")));
            var shipping =
                    new DhbShipmentTransportMapper.ShippingContext(
                            salesOrder.id(),
                            warehouseId(
                                    caller.tenantId(),
                                    task.connectorId(),
                                    sourceShipmentNo,
                                    summary,
                                    content,
                                    map(mapObject(payload.get("list")))),
                            salesOrder.customerCodeSnapshot(),
                            salesOrder.regionCode(),
                            DhbShipmentSourceMapper.time(
                                    DhbShipmentSourceMapper.value(payload, "ships_date")),
                            summary == null ? null : summary.logisticsName());
            transportPreserved =
                    projectShipmentTransport(
                            caller, task, runId, sourceShipmentNo, summary, shipping, payload);

            ExternalObjectMapping existing =
                    store.findActiveMapping(
                            caller.tenantId(),
                            task.connectorId(),
                            SOURCE_OBJECT_SALES_SHIPMENT,
                            sourceShipmentNo);
            SalesShipmentDetailView current =
                    existing == null || existing.internalObjectId() == null
                            ? null
                            : orderProjectionClient.salesShipment(
                                    orderServiceCaller(caller.tenantId()),
                                    existing.internalObjectId());
            if (existing != null
                    && existing.internalObjectId() != null
                    && existingStockOut != null
                    && existingStockOut.internalObjectId() != null
                    && Objects.equals(existing.payloadChecksum(), raw.payloadChecksum())
                    && shipmentProjectionComplete(current)) {
                store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
                resolveProjectionIssues(caller, SOURCE_OBJECT_SALES_SHIPMENT, sourceShipmentNo);
                store.recordSyncLog(
                        caller.tenantId(),
                        task.taskId(),
                        runId,
                        "DEBUG",
                        "订货宝发货单未变化，跳过业务投影 shipmentNo=" + sourceShipmentNo,
                        null);
                return ProjectionOutcome.DUPLICATE;
            }

            PreparedSalesShipment prepared =
                    prepareSalesShipment(
                            caller.tenantId(),
                            task.connectorId(),
                            sourceShipmentNo,
                            summary,
                            detail,
                            payload,
                            salesOrder,
                            shipping.warehouseId(), historicalOrderId != null);
            ProjectedStockOut projectedStockOut =
                    projectExternalStockOut(
                            caller,
                            task,
                            runId,
                            raw,
                            existingStockOut,
                            prepareSalesStockOut(task.connectorId(), sourceShipmentNo, prepared));
            prepared = prepared.withStockOut(projectedStockOut);
            SalesShipmentDetailView projected =
                    upsertSalesShipment(caller.tenantId(), existing, current, prepared);
            store.upsertExternalObjectMapping(
                    caller.tenantId(),
                    caller.userId(),
                    new ExternalObjectMappingWrite(
                            task.connectorId(),
                            SOURCE_OBJECT_SALES_SHIPMENT,
                            sourceShipmentNo,
                            sourceShipmentNo,
                            "ORDER",
                            "SALES_SHIPMENT",
                            projected.id(),
                            projected.shipmentNo(),
                            "ACTIVE",
                            runId,
                            Instant.now(),
                            raw.payloadChecksum(),
                            null,
                            "订货宝发货单已投影到自研销售发货单"));
            store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
            resolveProjectionIssues(caller, SOURCE_OBJECT_SALES_SHIPMENT, sourceShipmentNo);
            store.recordSyncLog(
                    caller.tenantId(),
                    task.taskId(),
                    runId,
                    "INFO",
                    "订货宝发货单已投影到Order销售发货 shipmentNo="
                            + sourceShipmentNo
                            + " salesShipmentNo="
                            + projected.shipmentNo()
                            + " stockOutNo="
                            + projectedStockOut.stockOutNo(),
                    null);
            return ProjectionOutcome.ACCEPTED;
        } catch (ProjectionRejected rejected) {
            if (MANUAL_SHIPMENT_IDS.get() != null) MANUAL_SHIPMENT_IDS.get().add(sourceShipmentNo);
            recordRejected(
                    caller,
                    task,
                    runId,
                    raw,
                    rejectedSourceObjectType,
                    sourceShipmentNo,
                    rejected.code(),
                    rejected.getMessage(),
                    rejected.checkType(),
                    rejected.expected(),
                    rejected.actual());
            return transportPreserved
                    ? ProjectionOutcome.LOGISTICS_PRESERVED
                    : ProjectionOutcome.REJECTED;
        } catch (RuntimeException error) {
            recordRejected(
                    caller,
                    task,
                    runId,
                    raw,
                    rejectedSourceObjectType,
                    sourceShipmentNo,
                    "DHB_SHIPMENT_PROJECTION_FAILED",
                    safeMessage(error),
                    "PROJECTION",
                    Map.of("sourceShipmentNo", sourceShipmentNo),
                    Map.of("error", safeMessage(error)));
            return transportPreserved
                    ? ProjectionOutcome.LOGISTICS_PRESERVED
                    : ProjectionOutcome.REJECTED;
        }
    }

    private boolean projectShipmentTransport(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            String no,
            Shipment summary,
            DhbShipmentTransportMapper.ShippingContext shipment,
            Map<String, Object> payload) {
        String carrier =
                DhbShipmentTransportMapper.rawValue(payload, "logistics_code", "logistics_name");
        String mode =
                DhbShipmentTransportMapper.rawValue(
                        payload, "distribution_mode_id", "distribution_mode_name");
        String carrierName =
                DhbShipmentTransportMapper.rawValue(payload, "logistics_name", "logistics_name");
        String modeName =
                DhbShipmentTransportMapper.rawValue(
                        payload, "distribution_mode_name", "distribution_mode_name");
        boolean doorDelivery = "送货上门".equals(modeName);
        carrierName = firstNonBlank(carrierName, shipment.carrierName());
        boolean noTracking = DhbShipmentTransportMapper.trackingNumbers(payload, summary).isEmpty();
        boolean employeeCarrier = com.rigour.order.api.v1.model.ShipmentTransportModels.Command
                .immediateDeliveryCarrier(carrierName);
        boolean employeeDelivery = employeeCarrier && noTracking
                && DhbShipmentTransportMapper.trackingNotProvided(payload, summary);
        if (noTracking && !employeeDelivery) return false;
        var observations = new ArrayList<Observation>();
        if (carrier != null && !employeeDelivery)
            observations.add(
                    new Observation(
                            "COST_CARRIER",
                            "shipment.logistics",
                            carrier,
                            carrierName));
        if (mode != null && !doorDelivery && !employeeDelivery)
            observations.add(
                    new Observation(
                            "COST_DELIVERY_MODE",
                            "shipment.deliveryMode",
                            mode,
                            modeName));
        var audit =
                observations.isEmpty()
                        ? null
                        : syncDictionaryValues(
                                BusinessDictionaryBatchClient.serviceCaller(
                                        "rigour-integration-migration-service",
                                        "DHB_SHIPMENT_LOGISTICS",
                                        caller.tenantId()),
                                "DHB_SHIPMENT_LOGISTICS",
                                observations);
        String carrierCode = null, modeCode = null;
        if (audit != null)
            for (var value : audit.resolved()) {
                if ("COST_CARRIER".equals(value.dictionaryCode())
                        && (!doorDelivery || "COST_CARRIER".equals(value.targetDictionaryCode())))
                    carrierCode = value.targetItemCode();
                if ("COST_DELIVERY_MODE".equals(value.dictionaryCode()))
                    modeCode = value.targetItemCode();
            }
        if (doorDelivery) {
            modeCode = DhbShipmentTransportMapper.doorDeliveryMode(carrierName, carrierCode);
            if ("SELF".equals(modeCode)) carrierCode = null;
        }
        if (employeeDelivery) modeCode = "SELF";
        else if (employeeCarrier && "SELF".equals(modeCode)) modeCode = null;
        var command =
                DhbShipmentTransportMapper.command(
                        task.connectorId(), no, summary, shipment, payload, carrierCode, modeCode);
        if (noTracking && !command.employeeImmediateDelivery()) return false;
        var result =
                orderProjectionClient.syncShipmentTransport(
                        orderServiceCaller(caller.tenantId()), command);
        if (result == null) {
            throw new IllegalStateException("发货物流留存未返回处理结果");
        }
        if (result.issue() != null)
            store.recordSyncLog(
                    caller.tenantId(),
                    task.taskId(),
                    runId,
                    "WARN",
                    "发货物流已留存，需核对 shipmentNo=" + no + " " + result.issue(),
                    "DHB_SHIPMENT_LOGISTICS_REVIEW");
        return true;
    }

    private static ProjectionRejected allocationReview(String no) {
        return new ProjectionRejected("DHB_RECEIPT_SOURCE_CHANGED_REVIEW",
                "收款超出应付，未能核实唯一的已确认订单抵扣，请核对资金分配","MAPPING",
                Map.of("required","已确认付款和订单实付一致"),Map.of("sourceReceiptNo",no));
    }

    // 收款单保留原额。订单核销只能采用同单同款的确切付款明细，不能把差额推定为退款或预存款。
    Payment confirmedAllocation(Connector connector,String orderNo,String receiptNo,BigDecimal gross) {
        if (blank(orderNo) || blank(receiptNo) || gross==null) return null;
        var page=client.getPayments(connector,new PaymentQuery(PageRequest.first(DEFAULT_PAGE_SIZE),orderNo,null,"pend_receipted"));
        if (page.hasNext() || page.total()!=page.items().size()) return null;
        var matches=page.items().stream().filter(p -> receiptNo.equals(p.receiptNumber())).toList();
        if (matches.size()!=1) return null;
        Payment p=matches.getFirst();
        if (!orderNo.equals(p.orderNumber()) || blank(p.paymentNumber()) || !"CONFIRMED".equals(verifiedReceiptStatus(p.status()))
                || p.amount()==null || p.amount().signum()<=0 || p.amount().compareTo(gross)>=0) return null;
        var detail=client.getOrderContent(connector,orderNo);
        if (detail==null || !orderNo.equals(detail.orderNumber()) || inactiveOrderStatus(detail.status(),detail.attributes())!=null) return null;
        var paid=decimal(detail.attributes().get("AccountPaid"));
        var total=decimal(detail.attributes().get("DiscountTotal"));
        return paid!=null && total!=null && paid.compareTo(p.amount())==0 && paid.compareTo(total)<=0 ? p : null;
    }

    private ProjectionOutcome projectReceipt(
            CallerIdentity caller, SyncTaskContext task, UUID runId, Receipt receipt) {
        Map<String, Object> attributes = map(receipt == null ? null : receipt.attributes());
        String sourceReceiptNo =
                firstNonBlank(
                        receipt == null ? null : receipt.receiptNumber(),
                        receipt == null ? null : receipt.sourceId(),
                        first(attributes, "ReceiptsNum", "receipts_num", "receiptNumber"));
        if (blank(sourceReceiptNo)) {
            store.recordSyncLog(
                    caller.tenantId(),
                    task.taskId(),
                    runId,
                    "WARN",
                    "订货宝收款单缺少单号，已拒绝投影",
                    "DHB_RECEIPT_NO_MISSING");
            return ProjectionOutcome.REJECTED;
        }

        RawObjectPersistResult raw = null;
        try {
            boolean historicalStatusOnly =
                    protectHistory(caller)
                            && sourceBusinessTime(
                                            "DHB_RECEIPT_BUSINESS_TIME_MISSING",
                                            "缺少原回款日期，无法确认历史边界",
                                            "sourceReceiptNo",
                                            sourceReceiptNo,
                                            receipt.transactionAt())
                                    .isBefore(HISTORY_CUTOVER);
            raw =
                    store.persistRawObject(
                            caller.tenantId(),
                            task.connectorId(),
                            runId,
                            RAW_OBJECT_RECEIPT,
                            sourceReceiptNo,
                            receipt == null || receipt.updatedAt() == null
                                    ? null
                                    : receipt.updatedAt().toString(),
                            receipt == null ? null : receipt.updatedAt(),
                            attributes,
                            Instant.now());
            if ("refund_red_reversal".equals(lower(first(attributes, "TypeId")))) {
                projectFundReceipt(caller, task, runId, sourceReceiptNo, receipt, attributes, raw);
                store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
                resolveProjectionIssues(caller, SOURCE_OBJECT_SALES_PAYMENT, sourceReceiptNo);
                return ProjectionOutcome.ACCEPTED;
            }
            ExternalObjectMapping receiptCustomer =
                    optionalMappingAny(
                            caller.tenantId(),
                            task.connectorId(),
                            List.of("CUSTOMER"),
                            receipt == null
                                    ? List.of()
                                    : java.util.stream.Stream.of(
                                                    receipt.customerNumber(),
                                                    receipt.customerGuid())
                                            .filter(Objects::nonNull)
                                            .toList());
            String normalizedReceiptStatus = receiptIntakeStatus(receipt);
            var receiptCommand =
                    new com.rigour.order.api.v1.model.HistorySyncModels.Receipt(
                            task.connectorId(),
                            sourceReceiptNo,
                            receiptSourceOrderNo(receipt, attributes),
                            receiptCustomer == null ? null : receiptCustomer.internalObjectId(),
                            receipt.amount(),
                            receiptBusinessTime(receipt, sourceReceiptNo),
                            normalizedReceiptStatus,
                            receipt.updatedAt(),
                            raw.payloadChecksum(),
                            sourceConfirmedBy(normalizedReceiptStatus, attributes),
                            sourceConfirmedAt(normalizedReceiptStatus, null, attributes));
            var receiptIntake =
                    historicalStatusOnly
                            ? orderProjectionClient.syncHistoricalReceiptStatus(
                                    orderServiceCaller(caller.tenantId()), receiptCommand)
                            : orderProjectionClient.registerReceipt(
                                    orderServiceCaller(caller.tenantId()), receiptCommand);
            BigDecimal appliedAmount = null;
            if (receiptIntake != null && "VERIFY_PAYMENT".equals(receiptIntake.state())) {
                var allocation = confirmedAllocation(task.connector(),receiptCommand.sourceOrderNo(),
                        sourceReceiptNo,receiptCommand.amount());
                if (allocation==null)
                    throw allocationReview(sourceReceiptNo);
                appliedAmount=allocation.amount();
                var net = new com.rigour.order.api.v1.model.HistorySyncModels.Receipt(
                        task.connectorId(),sourceReceiptNo,receiptCommand.sourceOrderNo(),receiptCommand.customerId(),
                        appliedAmount,receiptCommand.occurredAt(),receiptCommand.status(),receiptCommand.updatedAt(),
                        fingerprint(raw.payloadChecksum()+":"+allocation.paymentNumber()+":"+appliedAmount.toPlainString()),
                        receiptCommand.confirmedBy(),receiptCommand.confirmedAt());
                receiptIntake=orderProjectionClient.registerReceipt(orderServiceCaller(caller.tenantId()),net);
                if (receiptIntake!=null && "VERIFY_PAYMENT".equals(receiptIntake.state()))
                    throw allocationReview(sourceReceiptNo);
                if (receiptIntake!=null && Set.of("SYNCED","NEW").contains(receiptIntake.state())) {
                    var refreshed=orderProjectionClient.syncHistoricalPaymentStatus(orderServiceCaller(caller.tenantId()),
                            new com.rigour.order.api.v1.model.HistorySyncModels.FundPaymentStatus(
                                task.connectorId(),allocation.paymentNumber(),net.sourceOrderNo(),"CONFIRMED",net.amount()));
                    if (refreshed==null || !"SYNCED".equals(refreshed.state()))
                        throw new IllegalStateException("付款抵扣金额待同步");
                }
            }
            if (receiptIntake == null) throw new IllegalStateException("回款接续接口未返回结果");
            if ("STALE".equals(receiptIntake.state())) {
                store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
                return ProjectionOutcome.DUPLICATE;
            }
            if (Set.of("ORDER_CANCELLED", "MANUAL_PROTECTED").contains(receiptIntake.state())) {
                store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
                resolveProjectionIssues(caller, SOURCE_OBJECT_SALES_PAYMENT, sourceReceiptNo);
                return ProjectionOutcome.ACCEPTED;
            }
            if (!"NEW".equals(receiptIntake.state())) {
                if (Set.of("ALLOCATED", "BASELINE_COVERED", "CANCELLED", "SYNCED")
                        .contains(receiptIntake.state())) {
                    if (!historicalStatusOnly)
                        projectFundReceipt(
                                caller, task, runId, sourceReceiptNo, receipt, attributes, raw);
                    store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
                    resolveProjectionIssues(caller, SOURCE_OBJECT_SALES_PAYMENT, sourceReceiptNo);
                    return ProjectionOutcome.ACCEPTED;
                }
                throw new ProjectionRejected(
                        "DHB_RECEIPT_" + receiptIntake.state(),
                        receiptIntake.reason() == null
                                ? "回款已保存，待门店核销/归属核对"
                                : receiptIntake.reason(),
                        "MAPPING",
                        Map.of("required", "门店及回款关联"),
                        Map.of("sourceReceiptNo", sourceReceiptNo));
            }
            if (receiptCancelled(receipt == null ? null : receipt.status())) {
                projectFundReceipt(caller, task, runId, sourceReceiptNo, receipt, attributes, raw);
                store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
                store.recordSyncLog(
                        caller.tenantId(),
                        task.taskId(),
                        runId,
                        "DEBUG",
                        "订货宝收款单已取消，仅保留资金收款单 receiptNo=" + sourceReceiptNo,
                        null);
                return ProjectionOutcome.ACCEPTED;
            }
            projectFundReceipt(caller, task, runId, sourceReceiptNo, receipt, attributes, raw);
            String sourceOrderNo = receiptSourceOrderNo(receipt, attributes);
            ExternalObjectMapping orderMapping =
                    blank(sourceOrderNo)
                            ? null
                            : store.findActiveMapping(
                                    caller.tenantId(),
                                    task.connectorId(),
                                    SOURCE_OBJECT_SALES_ORDER,
                                    sourceOrderNo);
            if (orderMapping == null || orderMapping.internalObjectId() == null) {
                store.recordSyncLog(
                        caller.tenantId(),
                        task.taskId(),
                        runId,
                        "INFO",
                        "订货宝收款单已投影到资金收款单，未关联销售订单，等待订单映射后重放 receiptNo="
                                + sourceReceiptNo
                                + " sourceOrderNo="
                                + sourceOrderNo,
                        "DHB_RECEIPT_ORDER_MAPPING_PENDING");
                recordPaymentRejected(
                        caller,
                        task,
                        runId,
                        raw,
                        sourceReceiptNo,
                        "DHB_RECEIPT_ORDER_MAPPING_PENDING",
                        "订货宝收款单已落资金收款单，但缺少销售订单映射，需映射恢复后重放销售回款",
                        "MAPPING",
                        Map.of("required", "SALES_ORDER mapping"),
                        Map.of(
                                "sourceReceiptNo",
                                sourceReceiptNo,
                                "sourceOrderNo",
                                safeValue(sourceOrderNo)));
                return ProjectionOutcome.REJECTED;
            }
            ExternalObjectMapping existing =
                    store.findActiveMapping(
                            caller.tenantId(),
                            task.connectorId(),
                            SOURCE_OBJECT_SALES_PAYMENT,
                            sourceReceiptNo);
            SalesPaymentRecordDetailView current =
                    existing == null || existing.internalObjectId() == null
                            ? null
                            : orderProjectionClient.salesPayment(
                                    orderServiceCaller(caller.tenantId()),
                                    existing.internalObjectId());
            if (existing != null
                    && existing.internalObjectId() != null
                    && Objects.equals(existing.payloadChecksum(), raw.payloadChecksum())
                    && paymentProjectionComplete(current)
                    && (appliedAmount==null || appliedAmount.compareTo(current.paidAmount())==0)) {
                store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
                resolveProjectionIssues(caller, SOURCE_OBJECT_SALES_PAYMENT, sourceReceiptNo);
                store.recordSyncLog(
                        caller.tenantId(),
                        task.taskId(),
                        runId,
                        "DEBUG",
                        "订货宝收款单未变化，跳过业务投影 receiptNo=" + sourceReceiptNo,
                        null);
                return ProjectionOutcome.DUPLICATE;
            }

            PreparedSalesPayment prepared =
                    prepareSalesPayment(
                            caller.tenantId(),
                            task.connectorId(),
                            sourceReceiptNo,
                            receipt,
                            attributes);
            var paymentCommand = prepared.command();
            prepared =
                    new PreparedSalesPayment(
                            prepared.sourceReceiptNo(),
                            prepared.sourceOrderNo(),
                            new SalesPaymentRecordCommand(
                                    paymentCommand.connectorId(),
                                    paymentCommand.sourceSystemCode(),
                                    paymentCommand.sourceDocumentNo(),
                                    paymentCommand.orderId(),
                                    receiptIntake.employeeCode(),
                                    receiptIntake.employeeName(),
                                    paymentCommand.paymentTime(),
                                    paymentCommand.paymentMethodCode(),
                                    appliedAmount==null ? paymentCommand.paidAmount() : appliedAmount,
                                    paymentCommand.voucherKeys(),
                                    paymentCommand.remark(),
                                    paymentCommand.revision(),
                                    paymentCommand.sourceCreatedAt(),
                                    paymentCommand.sourceUpdatedAt(),
                                    paymentCommand.sourceModifierId(),
                                    paymentCommand.sourceModifierName(),
                                    paymentCommand.syncedBy(),
                                    paymentCommand.syncedAt(),
                                    paymentCommand.sourcePaymentStatusCode(),
                                    paymentCommand.sourceCheckedBy(),
                                    paymentCommand.sourceCheckedAt()));
            SalesPaymentRecordDetailView projected =
                    upsertSalesPayment(caller.tenantId(), existing, current, prepared);
            store.upsertExternalObjectMapping(
                    caller.tenantId(),
                    caller.userId(),
                    new ExternalObjectMappingWrite(
                            task.connectorId(),
                            SOURCE_OBJECT_SALES_PAYMENT,
                            sourceReceiptNo,
                            sourceReceiptNo,
                            "ORDER",
                            "SALES_PAYMENT",
                            projected.id(),
                            projected.paymentNo(),
                            "ACTIVE",
                            runId,
                            Instant.now(),
                            raw.payloadChecksum(),
                            null,
                            "订货宝收款单已投影到自研销售回款记录"));
            store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
            resolveProjectionIssues(caller, SOURCE_OBJECT_SALES_PAYMENT, sourceReceiptNo);
            store.recordSyncLog(
                    caller.tenantId(),
                    task.taskId(),
                    runId,
                    "INFO",
                    "订货宝收款单已投影到Order销售回款 receiptNo="
                            + sourceReceiptNo
                            + " paymentNo="
                            + projected.paymentNo(),
                    null);
            return current == null ? ProjectionOutcome.CREATED : ProjectionOutcome.CHANGED;
        } catch (ProjectionRejected rejected) {
            recordPaymentRejected(
                    caller,
                    task,
                    runId,
                    raw,
                    sourceReceiptNo,
                    rejected.code(),
                    rejected.getMessage(),
                    rejected.checkType(),
                    rejected.expected(),
                    rejected.actual());
            return "DHB_RECEIPT_SOURCE_CHANGED_REVIEW".equals(rejected.code())
                    ? ProjectionOutcome.MANUAL_RECEIPT_REVIEW : ProjectionOutcome.REJECTED;
        } catch (RuntimeException error) {
            recordPaymentRejected(
                    caller,
                    task,
                    runId,
                    raw,
                    sourceReceiptNo,
                    safeMessage(error).contains("累计回款超过来源订单额")
                            ? "DHB_RECEIPT_SOURCE_CHANGED_REVIEW" : "DHB_RECEIPT_PROJECTION_FAILED",
                    safeMessage(error),
                    "PROJECTION",
                    Map.of("sourceReceiptNo", sourceReceiptNo),
                    Map.of("error", safeMessage(error)));
            return safeMessage(error).contains("累计回款超过来源订单额")
                    ? ProjectionOutcome.MANUAL_RECEIPT_REVIEW : ProjectionOutcome.REJECTED;
        }
    }

    public String recheckSalesReturns(CallerIdentity caller, UUID connectorId) {
        return orderProjectionClient.recheckSalesReturns(orderServiceCaller(caller.tenantId()),connectorId).reason();
    }

    public com.rigour.integration.api.v1.model.DhbSyncOrchestrationStepView syncSalesReturns(
            CallerIdentity caller, UUID taskId, Instant from, Instant to, int pages,
            java.util.function.Consumer<String> progress,
            com.rigour.integration.application.port.out.DhbIntegrationStore landing) {
        var task = store.loadTask(caller.tenantId(), taskId);
        validateTask(task);
        return new DhbSalesReturnSync(client, orderProjectionClient, landing)
                .run(task.connector(), from, to, pages, progress);
    }

    /** 红冲仍作为原始资金单保存。只有最新订单、完整已确认清单和订单域台账三方吻合才允许冲减。 */
    public com.rigour.integration.api.v1.model.DhbSyncOrchestrationStepView reconcileReversals(
            CallerIdentity caller, UUID taskId) {
        var task = store.loadTask(caller.tenantId(), taskId);
        validateTask(task);
        var actor = orderServiceCaller(caller.tenantId());
        var pending = orderProjectionClient.pendingReversals(actor, task.connectorId());
        if (pending.isEmpty()) return null;
        int applied = 0;
        var review = new ArrayList<String>();
        for (var number : pending) {
            var evidence = reversalEvidence(task.connector(), number);
            if (evidence == null) {
                review.add(number);
                continue;
            }
            var result = orderProjectionClient.reconcileReversals(actor, evidence);
            if ("APPLIED".equals(result.state())) applied++;
            else if (!"UNCHANGED".equals(result.state())) review.add(number);
        }
        return new com.rigour.integration.api.v1.model.DhbSyncOrchestrationStepView(
                "ORDER", "RECEIPT_REVERSAL", review.isEmpty() ? "SUCCEEDED" : "SUCCEEDED_WITH_WARNINGS",
                null, pending.size(), applied, review.size(), Map.of(),
                "退款红冲已核销 " + applied + " 单" + (review.isEmpty() ? "" : "，待核对 " + review));
    }

    com.rigour.order.api.v1.model.HistorySyncModels.ReversalEvidence reversalEvidence(
            Connector connector, String number) {
        var page = client.getReceipts(connector,
                new ReceiptQuery(PageRequest.first(DEFAULT_PAGE_SIZE), number, null, null, "pend_receipted"));
        if (page.hasNext() || page.total() != page.items().size()) return null;
        var detail = client.getOrderContent(connector, number);
        if (detail == null || !number.equals(detail.orderNumber())
                || inactiveOrderStatus(detail.status(), detail.attributes()) != null) return null;
        String customer = first(detail.attributes(), "ClientNO", "ClientNo");
        var due = decimal(detail.attributes().get("DiscountTotal"));
        var paid = decimal(detail.attributes().get("AccountPaid"));
        if (blank(customer) || due == null || paid == null) return null;
        var receipts = new LinkedHashMap<String, BigDecimal>();
        var reversals = new LinkedHashMap<String, BigDecimal>();
        for (var item : page.items()) {
            if (!number.equals(item.orderNumber()) || !customer.equals(item.customerNumber())
                    || blank(item.receiptNumber()) || item.amount() == null || item.amount().signum() <= 0
                    || !"CONFIRMED".equals(verifiedReceiptStatus(item.status()))) return null;
            boolean red = "refund_red_reversal".equals(lower(first(item.attributes(), "TypeId")));
            // 6 为独立退货；取消付款的红冲也不能再次冲减订单。
            if (red && (!"9".equals(item.businessType()) || item.remark() == null
                    || !item.remark().contains("订单变更生成退款红冲"))) return null;
            if (receipts.containsKey(item.receiptNumber()) || reversals.containsKey(item.receiptNumber())) return null;
            (red ? reversals : receipts).put(item.receiptNumber(), item.amount());
        }
        if (reversals.isEmpty() || receipts.isEmpty()) return null;
        return new com.rigour.order.api.v1.model.HistorySyncModels.ReversalEvidence(
                connector.connectorId(), number, customer, due, paid, receipts, reversals);
    }

    /** 增量接口不返回已删除订单；全量完整分页和单笔不存在回执共同证明来源删除。 */
    public com.rigour.integration.api.v1.model.DhbSyncOrchestrationStepView reconcileDeletedOrders(
            CallerIdentity caller,
            UUID taskId,
            int maxPages,
            Instant through,
            java.util.function.Consumer<String> progress) {
        var task = store.loadTask(caller.tenantId(), taskId);
        validateTask(task);
        var candidates =
                orderProjectionClient.knownSourceOrders(
                        orderServiceCaller(caller.tenantId()), task.connectorId(), null);
        var known = Set.copyOf(candidates);
        var present = new java.util.HashSet<String>();
        var inactive = new ArrayList<OrderSummary>();
        var missing = new ArrayList<OrderSummary>();
        var pendingReview = new java.util.HashSet<String>();
        int afterWindow = 0;
        PageRequest request = PageRequest.first(1000);
        long total = -1;
        boolean complete = false;
        for (int pageNo = 0; pageNo < maxPages; pageNo++) {
            var page =
                    client.getOrders(
                            task.connector(),
                            new OrderQuery(request, "all", null, null, "all", "all", null, null));
            if (page.total() < 0 || total >= 0 && total != page.total())
                throw new IllegalStateException("来源订单总数未确定或扫描期间变化，本次不判定删除");
            total = page.total();
            for (var item : page.items()) {
                if (blank(item.orderNumber()) || !present.add(item.orderNumber()))
                    throw new IllegalStateException("来源订单分页缺号或重复，本次不判定删除");
                // 全量清单时间晚于增量截止点。保留“存在”证据，后续变更交给下一窗口。
                if ((item.updatedAt() != null && item.updatedAt().isAfter(through))
                        || (item.createdAt() != null && item.createdAt().isAfter(through))) {
                    afterWindow++;
                    continue;
                }
                if (item.createdAt() != null && !item.createdAt().isBefore(HISTORY_CUTOVER)
                        && "PENDING_REVIEW".equals(dhbOrderStatusCode(item.status()))) {
                    pendingReview.add(item.orderNumber());
                }
                if (known.contains(item.orderNumber()) && inactiveOrderStatus(item.status(),map(item.attributes()))!=null)
                    inactive.add(item);
                if (!known.contains(item.orderNumber()) && item.createdAt() != null
                        && !item.createdAt().isBefore(HISTORY_CUTOVER)
                        && inactiveOrderStatus(item.status(), map(item.attributes())) == null) {
                    missing.add(item);
                }
            }
            progress.accept("核对来源删除状态：已读取 " + present.size() + " / " + total);
            if (!page.hasNext()) {
                complete = present.size() == total;
                break;
            }
            request = page.nextRequest();
        }
        if (!complete) throw new IllegalStateException("来源订单分页不完整，本次不判定删除");
        // Only a complete source scan may recover orders outside the incremental window.
        // Direct legacy orders may already exist without a history-ledger link.
        int queued = 0;
        for (var item : missing) {
            if (orderProjectionClient.findSalesOrderBySource(orderServiceCaller(caller.tenantId()),
                    SOURCE_SYSTEM_DINGHUOBAO, item.orderNumber()).isPresent()) continue;
            var work = workItems(List.of(item)).get(item.orderNumber());
            incrementalWork.requeueMissingOrder(caller.tenantId(), task.connectorId(), work, Instant.now());
            queued++;
        }
        int pendingRechecks = pendingReview.isEmpty() ? 0 : incrementalWork.requeueStalePendingOrders(
                caller.tenantId(), task.connectorId(), pendingReview, Instant.now());
        long deleted = 0, review = 0, cancelled = 0;
        if (!inactive.isEmpty()) {
            var actor=orderServiceCaller(caller.tenantId());
            var states=orderProjectionClient.inactiveSources(actor,task.connectorId());
            for (var item:inactive) {
                String status=inactiveOrderStatus(item.status(),map(item.attributes()));
                String previous=states.get(item.orderNumber());
                if (status.equals(previous) || "DELETED".equals(previous)) continue;
                var result=orderProjectionClient.cancelSourceOrder(actor,
                        new com.rigour.order.api.v1.model.HistorySyncModels.CancelSourceOrder(
                                task.connectorId(),item.orderNumber(),status,item.createdAt(),item.amount(),
                                first(item.attributes(),"ClientName"),item.updatedAt(),null,
                                new com.rigour.order.api.v1.model.HistorySyncModels.SourceLifecycleEvidence(
                                        null,null,null,"完整订单清单明确标记失效："+item.status())));
                if (result==null || !status.equals(result.state())) review++;
                else if ("DELETED".equals(status)) deleted++;
                else cancelled++;
            }
        }
        for (String no : candidates) {
            if (present.contains(no) || !client.orderMissing(task.connector(), no)) continue;
            var result =
                    orderProjectionClient.cancelSourceOrder(
                            orderServiceCaller(caller.tenantId()),
                            new com.rigour.order.api.v1.model.HistorySyncModels.CancelSourceOrder(
                                    task.connectorId(),
                                    no,
                                    "DELETED",
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    new com.rigour.order.api.v1.model.HistorySyncModels
                                            .SourceLifecycleEvidence(
                                            null, null, null, "完整订单列表缺失，单笔接口明确返回未查询到订单信息")));
            if (result != null && "DELETED".equals(result.state())) deleted++;
            else review++;
        }
        return new com.rigour.integration.api.v1.model.DhbSyncOrchestrationStepView(
                "ORDER",
                "SOURCE_PRESENCE",
                review == 0 && queued == 0 ? "SUCCEEDED" : "SUCCEEDED_WITH_WARNINGS",
                null,
                total,
                deleted,
                review,
                Map.of(),
                "来源核对完成，已取消 " + cancelled + " 笔，已保留并标记删除 " + deleted + " 笔，需拆分核对 " + review + " 笔，缺失订单进入补拉队列 " + queued + " 笔，待审核状态复核 " + pendingRechecks + " 笔，截止后更新留待下轮 " + afterWindow + " 笔。",
                0L,
                0L,
                deleted,
                0L,
                0L);
    }

    public boolean voucherBackfillEnabled() {
        return voucherBackfillEnabled;
    }

    /**
     * Only attachments are projected; no source amounts, dates or business checkpoints are
     * replayed.
     */
    public com.rigour.integration.api.v1.model.DhbSyncOrchestrationStepView backfillVouchers(
            CallerIdentity caller,
            UUID taskId,
            int maxRecords,
            java.util.function.Consumer<String> progress) {
        var task = store.loadTask(caller.tenantId(), taskId);
        validateTask(task);
        long scanned = 0, filled = 0, missing = 0, failed = 0;
        Instant scanStartedAt = Instant.now();
        // Claim one at a time so slow source responses cannot expire a whole page of leases.
        while (scanned < Math.min(maxRecords, Math.max(1, voucherBackfillRunLimit))) {
            var candidates =
                    orderProjectionClient.claimVoucherBackfill(
                            orderServiceCaller(caller.tenantId()),
                            new com.rigour.order.api.v1.model.HistorySyncModels
                                    .VoucherBackfillClaim(task.connectorId(), 1, scanStartedAt));
            if (candidates == null || candidates.isEmpty()) break;
            var candidate = candidates.getFirst();
            String state;
            try {
                state = backfillVoucher(caller, task, candidate);
            } catch (ProjectionRejected error) {
                state =
                        Set.of("DHB_VOUCHER_RECEIPT_MAPPING_PENDING", "DHB_VOUCHER_WAIT_RECEIPT").contains(error.code())
                                ? "MAPPING_MISSING"
                                : "FAILED";
            } catch (RuntimeException error) {
                state = "FAILED";
            }
            orderProjectionClient.finishVoucherBackfill(
                    orderServiceCaller(caller.tenantId()),
                    new com.rigour.order.api.v1.model.HistorySyncModels.VoucherBackfillResult(
                            task.connectorId(),
                            candidate.paymentId(),
                            candidate.leaseToken(),
                            state));
            scanned++;
            if ("SYNCED".equals(state)) filled++;
            else if ("FAILED".equals(state)) failed++;
            else missing++;
            progress.accept(
                    "补齐凭证：已检查 " + scanned + "，已补 " + filled + "，来源待补 " + missing + "，失败 " + failed);
        }
        return new com.rigour.integration.api.v1.model.DhbSyncOrchestrationStepView(
                "ORDER",
                "VOUCHER_BACKFILL",
                failed > 0
                        ? "FAILED"
                        : missing > 0
                                        || scanned
                                                >= Math.min(
                                                        maxRecords,
                                                        Math.max(1, voucherBackfillRunLimit))
                                ? "SUCCEEDED_WITH_WARNINGS"
                                : "SUCCEEDED",
                null,
                scanned,
                filled,
                missing,
                Map.of(),
                "本轮已检查 "
                        + scanned
                        + " 笔，已补 "
                        + filled
                        + " 笔；来源缺图/关联待补 "
                        + missing
                        + " 笔，失败 "
                        + failed
                        + " 笔。"
                        + (scanned >= Math.min(maxRecords, Math.max(1, voucherBackfillRunLimit))
                                ? "已达本轮上限，未处理记录下次继续。"
                                : "")
                        + "缺图次日复查，失败稍后重试；OCR后台自动处理。",
                0L,
                0L,
                filled,
                0L,
                failed);
    }

    private String backfillVoucher(
            CallerIdentity caller,
            SyncTaskContext task,
            com.rigour.order.api.v1.model.HistorySyncModels.VoucherBackfillCandidate candidate) {
        if (candidate.receipts().isEmpty()) return "MAPPING_MISSING";
        boolean filled = false;
        String missing = "SOURCE_MISSING";
        for (var ref : candidate.receipts()) {
            if (blank(ref.receiptNo()) || blank(ref.sourceOrderNo())) {
                missing = "MAPPING_MISSING";
                continue;
            }
            for (String status : List.of("pend_receipted", "pend_receipt", "canceled")) {
                PageRequest request = PageRequest.first(DEFAULT_PAGE_SIZE);
                for (int pageNo = 0; pageNo < 100; pageNo++) {
                    var page =
                            client.getPayments(
                                    task.connector(),
                                    new PaymentQuery(request, ref.sourceOrderNo(), null, status));
                    for (var payment : page.items()) {
                        // An order may have many receipts: exact receipt AND order are mandatory.
                        if (!Objects.equals(ref.receiptNo(), payment.receiptNumber())
                                || !Objects.equals(ref.sourceOrderNo(), payment.orderNumber()))
                            continue;
                        if (receiptCancelled(payment.status())) {
                            missing = "SOURCE_CANCELLED";
                            continue;
                        }
                        var attributes = map(payment.attributes());
                        if (!attributes.containsKey("resource")
                                || sourceAttachmentRefs(attributes).isEmpty()) {
                            missing = "SOURCE_EMPTY";
                            continue;
                        }
                        syncPaymentVouchers(
                                caller,
                                task,
                                payment,
                                firstNonBlank(payment.paymentNumber(), payment.sourceId()),
                                attributes);
                        filled = true;
                    }
                    if (!page.hasNext()) break;
                    if (pageNo == 99) throw new IllegalStateException("DHB_VOUCHER_PAGE_LIMIT");
                    request = page.nextRequest();
                }
            }
        }
        return filled ? "SYNCED" : missing;
    }

    private void syncPaymentVouchers(
            CallerIdentity caller,
            SyncTaskContext task,
            Payment payment,
            String sourcePaymentNo,
            Map<String, Object> attributes) {
        syncPaymentVouchers(caller, task, payment, sourcePaymentNo, attributes, null);
    }

    private void syncPaymentVouchers(
            CallerIdentity caller,
            SyncTaskContext task,
            Payment payment,
            String sourcePaymentNo,
            Map<String, Object> attributes,
            List<String> archivedKeys) {
        if (!attributes.containsKey("resource") && !receiptCancelled(payment.status())) return;
        String status = verifiedReceiptStatus(payment.status());
        boolean cancelled = "CANCELLED".equals(status);
        if (!cancelled && !attributes.containsKey("resource")) return;
        if (!cancelled && blank(payment.receiptNumber())) {
            if (sourceAttachmentRefs(attributes).isEmpty()) return;
            throw new ProjectionRejected(
                    "DHB_VOUCHER_RECEIPT_MAPPING_PENDING",
                    "付款凭证缺少关联收款单号，不能仅凭订单号匹配回款",
                    "MAPPING",
                    Map.of("required", "ReceiptsNum"),
                    Map.of("sourcePaymentNo", sourcePaymentNo));
        }
        var keys =
                cancelled
                        ? List.<String>of()
                        : archivedKeys != null
                                ? archivedKeys
                                : sourceAttachmentKeys(
                                        task.connector(), sourcePaymentNo, attributes);
        var result =
                orderProjectionClient.syncReceiptVouchers(
                        orderServiceCaller(caller.tenantId()),
                        new com.rigour.order.api.v1.model.HistorySyncModels.ReceiptVouchers(
                                task.connectorId(),
                                payment.receiptNumber(),
                                sourcePaymentNo,
                                payment.orderNumber(),
                                cancelled
                                        ? "CANCELLED"
                                        : "CONFIRMED".equals(status) ? "CONFIRMED" : "PENDING",
                                keys));
        if (result != null && "PENDING_MAPPING".equals(result.state()) && !cancelled
                && !blank(payment.receiptNumber()) && !blank(payment.orderNumber()))
            throw new ProjectionRejected(
                    "DHB_VOUCHER_WAIT_RECEIPT",
                    "凭证已归档，等待收款投影 " + payment.receiptNumber(),
                    "MAPPING", Map.of("required", "receipt mapping"), Map.of("sourcePaymentNo", sourcePaymentNo));
        if (result == null || !Set.of("SYNCED", "MANUAL_PROTECTED", "ORDER_CANCELLED").contains(result.state()))
            throw new ProjectionRejected(
                    "DHB_VOUCHER_RECEIPT_MAPPING_PENDING",
                    "凭证已保存至自有存储，等待来源收款单关联后重试",
                    "MAPPING",
                    Map.of("required", "receipt mapping"),
                    Map.of("sourcePaymentNo", sourcePaymentNo));
    }

    private ProjectionOutcome projectPayment(
            CallerIdentity caller, SyncTaskContext task, UUID runId, Payment payment) {
        Map<String, Object> attributes = map(payment == null ? null : payment.attributes());
        String sourcePaymentNo =
                firstNonBlank(
                        payment == null ? null : payment.paymentNumber(),
                        payment == null ? null : payment.sourceId(),
                        first(attributes, "PaymentNum", "payment_num", "paymentNumber"));
        if (blank(sourcePaymentNo)) {
            store.recordSyncLog(
                    caller.tenantId(),
                    task.taskId(),
                    runId,
                    "WARN",
                    "订货宝付款单缺少单号，已拒绝投影",
                    "DHB_PAYMENT_NO_MISSING");
            return ProjectionOutcome.REJECTED;
        }

        RawObjectPersistResult raw = null;
        try {
            if (protectHistory(caller) || paymentStatusOnly(caller)) {
                Instant business =
                        sourceBusinessTime(
                                "DHB_PAYMENT_BUSINESS_TIME_MISSING",
                                "缺少原付款日期，无法确认历史边界",
                                "sourcePaymentNo",
                                sourcePaymentNo,
                                payment.transactionAt());
                if (paymentStatusOnly(caller) || business.isBefore(HISTORY_CUTOVER)) {
                    String status = verifiedReceiptStatus(payment.status());
                    var refreshed = orderProjectionClient.syncHistoricalPaymentStatus(orderServiceCaller(caller.tenantId()),
                            new com.rigour.order.api.v1.model.HistorySyncModels.FundPaymentStatus(task.connectorId(),
                                    sourcePaymentNo, payment.orderNumber(), "CONFIRMED".equals(status) ? "CONFIRMED"
                                            : "CANCELLED".equals(status) ? "CANCELLED" : "PENDING",
                                    "CONFIRMED".equals(status) && !business.isBefore(HISTORY_CUTOVER) ? payment.amount() : null));
                    if (refreshed == null || !Set.of("SYNCED", "MANUAL_PROTECTED").contains(refreshed.state()))
                        throw new IllegalStateException("历史付款状态尚未核对成功");
                    // 每日状态检查不重新下载旧图片，也不将付款完整投影的工作项标记为完成。
                    if (!paymentStatusOnly(caller) || "CANCELLED".equals(status))
                        syncPaymentVouchers(caller, task, payment, sourcePaymentNo, attributes);
                    if (!paymentStatusOnly(caller)) resolveProjectionIssues(caller, SOURCE_OBJECT_FUND_PAYMENT, sourcePaymentNo);
                    return ProjectionOutcome.DUPLICATE;
                }
            }
            Instant sourceUpdatedAt =
                    firstNonNull(
                            payment == null ? null : payment.transactionAt(),
                            payment == null ? null : payment.createdAt());
            raw =
                    store.persistRawObject(
                            caller.tenantId(),
                            task.connectorId(),
                            runId,
                            RAW_OBJECT_PAYMENT,
                            sourcePaymentNo,
                            sourceUpdatedAt == null ? null : sourceUpdatedAt.toString(),
                            sourceUpdatedAt,
                            attributes,
                            Instant.now());
            ExternalObjectMapping existing =
                    store.findActiveMapping(
                            caller.tenantId(),
                            task.connectorId(),
                            SOURCE_OBJECT_FUND_PAYMENT,
                            sourcePaymentNo);
            FundDocumentDetailView current =
                    existing == null || existing.internalObjectId() == null
                            ? null
                            : orderProjectionClient.fundDocument(
                                    orderServiceCaller(caller.tenantId()),
                                    existing.internalObjectId());
            if (existing != null
                    && existing.internalObjectId() != null
                    && Objects.equals(existing.payloadChecksum(), raw.payloadChecksum())
                    && fundDocumentProjectionComplete(current, "PAYMENT")) {
                syncPaymentVouchers(caller, task, payment, sourcePaymentNo, attributes);
                store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
                resolveProjectionIssues(caller, SOURCE_OBJECT_FUND_PAYMENT, sourcePaymentNo);
                store.recordSyncLog(
                        caller.tenantId(),
                        task.taskId(),
                        runId,
                        "DEBUG",
                        "订货宝付款单未变化，跳过业务投影 paymentNo=" + sourcePaymentNo,
                        null);
                return ProjectionOutcome.DUPLICATE;
            }

            PreparedFundDocument prepared =
                    preparePaymentFundDocument(
                            task.connector(), sourcePaymentNo, payment, attributes);
            FundDocumentDetailView projected =
                    upsertFundDocument(caller.tenantId(), existing, current, prepared);
            store.upsertExternalObjectMapping(
                    caller.tenantId(),
                    caller.userId(),
                    new ExternalObjectMappingWrite(
                            task.connectorId(),
                            SOURCE_OBJECT_FUND_PAYMENT,
                            sourcePaymentNo,
                            sourcePaymentNo,
                            "ORDER",
                            "FUND_DOCUMENT",
                            projected.id(),
                            projected.documentNo(),
                            "ACTIVE",
                            runId,
                            Instant.now(),
                            raw.payloadChecksum(),
                            null,
                            "订货宝付款单已投影到自研资金付款单"));
            syncPaymentVouchers(
                    caller,
                    task,
                    payment,
                    sourcePaymentNo,
                    attributes,
                    prepared.command().sourceAttachmentKeys());
            store.markRawProcessed(caller.tenantId(), raw.rawLandingId());
            resolveProjectionIssues(caller, SOURCE_OBJECT_FUND_PAYMENT, sourcePaymentNo);
            store.recordSyncLog(
                    caller.tenantId(),
                    task.taskId(),
                    runId,
                    "INFO",
                    "订货宝付款单已投影到Order资金付款单 paymentNo="
                            + sourcePaymentNo
                            + " documentNo="
                            + projected.documentNo(),
                    null);
            return current == null ? ProjectionOutcome.CREATED : ProjectionOutcome.CHANGED;
        } catch (ProjectionRejected rejected) {
            if ("DHB_VOUCHER_WAIT_RECEIPT".equals(rejected.code()) && raw != null
                    && incrementalWork != null && protectHistory(caller) && !paymentStatusOnly(caller)) {
                store.recordSyncLog(caller.tenantId(), task.taskId(), runId, "INFO",
                        sourcePaymentNo + " " + rejected.getMessage(), rejected.code());
                return ProjectionOutcome.WAIT_RECEIPT;
            }
            recordFundPaymentRejected(
                    caller,
                    task,
                    runId,
                    raw,
                    sourcePaymentNo,
                    rejected.code(),
                    rejected.getMessage(),
                    rejected.checkType(),
                    rejected.expected(),
                    rejected.actual());
            return ProjectionOutcome.REJECTED;
        } catch (RuntimeException error) {
            recordFundPaymentRejected(
                    caller,
                    task,
                    runId,
                    raw,
                    sourcePaymentNo,
                    "DHB_PAYMENT_PROJECTION_FAILED",
                    safeMessage(error),
                    "PROJECTION",
                    Map.of("sourcePaymentNo", sourcePaymentNo),
                    Map.of("error", safeMessage(error)));
            return ProjectionOutcome.REJECTED;
        }
    }

    private SalesOrderDetailView upsertSalesOrder(
            UUID tenantId,
            ExternalObjectMapping existing,
            SalesOrderDetailView current,
            PreparedSalesOrder prepared) {
        CallerIdentity serviceCaller = orderServiceCaller(tenantId);
        if (current == null && existing != null && existing.internalObjectId() != null) {
            current = orderProjectionClient.salesOrder(serviceCaller, existing.internalObjectId());
        }
        if (current != null) {
            if (Set.of("CANCELLED", "DELETED").contains(current.orderStatusCode())) {
                if (prepared.cancelled()) {
                    return ensureSalesOrderSourceProjection(serviceCaller, current, prepared);
                }
                throw new ProjectionRejected(
                        "DHB_ORDER_ALREADY_CANCELLED",
                        "已取消的我方销售订单不能被订货宝来源重新打开",
                        "STATUS",
                        Map.of("sourceStatus", prepared.sourceStatus()),
                        Map.of("salesOrderStatus", current.orderStatusCode()));
            }
            if (!salesOrderDraft(current)) {
                if (prepared.cancelled()) {
                    current =
                            orderProjectionClient.cancelSalesOrderBySource(
                                    serviceCaller, current.id(), current.revision());
                }
                if (prepared.cancelled())
                    return ensureSalesOrderSourceProjection(serviceCaller, current, prepared);
            }
        }
        SalesOrderCommand command =
                withRevision(
                        current == null
                                ? prepared.command()
                                : withExistingOrderContext(prepared.command(), current),
                        current == null ? null : current.revision());
        SalesOrderDetailView saved =
                current == null
                        ? orderProjectionClient.createSalesOrder(serviceCaller, command)
                        : orderProjectionClient.updateSalesOrder(
                                serviceCaller, current.id(), command);
        if (prepared.cancelled() && !"CANCELLED".equalsIgnoreCase(saved.orderStatusCode())) {
            saved =
                    orderProjectionClient.cancelSalesOrderBySource(
                            serviceCaller, saved.id(), saved.revision());
        }
        return ensureSalesOrderSourceProjection(serviceCaller, saved, prepared);
    }

    private SalesOrderDetailView ensureSalesOrderSourceProjection(
            CallerIdentity serviceCaller,
            SalesOrderDetailView current,
            PreparedSalesOrder prepared) {
        SalesOrderCommand expected = prepared.command();
        boolean regionFill =
                current != null
                        && (current.regionCode() == null || current.regionCode().isBlank())
                        && expected.regionCode() != null
                        && !expected.regionCode().isBlank();
        if (current == null) {
            return null;
        }
        SalesOrderDetailView projected = current;
        if (!(salesOrderSourceProjectionComplete(current, expected) && !regionFill)) {
            projected =
                    orderProjectionClient.updateSalesOrderSourceProjection(
                            serviceCaller,
                            current.id(),
                            new SalesOrderSourceProjectionCommand(
                                    expected.sourceStatusCode(),
                                    expected.sourceCreatorId(),
                                    expected.sourceCreatorStaffCode(),
                                    expected.sourceCreatorName(),
                                    current.ownerSalesUserId(),
                                    current.ownerSalesName(),
                                    current.ownerEmployeeCode(),
                                    current.ownerEmployeeNameSnapshot(),
                                    expected.regionCode(),
                                    current.revision(),
                                    expected.sourceCreatedAt(),
                                    expected.sourceUpdatedAt(),
                                    expected.sourceModifierId(),
                                    expected.sourceModifierName(),
                                    expected.syncedBy(),
                                    expected.syncedAt()));
        }
        return ensureSalesOrderBusinessStatus(serviceCaller, projected, expected);
    }

    /** 相同来源内容重试也要补齐旧映射留下的主状态；业务转换由 Order 执行。 */
    private SalesOrderDetailView ensureSalesOrderBusinessStatus(
            CallerIdentity serviceCaller,
            SalesOrderDetailView current,
            SalesOrderCommand expected) {
        if (current == null || salesOrderBusinessStatusComplete(current, expected)) return current;
        return orderProjectionClient.updateSalesOrderSourceStatus(
                serviceCaller,
                current.id(),
                new SalesOrderSourceStatusCommand(expected.sourceStatusCode(), current.revision()));
    }

    private static boolean salesOrderBusinessStatusComplete(
            SalesOrderDetailView current, SalesOrderCommand expected) {
        if (Set.of("COMPLETED", "CANCELLED", "DELETED").contains(current.orderStatusCode()))
            return true;
        String source = expected.sourceStatusCode();
        if (source == null) return true;
        String desired =
                switch (source) {
                    case "PENDING_PRICING", "PENDING_REVIEW" -> "DRAFT";
                    case "PENDING_OUTBOUND", "PENDING_SHIPPED", "RECEIVED" -> "SUBMITTED";
                    case "COMPLETED", "FORCE_COMPLETED", "RETURNED" -> "COMPLETED";
                    default -> current.orderStatusCode();
                };
        return Objects.equals(current.orderStatusCode(), desired);
    }

    private void ensureSalesOrderMapping(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            String sourceOrderNo,
            Map<String, EmployeeProjection> employeeCache,
            Map<String, Object> sourceOrderLocks) {
        if (blank(sourceOrderNo)) {
            return;
        }
        String lockKey = sourceOrderNo.strip();
        var lock =
                (SourceOrderDependency)
                        sourceOrderLocks.computeIfAbsent(
                                lockKey, ignored -> new SourceOrderDependency());
        synchronized (lock) {
            if (lock.failure != null) throw lock.failure;
            try {
                ensureSalesOrderMappingLocked(caller, task, runId, lockKey, employeeCache);
            } catch (RuntimeException failure) {
                lock.failure = failure;
                throw failure;
            }
        }
    }

    private void ensureSalesOrderMappingLocked(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            String sourceOrderNo,
            Map<String, EmployeeProjection> employeeCache) {
        ExternalObjectMapping existing =
                store.findActiveMapping(
                        caller.tenantId(),
                        task.connectorId(),
                        SOURCE_OBJECT_SALES_ORDER,
                        sourceOrderNo);
        if (existing != null && existing.internalObjectId() != null) {
            return;
        }
        var existingOrder =
                orderProjectionClient.findSalesOrderBySource(
                        orderServiceCaller(caller.tenantId()),
                        SOURCE_SYSTEM_DINGHUOBAO,
                        sourceOrderNo);
        if (existingOrder != null && existingOrder.isPresent()) {
            var order = existingOrder.get();
            if (order.id() == null
                    || !sourceOrderNo.equals(order.sourceOrderNo())
                    || !SOURCE_SYSTEM_DINGHUOBAO.equals(order.sourceSystemCode())
                    || Set.of("CANCELLED", "DELETED")
                            .contains(Objects.toString(order.orderStatusCode(), "")))
                throw new ProjectionRejected(
                        "DHB_DEPENDENCY_IDENTITY_CONFLICT",
                        "销售单 " + sourceOrderNo + " 的已有原单关联或状态不一致，请到销售订单核对",
                        "MAPPING",
                        Map.of("sourceOrderNo", sourceOrderNo),
                        Map.of());
            store.upsertExternalObjectMapping(
                    caller.tenantId(),
                    caller.userId(),
                    new ExternalObjectMappingWrite(
                            task.connectorId(),
                            SOURCE_OBJECT_SALES_ORDER,
                            sourceOrderNo,
                            sourceOrderNo,
                            "ORDER",
                            "SALES_ORDER",
                            order.id(),
                            order.orderNo(),
                            "ACTIVE",
                            runId,
                            Instant.now(),
                            null,
                            null,
                            "复用同来源销售订单，补回发货依赖关联"));
            return;
        }
        // 根据发货原单号点查；不遍历销售列表、不以近似单号或客户名称猜测原单。
        OrderDetail detail;
        try {
            detail = client.getOrderContent(task.connector(), sourceOrderNo);
        } catch (RuntimeException error) {
            throw new ProjectionRejected(
                    "DHB_SHIPMENT_SOURCE_ORDER_UNAVAILABLE",
                    "销售单 " + sourceOrderNo + " 暂无法从订货宝读取，请核对原单后重试本发货单",
                    "DETAIL",
                    Map.of("required", "SALES_ORDER"),
                    Map.of("sourceOrderNo", sourceOrderNo));
        }
        if (detail == null || !sourceOrderNo.equals(detail.orderNumber()))
            throw new ProjectionRejected(
                    "DHB_SHIPMENT_SOURCE_ORDER_MISMATCH",
                    "订货宝返回的销售单号与发货原单不一致，已停止关联，请核对 " + sourceOrderNo,
                    "MAPPING",
                    Map.of("sourceOrderNo", sourceOrderNo),
                    Map.of());
        projectOrder(
                caller,
                task,
                runId,
                new OrderSummary(
                        sourceOrderNo,
                        sourceOrderNo,
                        detail.status(),
                        detail.amount(),
                        null,
                        null,
                        null,
                        null,
                        detail.attributes()),
                employeeCache,
                new ConcurrentHashMap<>(),
                detail);
        existing =
                store.findActiveMapping(
                        caller.tenantId(),
                        task.connectorId(),
                        SOURCE_OBJECT_SALES_ORDER,
                        sourceOrderNo);
        if (existing != null && existing.internalObjectId() != null) return;
        throw new ProjectionRejected(
                "DHB_SHIPMENT_ORDER_MAPPING_MISSING",
                "销售单 " + sourceOrderNo + " 已读取但未能建立有效关联，请到销售订单核对历史关联或原单状态后重试本发货单",
                "MAPPING",
                Map.of("required", "SALES_ORDER mapping"),
                Map.of("sourceOrderNo", sourceOrderNo));
    }

    private SalesPaymentRecordDetailView upsertSalesPayment(
            UUID tenantId,
            ExternalObjectMapping existing,
            SalesPaymentRecordDetailView current,
            PreparedSalesPayment prepared) {
        CallerIdentity serviceCaller = orderServiceCaller(tenantId);
        if (current == null && existing != null && existing.internalObjectId() != null) {
            current =
                    orderProjectionClient.salesPayment(serviceCaller, existing.internalObjectId());
        }
        SalesPaymentRecordCommand command =
                withRevision(prepared.command(), current == null ? null : current.revision(),
                        current == null ? List.of() : current.voucherKeys());
        return current == null
                ? orderProjectionClient.createSalesPayment(serviceCaller, command)
                : orderProjectionClient.updateSalesPayment(serviceCaller, current.id(), command);
    }

    private FundDocumentDetailView upsertFundDocument(
            UUID tenantId,
            ExternalObjectMapping existing,
            FundDocumentDetailView current,
            PreparedFundDocument prepared) {
        CallerIdentity serviceCaller = orderServiceCaller(tenantId);
        if (current == null && existing != null && existing.internalObjectId() != null) {
            current =
                    orderProjectionClient.fundDocument(serviceCaller, existing.internalObjectId());
        }
        // 已由来源状态接口作废的资金单无需重新关联可能已删除的父订单。
        var expected = prepared.command();
        if (current != null && "CANCELLED".equals(current.documentStatusCode())
                && "CANCELLED".equals(expected.documentStatusCode())
                && Objects.equals(current.connectorId(), expected.connectorId())
                && Objects.equals(current.sourceSystemCode(), expected.sourceSystemCode())
                && Objects.equals(current.directionCode(), expected.directionCode())
                && Objects.equals(current.sourceDocumentNo(), expected.sourceDocumentNo())
                && Objects.equals(current.sourceOrderNo(), expected.sourceOrderNo())
                && Objects.equals(current.relatedOrderId(), expected.relatedOrderId())
                && current.amount().compareTo(expected.amount()) == 0) return current;
        FundDocumentCommand command =
                withRevision(prepared.command(), current == null ? null : current.revision(),
                        current == null ? List.of() : current.voucherKeys());
        return current == null
                ? orderProjectionClient.createFundDocument(serviceCaller, command)
                : orderProjectionClient.updateFundDocument(serviceCaller, current.id(), command);
    }

    private SalesShipmentDetailView upsertSalesShipment(
            UUID tenantId,
            ExternalObjectMapping existing,
            SalesShipmentDetailView current,
            PreparedSalesShipment prepared) {
        CallerIdentity serviceCaller = orderServiceCaller(tenantId);
        if (current == null && existing != null && existing.internalObjectId() != null) {
            current =
                    orderProjectionClient.salesShipment(serviceCaller, existing.internalObjectId());
        }
        SalesShipmentCommand command =
                withRevision(prepared.command(), current == null ? null : current.revision());
        return current == null
                ? orderProjectionClient.createSalesShipment(serviceCaller, command)
                : orderProjectionClient.updateSalesShipment(serviceCaller, current.id(), command);
    }

    private static boolean projectionComplete(
            SalesOrderDetailView current, SalesOrderCommand expected, boolean sourceCancelled) {
        if (current == null
                || current.customerId() == null
                || blank(current.customerNameSnapshot())
                || current.orderDate() == null
                || current.lines() == null
                || current.lines().isEmpty()
                || current.lines().stream()
                        .anyMatch(
                                line ->
                                        line.productId() == null
                                                || line.productVariantId() == null
                                                || blank(line.unitCode())
                                                || line.quantity() == null
                                                || line.quantity().compareTo(BigDecimal.ZERO) <= 0
                                                || line.unitPrice() == null)) {
            return false;
        }
        if (sourceCancelled
                && (!"CANCELLED".equalsIgnoreCase(current.orderStatusCode())
                        || !"CANCELLED".equalsIgnoreCase(current.paymentStatusCode())
                        || current.unpaidAmount() == null
                        || current.unpaidAmount().compareTo(BigDecimal.ZERO) != 0)) {
            return false;
        }
        if (expected == null) return true;
        if (!salesOrderSourceProjectionComplete(current, expected)
                || !salesOrderBusinessStatusComplete(current, expected)) {
            return false;
        }
        if (!blank(expected.regionCode())
                && !Objects.equals(current.regionCode(), expected.regionCode())) {
            return false;
        }
        if (!blank(expected.ownerEmployeeCode())
                && !Objects.equals(current.ownerEmployeeCode(), expected.ownerEmployeeCode())) {
            return false;
        }
        List<SalesOrderLineCommand> expectedLines =
                expected.lines() == null ? List.of() : expected.lines();
        if (expectedLines.isEmpty()) return true;
        if (!sameDecimal(
                current.payableAmount(),
                salesLinesNetAmount(expectedLines).subtract(zeroIfNull(expected.discountAmount()))))
            return false;
        if (!sameDecimal(current.totalQuantity(), sumLineQuantity(expectedLines))) return false;
        if (current.lines().size() != expectedLines.size()) return false;
        for (int i = 0; i < expectedLines.size(); i++) {
            if (!lineMatches(current.lines().get(i), expectedLines.get(i))) return false;
        }
        return true;
    }

    private static boolean salesOrderSourceProjectionComplete(
            SalesOrderDetailView current, SalesOrderCommand expected) {
        if (current == null || expected == null) return true;
        return matchesExpected(current.sourceStatusCode(), expected.sourceStatusCode())
                && matchesExpected(current.sourceCreatorId(), expected.sourceCreatorId())
                && matchesExpected(
                        current.sourceCreatorStaffCode(), expected.sourceCreatorStaffCode())
                && matchesExpected(current.sourceCreatorName(), expected.sourceCreatorName());
    }

    private static boolean matchesExpected(String current, String expected) {
        return blank(expected) || Objects.equals(current, expected);
    }

    private static boolean lineMatches(SalesOrderLineView current, SalesOrderLineCommand expected) {
        return current != null
                && expected != null
                && Objects.equals(current.productId(), expected.productId())
                && Objects.equals(current.productVariantId(), expected.productVariantId())
                && Objects.equals(current.productCodeSnapshot(), expected.productCodeSnapshot())
                && Objects.equals(current.skuCodeSnapshot(), expected.skuCodeSnapshot())
                && sameDecimal(current.quantity(), expected.quantity())
                && sameDecimal(current.unitPrice(), expected.unitPrice())
                && (blank(expected.sourceLineId())
                        || Objects.equals(current.sourceLineId(), expected.sourceLineId()));
    }

    private static BigDecimal sumLineQuantity(List<SalesOrderLineCommand> lines) {
        BigDecimal total = BigDecimal.ZERO;
        for (SalesOrderLineCommand line : lines) {
            if (line != null && line.quantity() != null) total = total.add(line.quantity());
        }
        return total;
    }

    private static boolean sameDecimal(BigDecimal left, BigDecimal right) {
        if (left == null || right == null) return left == right;
        return left.compareTo(right) == 0;
    }

    private static boolean paymentProjectionComplete(SalesPaymentRecordDetailView current) {
        return current != null
                && current.orderId() != null
                && !blank(current.paymentNo())
                && current.paymentTime() != null
                && current.paidAmount() != null
                && current.paidAmount().compareTo(BigDecimal.ZERO) > 0;
    }

    private static boolean fundDocumentProjectionComplete(
            FundDocumentDetailView current, String directionCode) {
        return current != null
                && !blank(current.documentNo())
                && Objects.equals(current.directionCode(), directionCode)
                && !blank(current.sourceDocumentNo())
                && current.occurredTime() != null
                && !blank(current.documentStatusCode())
                && current.amount() != null
                && current.amount().compareTo(BigDecimal.ZERO) > 0;
    }

    private static boolean shipmentProjectionComplete(SalesShipmentDetailView current) {
        return current != null
                && current.salesOrderId() != null
                && !blank(current.shipmentNo())
                && current.lines() != null
                && !current.lines().isEmpty()
                && current.lines().stream()
                        .allMatch(
                                line ->
                                        line.productId() != null
                                                && line.productVariantId() != null
                                                && line.shippedQuantity() != null
                                                && line.shippedQuantity().compareTo(BigDecimal.ZERO)
                                                        > 0);
    }

    /** 对账预览复用正式同步的商品、金额和映射规则；不落库，不更新游标。 */
    public java.util.function.BiFunction<OrderSummary, OrderDetail, SalesOrderCommand>
            orderReconciliationPreview(UUID tenantId, UUID connectorId) {
        Map<String, EmployeeProjection> employees = new LinkedHashMap<>();
        Map<Long, Optional<String>> regions = new LinkedHashMap<>();
        return (summary, detail) -> {
            Objects.requireNonNull(summary, "订单列表证据不能为空");
            Objects.requireNonNull(detail, "订单明细证据不能为空");
            return prepareSalesOrder(
                            tenantId,
                            connectorId,
                            summary.orderNumber(),
                            summary,
                            detail,
                            employees,
                            true,
                            true,
                            regions)
                    .command();
        };
    }

    List<CachedOrderFacts> cachedOrderFacts(UUID tenantId, UUID connectorId, List<String> orderNumbers) {
        return store.cachedOrderSnapshots(tenantId, connectorId, orderNumbers).stream().map(snapshot -> {
            var payload = snapshot.payload();
            var detail = payload.get("detail") instanceof Map<?, ?>
                    ? mapObject(payload.get("detail")) : payload;
            var list = mapObject(payload.get("list"));
            var customer = first(detail, list, "ClientName", "ClientCompanyName", "CustomerName", "client_name");
            var staffId = first(detail, list, "SalesmanID", "SalesmanId", "salesman_id",
                    "BusinessStaffID", "business_staff_id", "SellerID", "seller_id", "StaffID", "staff_id");
            var name = first(detail, list, "SalesmanName", "salesman_name", "BusinessStaffName",
                    "business_staff_name", "SellerName", "seller_name", "StaffName", "staff_name");
            var employee = staffId == null ? null : store.cachedEmployeeCode(tenantId, connectorId, staffId);
            var orderTime = firstInstant(detail, list, snapshot.mirrorOrderTime(), "OrderDate", "order_date");
            // 技术镜像与 OrderTotal 都可能是折前金额，缺少明确结算额时保留为空。
            var amount = decimal(firstObject(detail, "DiscountTotal"));
            if (amount == null) amount = decimal(firstObject(list, "DiscountTotal"));
            return new CachedOrderFacts(snapshot.orderNo(), customer, employee, name,
                    orderTime == null ? null : orderTime.atZone(SOURCE_ZONE).toLocalDate(), amount);
        }).toList();
    }

    static BigDecimal sourceSettlementAmount(OrderDetail detail, OrderSummary summary) {
        BigDecimal explicit =
                decimal(
                        firstObject(
                                map(detail == null ? null : detail.attributes()), "DiscountTotal"));
        if (explicit != null) return explicit;
        if (detail != null && detail.amount() != null) return detail.amount();
        return summary.amount();
    }

    static String inactiveOrderStatus(String status, Map<String, Object> attributes) {
        String code =
                dhbOrderStatusCode(
                        firstNonBlank(
                                status,
                                first(
                                        attributes,
                                        "OrderStatus",
                                        "orderStatus",
                                        "StatusName",
                                        "status")));
        Object deleted = firstObject(attributes, "is_deleted", "is_delete", "isDeleted", "deleted");
        if ("DELETED".equals(code)
                || deleted != null
                        && Set.of("1", "true")
                                .contains(deleted.toString().trim().toLowerCase(Locale.ROOT)))
            return "DELETED";
        return "CANCELLED".equals(code) ? "CANCELLED" : null;
    }

    /** OrderTotal 是折前商品总额；历史关联与正式订单均使用优惠后结算金额。 */
    static BigDecimal sourceSalesAmount(
            Map<String, Object> content, List<SalesOrderLineCommand> lines) {
        BigDecimal settlement = decimal(firstObject(content, "DiscountTotal"));
        return settlement == null ? salesLinesNetAmount(lines) : settlement;
    }

    private static BigDecimal salesLinesNetAmount(List<SalesOrderLineCommand> lines) {
        return lines.stream()
                .map(
                        line ->
                                line.quantity()
                                        .multiply(line.unitPrice())
                                        .subtract(zeroIfNull(line.discountAmount())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private record OrderPeople(
            EmployeeProjection owner, EmployeeProjection creator, String creatorId, boolean missingOwner) {}

    private OrderPeople orderPeople(
            UUID tenantId,
            UUID connectorId,
            Map<String, Object> content,
            Map<String, Object> list,
            Map<String, EmployeeProjection> employeeCache) {
        List<String> ownerSourceStaffIds =
                candidates(
                        content,
                        list,
                        "SalesmanID",
                        "SalesmanId",
                        "salesmanID",
                        "salesmanId",
                        "salesman_id",
                        "BusinessStaffID",
                        "BusinessStaffId",
                        "businessStaffID",
                        "businessStaffId",
                        "business_staff_id",
                        "SellerID",
                        "SellerId",
                        "sellerID",
                        "sellerId",
                        "seller_id",
                        "SalerID",
                        "SalerId",
                        "salerID",
                        "salerId",
                        "saler_id",
                        "StaffID",
                        "StaffId",
                        "staffID",
                        "staffId",
                        "staff_id",
                        "StaffMobile",
                        "staffMobile",
                        "staff_mobile",
                        "StaffPhone",
                        "staffPhone",
                        "staff_phone");
        List<String> ownerSourceStaffNames =
                candidates(
                        content,
                        list,
                        "SalesmanName",
                        "salesmanName",
                        "salesman_name",
                        "BusinessStaffName",
                        "businessStaffName",
                        "business_staff_name",
                        "SellerName",
                        "sellerName",
                        "seller_name",
                        "SalerName",
                        "salerName",
                        "saler_name",
                        "StaffName",
                        "staffName",
                        "staff_name");
        EmployeeProjection owner =
                resolveEmployee(
                        tenantId,
                        connectorId,
                        ownerSourceStaffIds,
                        ownerSourceStaffNames,
                        employeeCache);
        List<String> sourceCreatorIds =
                candidates(
                        content,
                        list,
                        "CreatorID",
                        "CreatorId",
                        "creatorID",
                        "creatorId",
                        "creator_id",
                        "CreateUserID",
                        "CreateUserId",
                        "createUserID",
                        "createUserId",
                        "create_user_id",
                        "MakerID",
                        "MakerId",
                        "makerID",
                        "makerId",
                        "maker_id",
                        "AdminID",
                        "AdminId",
                        "adminID",
                        "adminId",
                        "admin_id",
                        "OperatorID",
                        "OperatorId",
                        "operatorID",
                        "operatorId",
                        "operator_id",
                        "OperationID",
                        "OperationId",
                        "operationID",
                        "operationId",
                        "operation_id",
                        "UserID",
                        "UserId",
                        "userID",
                        "userId",
                        "user_id",
                        "AccountID",
                        "AccountId",
                        "accountID",
                        "accountId",
                        "AccountsID",
                        "AccountsId",
                        "accountsID",
                        "accountsId",
                        "accounts_id",
                        "LoginName",
                        "loginName",
                        "login_name");
        List<String> sourceCreatorNames =
                candidates(
                        content,
                        list,
                        "CreatorName",
                        "creatorName",
                        "creator_name",
                        "CreateUserName",
                        "createUserName",
                        "create_user_name",
                        "MakerName",
                        "makerName",
                        "maker_name",
                        "AdminName",
                        "adminName",
                        "admin_name",
                        "AdminUser",
                        "adminUser",
                        "admin_user",
                        "OperatorName",
                        "operatorName",
                        "operator_name",
                        "OperationName",
                        "operationName",
                        "operation_name",
                        "UserName",
                        "userName",
                        "user_name",
                        "AccountName",
                        "accountName",
                        "account_name",
                        "accounts_name");
        EmployeeProjection sourceCreator =
                resolveEmployee(
                        tenantId, connectorId, sourceCreatorIds, sourceCreatorNames, employeeCache);
        return new OrderPeople(owner, sourceCreator, firstClean(sourceCreatorIds), ownerSourceStaffIds.stream().allMatch(id -> blank(id) || "0".equals(id)) && ownerSourceStaffNames.isEmpty());
    }

    private com.rigour.order.api.v1.model.HistorySyncModels.CancelledOrderAttribution
            cancelledAttribution(
                    UUID tenantId,
                    UUID connectorId,
                    String sourceNo,
                    Map<String, Object> content,
                    Map<String, Object> list,
                    Map<String, EmployeeProjection> employeeCache,
                    Map<Long, Optional<String>> customerRegionCache) {
        ExternalObjectMapping customer = null;
        try {
            customer =
                    mappingAny(
                            tenantId,
                            connectorId,
                            List.of("CUSTOMER"),
                            candidates(
                                    content,
                                    list,
                                    "ClientGUID",
                                    "ClientNO",
                                    "OrderClientNo",
                                    "ClientNum",
                                    "ClientID",
                                    "customerNumber"),
                            sourceNo,
                            "客户");
        } catch (ProjectionRejected unavailable) {
            // 取消状态仍需接收；客户尚未对应时仅保存来源明确提供的名称和人员。
        }
        OrderPeople people = orderPeople(tenantId, connectorId, content, list, employeeCache);
        String region = customerRegionCode(tenantId, customer, customerRegionCache);
        return new com.rigour.order.api.v1.model.HistorySyncModels.CancelledOrderAttribution(
                customer == null ? null : customer.internalObjectId(),
                customer == null ? null : customer.internalObjectNo(),
                region,
                people.owner().employeeCode(),
                people.owner().employeeName(),
                people.creatorId(),
                people.creator().employeeCode(),
                people.creator().employeeName());
    }

    private PreparedSalesOrder prepareSalesOrder(
            UUID tenantId,
            UUID connectorId,
            String sourceOrderNo,
            OrderSummary summary,
            OrderDetail detail,
            Map<String, EmployeeProjection> employeeCache,
            boolean allowRegionFallback,
            boolean allowOwnerFallback,
            Map<Long, Optional<String>> customerRegionCache) {
        Map<String, Object> list = map(summary == null ? null : summary.attributes());
        Map<String, Object> content = map(detail == null ? null : detail.attributes());
        String sourceStatus =
                firstNonBlank(
                        detail == null ? null : detail.status(),
                        first(
                                content,
                                list,
                                "OrderStatus",
                                "orderStatus",
                                "order_status",
                                "OrderStatusName",
                                "orderStatusName",
                                "order_status_name",
                                "StatusName",
                                "statusName",
                                "status_name",
                                "status"),
                        summary == null ? null : summary.status());
        List<String> customerSourceIds =
                candidates(
                        content,
                        list,
                        "ClientGUID",
                        "clientGUID",
                        "ClientGuid",
                        "clientGuid",
                        "client_guid",
                        "ClientNO",
                        "clientNO",
                        "ClientNum",
                        "clientNum",
                        "client_num",
                        "ClientID",
                        "clientID",
                        "ClientId",
                        "clientId",
                        "customerNumber",
                        "customerNo",
                        "CustomerNo",
                        "customerCode",
                        "CustomerCode",
                        "clientAccount",
                        "ClientAccount");
        ExternalObjectMapping customer =
                mappingAny(
                        tenantId,
                        connectorId,
                        List.of("CUSTOMER"),
                        customerSourceIds,
                        sourceOrderNo,
                        "客户");
        List<SalesOrderLineCommand> lines =
                salesOrderLines(tenantId, connectorId, sourceOrderNo, content);
        String internalStatusCode = requireDhbOrderStatusCode(sourceStatus, sourceOrderNo);
        boolean cancelled = isCancelled(internalStatusCode);
        OrderPeople people = orderPeople(tenantId, connectorId, content, list, employeeCache);
        EmployeeProjection owner = people.owner();
        EmployeeProjection sourceCreator = people.creator();
        List<String> sourceModifierIds =
                candidates(
                        content,
                        list,
                        "ModifierID",
                        "ModifierId",
                        "modifierID",
                        "modifierId",
                        "modifier_id",
                        "UpdateUserID",
                        "UpdateUserId",
                        "updateUserID",
                        "updateUserId",
                        "update_user_id",
                        "UpdateOperatorID",
                        "UpdateOperatorId",
                        "updateOperatorID",
                        "updateOperatorId",
                        "EditUserID",
                        "EditUserId",
                        "editUserID",
                        "editUserId",
                        "edit_user_id",
                        "UpdateAdminID",
                        "UpdateAdminId",
                        "updateAdminID",
                        "updateAdminId");
        List<String> sourceModifierNames =
                candidates(
                        content,
                        list,
                        "ModifierName",
                        "modifierName",
                        "modifier_name",
                        "UpdateUserName",
                        "updateUserName",
                        "update_user_name",
                        "UpdateOperatorName",
                        "updateOperatorName",
                        "update_operator_name",
                        "EditUserName",
                        "editUserName",
                        "edit_user_name",
                        "UpdateAdminName",
                        "updateAdminName",
                        "update_admin_name",
                        "UpdaterName",
                        "updaterName",
                        "updater_name");
        EmployeeProjection sourceModifier =
                resolveEmployee(
                        tenantId,
                        connectorId,
                        sourceModifierIds,
                        sourceModifierNames,
                        employeeCache);
        String areaId = first(content, list, "ClientAreaID", "ClientAreaId");
        var area = allowRegionFallback && !blank(areaId)
                ? store.findActiveMapping(tenantId, connectorId, "CUSTOMER_AREA", areaId) : null;
        String regionCode = area == null ? null : area.internalObjectNo();
        boolean regionFromCustomer = false;
        if (allowRegionFallback && blank(regionCode)) {
            regionCode = customerRegionCode(tenantId, customer, customerRegionCache);
            regionFromCustomer = !blank(regionCode);
        }
        String ownerFallbackReason = null;
        if (allowOwnerFallback && people.missingOwner() && !cancelled && crmCustomerAttributionClient != null) {
            var manager = crmCustomerAttributionClient.cityManager(orderServiceCaller(tenantId), customer.internalObjectId());
            if (manager != null) {
                owner = new EmployeeProjection(manager.employeeCode(), manager.employeeName());
                ownerFallbackReason = manager.reason();
            }
        }
        Instant orderDate =
                sourceBusinessTime(
                        "DHB_ORDER_BUSINESS_TIME_MISSING",
                        "订货宝订单缺少下单/创建时间，不能生成销售订单",
                        "sourceOrderNo",
                        sourceOrderNo,
                        firstInstant(
                                content,
                                list,
                                summary == null ? null : summary.createdAt(),
                                "OrderDate",
                                "order_date",
                                "createdAt"));
        Instant sourceCreatedAt =
                firstInstant(content, list, orderDate, "CreateDate", "createDate");
        Instant sourceUpdatedAt =
                firstInstant(
                        content,
                        list,
                        summary == null ? null : summary.updatedAt(),
                        "UpdateDate",
                        "updateDate",
                        "update_date",
                        "OrderUpdateTime",
                        "order_update_time",
                        "UpdateTime",
                        "update_time",
                        "ModifyTime",
                        "modify_time",
                        "updatedAt");
        BigDecimal orderDiscount =
                salesLinesNetAmount(lines).subtract(sourceSalesAmount(content, lines));
        if (orderDiscount.signum() < 0) {
            throw new ProjectionRejected(
                    "DHB_ORDER_SETTLEMENT_MISMATCH",
                    "订货宝结算金额高于明细折后合计，需核对运费、税费或明细金额",
                    "DETAIL",
                    Map.of("required", "DiscountTotal <= line net amount"),
                    Map.of("sourceOrderNo", sourceOrderNo));
        }
        SalesOrderCommand command =
                new SalesOrderCommand(
                        requiredInternalId(customer, sourceOrderNo, "客户"),
                        SOURCE_SYSTEM_DINGHUOBAO,
                        sourceOrderNo,
                        internalStatusCode,
                        people.creatorId(),
                        sourceCreator.employeeCode(),
                        sourceCreator.employeeName(),
                        customer.internalObjectNo(),
                        firstNonBlank(
                                first(
                                        content,
                                        list,
                                        "ClientName",
                                        "ClientCompanyName",
                                        "client_name"),
                                customer.sourceObjectNo(),
                                customer.internalObjectNo(),
                                "订货宝客户"),
                        first(
                                content,
                                list,
                                "OrderReceiveName",
                                "Consignee",
                                "ReceiverName",
                                "LinkMan"),
                        first(
                                content,
                                list,
                                "OrderReceivePhone",
                                "Mobile",
                                "Phone",
                                "ReceiverPhone"),
                        regionCode,
                        null,
                        owner.employeeName(),
                        owner.employeeCode(),
                        owner.employeeName(),
                        orderDate,
                        null,
                        null,
                        null,
                        null,
                        null,
                        orderDiscount,
                        ownerFallbackReason == null ? first(content, list, "OrderRemark", "Remark", "remark")
                                : (Objects.toString(first(content, list, "OrderRemark", "Remark", "remark"), "") + "\n" + ownerFallbackReason).strip(),
                        lines,
                        !cancelled && shouldSubmit(internalStatusCode),
                        null,
                        sourceOrderNo,
                        sourceCreatedAt,
                        sourceUpdatedAt,
                        firstClean(sourceModifierIds),
                        firstNonBlank(
                                sourceModifier.employeeName(), firstClean(sourceModifierNames)),
                        SYNC_ACTOR,
                        Instant.now());
        return new PreparedSalesOrder(
                sourceOrderNo, sourceStatus, command, cancelled, regionFromCustomer);
    }

    /**
     * 来源订单没有地区时的兜底：读取订单客户在我们系统的当前归属地区编码。
     *
     * <p>只补空、不覆盖已有归属；CRM 不可用时保持为空并让订单进入待核对，不猜测。
     */
    private String customerRegionCode(
            UUID tenantId,
            ExternalObjectMapping customer,
            Map<Long, Optional<String>> customerRegionCache) {
        if (crmCustomerAttributionClient == null
                || customer == null
                || customer.internalObjectId() == null
                || customer.internalObjectId() < 1) {
            return null;
        }
        long customerId = customer.internalObjectId();
        Optional<String> cached =
                customerRegionCache.computeIfAbsent(
                        customerId,
                        id -> {
                            try {
                                return Optional.ofNullable(
                                        crmCustomerAttributionClient.regionCode(
                                                orderServiceCaller(tenantId), id));
                            } catch (RuntimeException error) {
                                log.warn(
                                        "CRM客户归属兜底查询失败，订单地区保持为空 tenantId={} customerId={}"
                                                + " reason={}",
                                        tenantId,
                                        id,
                                        safeMessage(error));
                                return Optional.empty();
                            }
                        });
        return cached.orElse(null);
    }

    private PreparedSalesPayment prepareSalesPayment(
            UUID tenantId,
            UUID connectorId,
            String sourceReceiptNo,
            Receipt receipt,
            Map<String, Object> attributes) {
        String sourceOrderNo = receiptSourceOrderNo(receipt, attributes);
        if (blank(sourceOrderNo)) {
            throw new ProjectionRejected(
                    "DHB_RECEIPT_ORDER_NO_MISSING",
                    "订货宝收款单缺少销售订单号，不能生成销售回款记录",
                    "DETAIL",
                    Map.of("required", "OrdersNum"),
                    Map.of("sourceReceiptNo", sourceReceiptNo));
        }
        ExternalObjectMapping orderMapping =
                store.findActiveMapping(
                        tenantId, connectorId, SOURCE_OBJECT_SALES_ORDER, sourceOrderNo);
        if (orderMapping == null || orderMapping.internalObjectId() == null) {
            throw new ProjectionRejected(
                    "DHB_RECEIPT_ORDER_MAPPING_MISSING",
                    "订货宝收款单找不到对应销售订单映射，需先同步订单",
                    "MAPPING",
                    Map.of("required", "SALES_ORDER mapping"),
                    Map.of("sourceReceiptNo", sourceReceiptNo, "sourceOrderNo", sourceOrderNo));
        }
        BigDecimal amount = receipt == null ? null : receipt.amount();
        if (amount == null)
            amount = decimal(firstObject(attributes, "Amount", "amount", "PaidAmount"));
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new ProjectionRejected(
                    "DHB_RECEIPT_AMOUNT_INVALID",
                    "订货宝收款单金额为空或小于等于0，不能生成销售回款记录",
                    "DETAIL",
                    Map.of("required", "Amount > 0"),
                    Map.of("sourceReceiptNo", sourceReceiptNo));
        }
        Instant paymentTime = receiptBusinessTime(receipt, sourceReceiptNo);
        String status =
                switch (verifiedReceiptStatus(receipt.status())) {
                    case "CONFIRMED" -> "CHECKED";
                    case "RECEIVED" -> "RECEIVED";
                    case "PENDING" -> "PENDING";
                    case "CANCELLED" -> "CANCELLED";
                    default ->
                            throw new ProjectionRejected(
                                    "DHB_RECEIPT_STATUS_MISSING",
                                    "缺少可核实的收款确认状态",
                                    "STATUS",
                                    Map.of(),
                                    Map.of("sourceReceiptNo", sourceReceiptNo));
                };
        SalesPaymentRecordCommand command =
                new SalesPaymentRecordCommand(
                        connectorId,
                        SOURCE_SYSTEM_DINGHUOBAO,
                        sourceReceiptNo,
                        orderMapping.internalObjectId(),
                        null,
                        null,
                        paymentTime,
                        paymentMethodCode(receipt, attributes),
                        amount,
                        List.of(),
                        receiptRemark(receipt, attributes),
                        null,
                        receipt == null ? null : receipt.createdAt(),
                        receipt == null ? null : receipt.updatedAt(),
                        null,
                        null,
                        SYNC_ACTOR,
                        Instant.now(),
                        status,
                        sourceConfirmedBy(
                                "CHECKED".equals(status) ? "CONFIRMED" : status, attributes),
                        sourceConfirmedAt(
                                "CHECKED".equals(status) ? "CONFIRMED" : status, null, attributes));
        return new PreparedSalesPayment(sourceReceiptNo, sourceOrderNo, command);
    }

    private FundDocumentDetailView projectFundReceipt(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            String sourceReceiptNo,
            Receipt receipt,
            Map<String, Object> attributes,
            RawObjectPersistResult raw) {
        ExternalObjectMapping existing =
                store.findActiveMapping(
                        caller.tenantId(),
                        task.connectorId(),
                        SOURCE_OBJECT_FUND_RECEIPT,
                        sourceReceiptNo);
        FundDocumentDetailView current =
                existing == null || existing.internalObjectId() == null
                        ? null
                        : orderProjectionClient.fundDocument(
                                orderServiceCaller(caller.tenantId()), existing.internalObjectId());
        if (existing != null
                && existing.internalObjectId() != null
                && Objects.equals(existing.payloadChecksum(), raw.payloadChecksum())
                && fundDocumentProjectionComplete(current, "RECEIPT")) {
            resolveProjectionIssues(caller, SOURCE_OBJECT_FUND_RECEIPT, sourceReceiptNo);
            return current;
        }
        PreparedFundDocument prepared =
                prepareReceiptFundDocument(task.connector(), sourceReceiptNo, receipt, attributes);
        FundDocumentDetailView projected =
                upsertFundDocument(caller.tenantId(), existing, current, prepared);
        store.upsertExternalObjectMapping(
                caller.tenantId(),
                caller.userId(),
                new ExternalObjectMappingWrite(
                        task.connectorId(),
                        SOURCE_OBJECT_FUND_RECEIPT,
                        sourceReceiptNo,
                        sourceReceiptNo,
                        "ORDER",
                        "FUND_DOCUMENT",
                        projected.id(),
                        projected.documentNo(),
                        "ACTIVE",
                        runId,
                        Instant.now(),
                        raw.payloadChecksum(),
                        null,
                        "订货宝收款单已投影到自研资金收款单"));
        resolveProjectionIssues(caller, SOURCE_OBJECT_FUND_RECEIPT, sourceReceiptNo);
        return projected;
    }

    private PreparedFundDocument prepareReceiptFundDocument(
            UUID tenantId,
            UUID connectorId,
            String sourceReceiptNo,
            Receipt receipt,
            Map<String, Object> attributes) {
        return prepareReceiptFundDocument(
                new Connector(tenantId, connectorId, null, null),
                sourceReceiptNo,
                receipt,
                attributes);
    }

    private PreparedFundDocument prepareReceiptFundDocument(
            Connector connector,
            String sourceReceiptNo,
            Receipt receipt,
            Map<String, Object> attributes) {
        UUID tenantId = connector.tenantId();
        UUID connectorId = connector.connectorId();
        String sourceOrderNo = receiptSourceOrderNo(receipt, attributes);
        ExternalObjectMapping orderMapping =
                blank(sourceOrderNo)
                        ? null
                        : store.findActiveMapping(
                                tenantId, connectorId, SOURCE_OBJECT_SALES_ORDER, sourceOrderNo);
        BigDecimal amount = receipt == null ? null : receipt.amount();
        if (amount == null)
            amount = decimal(firstObject(attributes, "Amount", "amount", "PaidAmount"));
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new ProjectionRejected(
                    "DHB_RECEIPT_AMOUNT_INVALID",
                    "订货宝收款单金额为空或小于等于0，不能生成资金收款单",
                    "DETAIL",
                    Map.of("required", "Amount > 0"),
                    Map.of("sourceReceiptNo", sourceReceiptNo));
        }
        Instant occurredTime = receiptBusinessTime(receipt, sourceReceiptNo);
        String statusCode =
                fundDocumentStatusCode(receipt == null ? null : receipt.status(), attributes);
        String customerNo =
                firstNonBlank(
                        receipt == null ? null : receipt.customerNumber(),
                        first(
                                attributes,
                                "ClientNum",
                                "clientNum",
                                "ClientNO",
                                "ClientNo",
                                "customerNumber"));
        String customerName =
                first(
                        attributes,
                        "ClientName",
                        "ClientCompanyName",
                        "CustomerName",
                        "customerName");
        FundDocumentCommand command =
                new FundDocumentCommand(
                        connectorId,
                        SOURCE_SYSTEM_DINGHUOBAO,
                        "RECEIPT",
                        orderMapping == null ? null : orderMapping.internalObjectId(),
                        sourceOrderNo,
                        null,
                        customerNo,
                        customerName,
                        "CUSTOMER",
                        customerNo,
                        customerName,
                        null,
                        null,
                        occurredTime,
                        paymentMethodCode(receipt, attributes),
                        receiptFundBusinessTypeCode(
                                receipt == null ? null : receipt.businessType(),
                                attributes,
                                sourceOrderNo),
                        statusCode,
                        amount,
                        sourceReceiptNo,
                        sourceOrderNo,
                        receiptPaymentSerialNo(receipt, attributes),
                        receiptBankAccountName(receipt, attributes),
                        receiptBankName(receipt, attributes),
                        receiptBankAccountNo(receipt, attributes),
                        sourceSubmittedAt(receipt == null ? null : receipt.createdAt(), attributes),
                        sourceConfirmedAt(
                                statusCode,
                                receipt == null ? null : receipt.updatedAt(),
                                attributes),
                        "CANCELLED".equals(statusCode)
                                ? List.of()
                                : sourceAttachmentKeys(connector, sourceReceiptNo, attributes),
                        List.of(),
                        receiptRemark(receipt, attributes),
                        null);
        return new PreparedFundDocument(sourceReceiptNo, sourceOrderNo, command);
    }

    private PreparedFundDocument preparePaymentFundDocument(
            UUID tenantId,
            UUID connectorId,
            String sourcePaymentNo,
            Payment payment,
            Map<String, Object> attributes) {
        return preparePaymentFundDocument(
                new Connector(tenantId, connectorId, null, null),
                sourcePaymentNo,
                payment,
                attributes);
    }

    private PreparedFundDocument preparePaymentFundDocument(
            Connector connector,
            String sourcePaymentNo,
            Payment payment,
            Map<String, Object> attributes) {
        UUID tenantId = connector.tenantId();
        UUID connectorId = connector.connectorId();
        String sourceOrderNo = paymentSourceOrderNo(payment, attributes);
        ExternalObjectMapping orderMapping =
                blank(sourceOrderNo)
                        ? null
                        : store.findActiveMapping(
                                tenantId, connectorId, SOURCE_OBJECT_SALES_ORDER, sourceOrderNo);
        BigDecimal amount = payment == null ? null : payment.amount();
        if (amount == null)
            amount = decimal(firstObject(attributes, "Amount", "amount", "PaidAmount"));
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new ProjectionRejected(
                    "DHB_PAYMENT_AMOUNT_INVALID",
                    "订货宝付款单金额为空或小于等于0，不能生成资金付款单",
                    "DETAIL",
                    Map.of("required", "Amount > 0"),
                    Map.of("sourcePaymentNo", sourcePaymentNo));
        }
        Instant occurredTime =
                sourceBusinessTime(
                        "DHB_PAYMENT_BUSINESS_TIME_MISSING",
                        "订货宝付款单缺少交易/创建/更新时间，不能生成资金付款单",
                        "sourcePaymentNo",
                        sourcePaymentNo,
                        payment == null ? null : payment.transactionAt(),
                        payment == null ? null : payment.createdAt(),
                        payment == null ? null : payment.updatedAt());
        String statusCode =
                fundDocumentStatusCode(payment == null ? null : payment.status(), attributes);
        String customerNo =
                firstNonBlank(
                        payment == null ? null : payment.customerNumber(),
                        first(
                                attributes,
                                "ClientNum",
                                "clientNum",
                                "ClientNO",
                                "ClientNo",
                                "customerNumber"));
        String customerName =
                first(
                        attributes,
                        "ClientName",
                        "ClientCompanyName",
                        "CustomerName",
                        "customerName");
        FundDocumentCommand command =
                new FundDocumentCommand(
                        connectorId,
                        SOURCE_SYSTEM_DINGHUOBAO,
                        "PAYMENT",
                        orderMapping == null ? null : orderMapping.internalObjectId(),
                        sourceOrderNo,
                        null,
                        customerNo,
                        customerName,
                        "CUSTOMER",
                        customerNo,
                        customerName,
                        null,
                        null,
                        occurredTime,
                        paymentMethodCode(payment, attributes),
                        paymentFundBusinessTypeCode(
                                payment == null ? null : payment.businessType(), attributes),
                        statusCode,
                        amount,
                        sourcePaymentNo,
                        sourceOrderNo,
                        paymentSerialNo(payment, attributes),
                        paymentBankAccountName(payment, attributes),
                        paymentBankName(payment, attributes),
                        paymentBankAccountNo(payment, attributes),
                        sourceSubmittedAt(payment == null ? null : payment.createdAt(), attributes),
                        sourceConfirmedAt(
                                statusCode,
                                payment == null ? null : payment.updatedAt(),
                                attributes),
                        "CANCELLED".equals(statusCode)
                                ? List.of()
                                : sourceAttachmentKeys(connector, sourcePaymentNo, attributes),
                        List.of(),
                        paymentRemark(payment, attributes),
                        null);
        return new PreparedFundDocument(sourcePaymentNo, sourceOrderNo, command);
    }

    private PreparedSalesShipment prepareSalesShipment(
            UUID tenantId,
            UUID connectorId,
            String sourceShipmentNo,
            Shipment summary,
            ShipmentDetail detail,
            Map<String, Object> payload,
            SalesOrderDetailView salesOrder,
            Long warehouseId, boolean historicalOrder) {
        Map<String, Object> list = map(payload == null ? null : mapObject(payload.get("list")));
        Map<String, Object> content =
                map(payload == null ? null : mapObject(payload.get("detail")));
        String sourceOrderNo = shipmentSourceOrderNo(summary, payload);
        if (blank(sourceOrderNo)) {
            throw new ProjectionRejected(
                    "DHB_SHIPMENT_ORDER_NO_MISSING",
                    "订货宝发货单缺少销售订单号，不能生成销售发货单",
                    "DETAIL",
                    Map.of("required", "OrdersNum"),
                    Map.of("sourceShipmentNo", sourceShipmentNo));
        }
        if (warehouseId == null) {
            var keys = new ArrayList<String>();
            addCandidate(keys, summary == null ? null : summary.warehouseGuid());
            addCandidate(keys, summary == null ? null : summary.warehouseNumber());
            for (var key :
                    candidates(
                            content, "stock_id", "stock_num", "StockID", "StockNum", "stock_guid"))
                addCandidate(keys, key);
            throw new ProjectionRejected(
                    "DHB_SHIPMENT_WAREHOUSE_MAPPING_MISSING",
                    "发货单 "
                            + sourceShipmentNo
                            + " 的仓库尚未关联（来源编号："
                            + String.join("、", keys)
                            + "），请手工补录仓库资料后继续关联",
                    "MAPPING",
                    Map.of("required", "仓库 mapping"),
                    Map.of(
                            "sourceShipmentNo",
                            sourceShipmentNo,
                            "sourceOrderNo",
                            sourceOrderNo,
                            "sourceIds",
                            keys));
        }
        List<SalesShipmentLineCommand> lines =
                shipmentLines(tenantId, connectorId, sourceShipmentNo, content, salesOrder, historicalOrder);
        SalesShipmentCommand command =
                new SalesShipmentCommand(
                        connectorId,
                        SOURCE_SYSTEM_DINGHUOBAO,
                        sourceShipmentNo,
                        salesOrder.id(),
                        warehouseId,
                        null,
                        null,
                        shipmentStatusCode(
                                firstNonBlank(
                                        first(content, list, "status", "Status"),
                                        summary == null ? null : summary.status())),
                        firstNonBlank(
                                summary == null ? null : summary.logisticsName(),
                                first(
                                        content,
                                        list,
                                        "logistics_name",
                                        "LogisticsName",
                                        "logisticsName",
                                        "ExpressName")),
                        firstNonBlank(
                                text(
                                        String.join(
                                                ",",
                                                DhbShipmentTransportMapper.trackingNumbers(
                                                        payload))),
                                summary == null ? null : summary.trackingNumber()),
                        DhbShipmentSourceMapper.time(
                                DhbShipmentSourceMapper.value(payload, "ships_date")),
                        lines,
                        firstNonBlank(
                                summary == null ? null : summary.remark(),
                                first(content, list, "Remark", "remark")),
                        null);
        return new PreparedSalesShipment(sourceShipmentNo, sourceOrderNo, salesOrder, command);
    }

    private PreparedStockOut prepareSalesStockOut(
            UUID connectorId, String sourceShipmentNo, PreparedSalesShipment prepared) {
        SalesOrderDetailView salesOrder = prepared.salesOrder();
        SalesShipmentCommand shipment = prepared.command();
        List<ExternalStockOutProjectionLineCommand> lines =
                shipment.lines().stream()
                        .map(
                                line ->
                                        new ExternalStockOutProjectionLineCommand(
                                                line.salesOrderLineId(),
                                                null,
                                                line.productId(),
                                                line.productVariantId(),
                                                line.productCodeSnapshot(),
                                                line.skuCodeSnapshot(),
                                                line.productNameSnapshot(),
                                                line.unitCode(),
                                                line.shippedQuantity(),
                                                line.remark()))
                        .toList();
        ExternalStockOutProjectionCommand command =
                new ExternalStockOutProjectionCommand(
                        connectorId,
                        SOURCE_SYSTEM_DINGHUOBAO,
                        sourceShipmentNo,
                        "SALES",
                        shipment.warehouseId(),
                        salesOrder.id(),
                        salesOrder.orderNo(),
                        null,
                        null,
                        salesOrder.customerId(),
                        salesOrder.customerNameSnapshot(),
                        shipment.shipTime(),
                        lines,
                        false,
                        firstNonBlank(shipment.remark(), "订货宝销售出库 " + sourceShipmentNo));
        return new PreparedStockOut(sourceShipmentNo, "SALES", command);
    }

    private PreparedTransferOrder prepareTransferOrder(
            UUID tenantId,
            UUID connectorId,
            String sourceTransferNo,
            TransferOrder transfer,
            Map<String, Object> payload,
            Map<String, EmployeeProjection> employeeCache) {
        Map<String, Object> attributes = map(transfer == null ? null : transfer.attributes());
        Long sourceWarehouseId =
                transferWarehouseId(
                        tenantId,
                        connectorId,
                        sourceTransferNo,
                        "调拨调出仓库",
                        transfer == null ? null : transfer.sourceWarehouseId(),
                        transfer == null ? null : transfer.sourceWarehouseNumber(),
                        attributes,
                        "ships_stock_id",
                        "ships_stock_guid",
                        "ships_stock_num",
                        "source_stock_id",
                        "source_stock_guid",
                        "source_stock_num",
                        "stock_id",
                        "stock_guid",
                        "stock_num");
        Long targetWarehouseId =
                transferWarehouseId(
                        tenantId,
                        connectorId,
                        sourceTransferNo,
                        "调拨调入仓库",
                        transfer == null ? null : transfer.targetWarehouseId(),
                        transfer == null ? null : transfer.targetWarehouseNumber(),
                        attributes,
                        "warehouse_stock_id",
                        "warehouse_stock_guid",
                        "warehouse_stock_num",
                        "target_stock_id",
                        "target_stock_guid",
                        "target_stock_num",
                        "in_stock_id",
                        "in_stock_guid",
                        "in_stock_num");
        List<String> outboundStaffIds = new ArrayList<>();
        List<String> outboundStaffNames = new ArrayList<>();
        addCandidate(
                outboundStaffIds, transfer == null ? null : transfer.outboundOperatorStaffId());
        addCandidate(
                outboundStaffNames, transfer == null ? null : transfer.outboundOperatorStaffName());
        EmployeeProjection outboundOperator =
                resolveEmployee(
                        tenantId, connectorId, outboundStaffIds, outboundStaffNames, employeeCache);
        List<String> inboundStaffIds = new ArrayList<>();
        List<String> inboundStaffNames = new ArrayList<>();
        addCandidate(inboundStaffIds, transfer == null ? null : transfer.inboundOperatorStaffId());
        addCandidate(
                inboundStaffNames, transfer == null ? null : transfer.inboundOperatorStaffName());
        EmployeeProjection inboundOperator =
                resolveEmployee(
                        tenantId, connectorId, inboundStaffIds, inboundStaffNames, employeeCache);
        List<ExternalTransferOrderProjectionLineCommand> lines =
                transferOrderProjectionLines(
                        tenantId,
                        connectorId,
                        sourceTransferNo,
                        transfer == null ? List.of() : transfer.lines());
        ExternalTransferOrderProjectionCommand command =
                new ExternalTransferOrderProjectionCommand(
                        connectorId,
                        SOURCE_SYSTEM_DINGHUOBAO,
                        sourceTransferNo,
                        sourceWarehouseId,
                        targetWarehouseId,
                        sourceBusinessTime(
                                "DHB_TRANSFER_BUSINESS_TIME_MISSING",
                                "订货宝调拨主单缺少创建时间，不能生成ERP调拨单",
                                "sourceTransferNo",
                                sourceTransferNo,
                                transfer == null ? null : transfer.createdAt()),
                        firstNonBlank(
                                transfer == null ? null : transfer.transferStatusName(),
                                transfer == null ? null : transfer.transferStatus()),
                        firstNonBlank(
                                transfer == null ? null : transfer.reviewStatusName(),
                                transfer == null ? null : transfer.reviewStatus()),
                        outboundOperator.employeeCode(),
                        firstNonBlank(
                                outboundOperator.employeeName(),
                                transfer == null ? null : transfer.outboundOperatorStaffName()),
                        inboundOperator.employeeCode(),
                        firstNonBlank(
                                inboundOperator.employeeName(),
                                transfer == null ? null : transfer.inboundOperatorStaffName()),
                        lines,
                        firstNonBlank(
                                transfer == null ? null : transfer.remark(),
                                first(
                                        map(
                                                payload == null
                                                        ? null
                                                        : mapObject(payload.get("detail"))),
                                        "remark",
                                        "internal_comtion"),
                                "订货宝调拨主单 " + sourceTransferNo));
        return new PreparedTransferOrder(
                sourceTransferNo,
                sourceWarehouseId,
                targetWarehouseId,
                command.sourceCreatedAt(),
                command.outboundOperatorStaffCode(),
                command.outboundOperatorStaffName(),
                command.inboundOperatorStaffCode(),
                command.inboundOperatorStaffName(),
                lines,
                command);
    }

    private ProjectedTransferOrder projectExternalTransferOrder(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            RawObjectPersistResult raw,
            ExternalObjectMapping existing,
            PreparedTransferOrder prepared) {
        if (existing != null
                && existing.internalObjectId() != null
                && existing.internalObjectNo() != null
                && !Objects.equals(existing.sourceObjectId(), prepared.sourceTransferNo())) {
            store.upsertExternalObjectMapping(
                    caller.tenantId(),
                    caller.userId(),
                    new ExternalObjectMappingWrite(
                            task.connectorId(),
                            SOURCE_OBJECT_ERP_TRANSFER_ORDER,
                            prepared.sourceTransferNo(),
                            prepared.sourceTransferNo(),
                            "ERP",
                            "TRANSFER_ORDER",
                            existing.internalObjectId(),
                            existing.internalObjectNo(),
                            "ACTIVE",
                            runId,
                            Instant.now(),
                            raw.payloadChecksum(),
                            null,
                            "订货宝调拨主单已关联历史FH反推ERP调拨单"));
            resolveProjectionIssues(
                    caller, SOURCE_OBJECT_ERP_TRANSFER_ORDER, prepared.sourceTransferNo());
            return new ProjectedTransferOrder(
                    existing.internalObjectId(), existing.internalObjectNo(), true);
        }
        if (existing != null
                && existing.internalObjectId() != null
                && existing.internalObjectNo() != null
                && Objects.equals(existing.payloadChecksum(), raw.payloadChecksum())) {
            resolveProjectionIssues(
                    caller, SOURCE_OBJECT_ERP_TRANSFER_ORDER, prepared.sourceTransferNo());
            return new ProjectedTransferOrder(
                    existing.internalObjectId(), existing.internalObjectNo(), true);
        }
        if (erpStockOutProjectionClient == null) {
            throw new ProjectionRejected(
                    "DHB_TRANSFER_ERP_CLIENT_MISSING",
                    "订货宝调拨主单需要投影到ERP调拨单，但Integration未配置ERP客户端",
                    "CONFIG",
                    Map.of("required", "ErpStockOutProjectionClient"),
                    Map.of("sourceTransferNo", prepared.sourceTransferNo()));
        }
        InternalTransferOrderDetailView projected =
                erpStockOutProjectionClient.upsertExternalTransferOrder(
                        orderServiceCaller(caller.tenantId()), prepared.command());
        store.upsertExternalObjectMapping(
                caller.tenantId(),
                caller.userId(),
                new ExternalObjectMappingWrite(
                        task.connectorId(),
                        SOURCE_OBJECT_ERP_TRANSFER_ORDER,
                        prepared.sourceTransferNo(),
                        prepared.sourceTransferNo(),
                        "ERP",
                        "TRANSFER_ORDER",
                        projected.id(),
                        projected.transferNo(),
                        "ACTIVE",
                        runId,
                        Instant.now(),
                        raw.payloadChecksum(),
                        null,
                        "订货宝调拨主单已投影到ERP调拨单"));
        resolveProjectionIssues(
                caller, SOURCE_OBJECT_ERP_TRANSFER_ORDER, prepared.sourceTransferNo());
        return new ProjectedTransferOrder(projected.id(), projected.transferNo(), false);
    }

    private ExternalObjectMapping legacyTransferMapping(
            CallerIdentity caller, SyncTaskContext task, TransferOrder detail) {
        for (TransferStockOutVoucher voucher :
                detail == null ? List.<TransferStockOutVoucher>of() : detail.stockOutVouchers()) {
            String sourceVoucherNo = firstNonBlank(voucher.voucherNumber(), voucher.sourceId());
            if (blank(sourceVoucherNo)) {
                continue;
            }
            ExternalObjectMapping mapping =
                    store.findActiveMapping(
                            caller.tenantId(),
                            task.connectorId(),
                            SOURCE_OBJECT_ERP_TRANSFER_ORDER,
                            sourceVoucherNo);
            if (mapping != null
                    && mapping.internalObjectId() != null
                    && mapping.internalObjectNo() != null) {
                return mapping;
            }
        }
        return null;
    }

    private PreparedTransferStockOut prepareTransferStockOutFromTransfer(
            UUID tenantId,
            UUID connectorId,
            PreparedTransferOrder transfer,
            ProjectedTransferOrder projected,
            TransferStockOutVoucher voucher) {
        String sourceShipmentNo =
                firstNonBlank(
                        voucher == null ? null : voucher.voucherNumber(),
                        voucher == null ? null : voucher.sourceId());
        if (blank(sourceShipmentNo)) {
            throw new ProjectionRejected(
                    "DHB_TRANSFER_STOCK_OUT_NO_MISSING",
                    "订货宝调拨出库凭证缺少单号，不能投影到ERP出库单",
                    "DETAIL",
                    Map.of("required", "stock out voucher number"),
                    Map.of("sourceTransferNo", transfer.sourceTransferNo()));
        }
        List<ExternalTransferStockOutProjectionLineCommand> lines =
                transferStockOutProjectionLines(
                        tenantId, connectorId, sourceShipmentNo, transfer, voucher);
        ExternalTransferStockOutProjectionCommand command =
                new ExternalTransferStockOutProjectionCommand(
                        connectorId,
                        SOURCE_SYSTEM_DINGHUOBAO,
                        sourceShipmentNo,
                        transfer.sourceTransferNo(),
                        projected.transferOrderId(),
                        transfer.sourceWarehouseId(),
                        transfer.targetWarehouseId(),
                        firstNonNull(
                                voucher == null ? null : voucher.createdAt(),
                                transfer.sourceCreatedAt()),
                        Boolean.FALSE,
                        transfer.outboundOperatorStaffCode(),
                        transfer.outboundOperatorStaffName(),
                        transfer.inboundOperatorStaffCode(),
                        transfer.inboundOperatorStaffName(),
                        lines,
                        "订货宝调拨出库 " + sourceShipmentNo + " 来源调拨单 " + transfer.sourceTransferNo());
        return new PreparedTransferStockOut(sourceShipmentNo, transfer.sourceTransferNo(), command);
    }

    private PreparedTransferStockIn prepareTransferStockInFromTransfer(
            PreparedTransferOrder transfer,
            ProjectedTransferOrder projected,
            TransferStockInVoucher voucher) {
        String sourceStockInNo =
                firstNonBlank(
                        voucher == null ? null : voucher.voucherNumber(),
                        voucher == null ? null : voucher.sourceId());
        if (blank(sourceStockInNo)) {
            throw new ProjectionRejected(
                    "DHB_TRANSFER_STOCK_IN_NO_MISSING",
                    "订货宝调拨入库凭证缺少单号，不能投影到ERP入库单",
                    "DETAIL",
                    Map.of("required", "stock in voucher number"),
                    Map.of("sourceTransferNo", transfer.sourceTransferNo()));
        }
        ExternalTransferStockInProjectionCommand command =
                new ExternalTransferStockInProjectionCommand(
                        transfer.command().connectorId(),
                        SOURCE_SYSTEM_DINGHUOBAO,
                        sourceStockInNo,
                        transfer.sourceTransferNo(),
                        projected.transferOrderId(),
                        firstNonNull(
                                voucher == null ? null : voucher.createdAt(),
                                transfer.sourceCreatedAt()),
                        "订货宝调拨入库 " + sourceStockInNo + " 来源调拨单 " + transfer.sourceTransferNo());
        return new PreparedTransferStockIn(sourceStockInNo, transfer.sourceTransferNo(), command);
    }

    private ProjectedTransferStockIn projectExternalTransferStockIn(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            RawObjectPersistResult raw,
            ExternalObjectMapping existing,
            PreparedTransferStockIn prepared) {
        if (existing != null
                && existing.internalObjectId() != null
                && existing.internalObjectNo() != null) {
            resolveProjectionIssues(caller, SOURCE_OBJECT_ERP_STOCK_IN, prepared.sourceStockInNo());
            return new ProjectedTransferStockIn(
                    existing.internalObjectId(), existing.internalObjectNo(), true);
        }
        if (erpStockOutProjectionClient == null) {
            throw new ProjectionRejected(
                    "DHB_TRANSFER_ERP_CLIENT_MISSING",
                    "订货宝调拨入库需要投影到ERP，但Integration未配置ERP客户端",
                    "CONFIG",
                    Map.of("required", "ErpStockOutProjectionClient"),
                    Map.of(
                            "sourceStockInNo",
                            prepared.sourceStockInNo(),
                            "sourceTransferNo",
                            prepared.transferSourceDocumentNo()));
        }
        InternalTransferOrderDetailView projected =
                erpStockOutProjectionClient.confirmExternalTransferStockIn(
                        orderServiceCaller(caller.tenantId()), prepared.command());
        store.upsertExternalObjectMapping(
                caller.tenantId(),
                caller.userId(),
                new ExternalObjectMappingWrite(
                        task.connectorId(),
                        SOURCE_OBJECT_ERP_STOCK_IN,
                        prepared.sourceStockInNo(),
                        prepared.sourceStockInNo(),
                        "ERP",
                        "STOCK_IN_ORDER",
                        projected.stockInOrderId(),
                        projected.stockInNo(),
                        "ACTIVE",
                        runId,
                        Instant.now(),
                        raw.payloadChecksum(),
                        null,
                        "订货宝调拨入库已投影到ERP统一入库单"));
        resolveProjectionIssues(caller, SOURCE_OBJECT_ERP_STOCK_IN, prepared.sourceStockInNo());
        return new ProjectedTransferStockIn(
                projected.stockInOrderId(), projected.stockInNo(), false);
    }

    private Long transferWarehouseId(
            UUID tenantId,
            UUID connectorId,
            String sourceTransferNo,
            String label,
            String typedSourceId,
            String typedSourceNo,
            Map<String, Object> attributes,
            String... attributeKeys) {
        List<String> values = new ArrayList<>();
        addCandidate(values, typedSourceId);
        addCandidate(values, typedSourceNo);
        values.addAll(candidates(attributes, attributeKeys));
        if (values.isEmpty()) {
            throw new ProjectionRejected(
                    "DHB_TRANSFER_WAREHOUSE_MISSING",
                    "订货宝调拨单缺少" + label + "来源编码，不能生成ERP调拨单",
                    "DETAIL",
                    Map.of("required", label + " source id or number"),
                    Map.of("sourceTransferNo", sourceTransferNo));
        }
        try {
            ExternalObjectMapping mapping =
                    mappingAny(
                            tenantId,
                            connectorId,
                            List.of("WAREHOUSE"),
                            values,
                            sourceTransferNo,
                            label);
            Long internalObjectId = mapping.internalObjectId();
            if (internalObjectId == null) {
                throw new ProjectionRejected(
                        "DHB_TRANSFER_WAREHOUSE_MAPPING_MISSING",
                        "订货宝调拨单" + label + "映射缺少我方仓库ID，不能生成ERP调拨单",
                        "MAPPING",
                        Map.of("required", label + " WAREHOUSE internalObjectId"),
                        Map.of(
                                "sourceTransferNo",
                                sourceTransferNo,
                                "warehouseCandidates",
                                values));
            }
            return internalObjectId;
        } catch (ProjectionRejected error) {
            throw new ProjectionRejected(
                    "DHB_TRANSFER_WAREHOUSE_MAPPING_MISSING",
                    "订货宝调拨单" + label + "缺少我方仓库映射，不能生成ERP调拨单",
                    "MAPPING",
                    Map.of("required", label + " WAREHOUSE mapping"),
                    Map.of("sourceTransferNo", sourceTransferNo, "warehouseCandidates", values));
        }
    }

    private List<ExternalTransferOrderProjectionLineCommand> transferOrderProjectionLines(
            UUID tenantId,
            UUID connectorId,
            String sourceTransferNo,
            List<TransferOrderLine> lines) {
        if (lines == null || lines.isEmpty()) {
            throw new ProjectionRejected(
                    "DHB_TRANSFER_LINE_MISSING",
                    "订货宝调拨主单缺少商品明细，不能生成ERP调拨单",
                    "DETAIL",
                    Map.of("required", "transfer lines"),
                    Map.of("sourceTransferNo", sourceTransferNo));
        }
        return inventoryStockOutLines(
                        tenantId,
                        connectorId,
                        sourceTransferNo,
                        lineContent(transferOrderLinePayloads(lines)))
                .stream()
                .map(
                        line ->
                                new ExternalTransferOrderProjectionLineCommand(
                                        line.productId(),
                                        line.productVariantId(),
                                        line.productCodeSnapshot(),
                                        line.skuCodeSnapshot(),
                                        line.productNameSnapshot(),
                                        line.unitCode(),
                                        line.quantity(),
                                        line.remark()))
                .toList();
    }

    private List<ExternalTransferStockOutProjectionLineCommand> transferStockOutProjectionLines(
            UUID tenantId,
            UUID connectorId,
            String sourceShipmentNo,
            PreparedTransferOrder transfer,
            TransferStockOutVoucher voucher) {
        if (voucher == null || voucher.lines().isEmpty()) {
            return transfer.lines().stream()
                    .map(
                            line ->
                                    new ExternalTransferStockOutProjectionLineCommand(
                                            line.productId(),
                                            line.productVariantId(),
                                            line.productCodeSnapshot(),
                                            line.variantCodeSnapshot(),
                                            line.productNameSnapshot(),
                                            line.unitCode(),
                                            line.quantity(),
                                            line.remark()))
                    .toList();
        }
        return inventoryStockOutLines(
                        tenantId,
                        connectorId,
                        sourceShipmentNo,
                        lineContent(transferStockOutVoucherLinePayloads(voucher.lines())))
                .stream()
                .map(
                        line ->
                                new ExternalTransferStockOutProjectionLineCommand(
                                        line.productId(),
                                        line.productVariantId(),
                                        line.productCodeSnapshot(),
                                        line.skuCodeSnapshot(),
                                        line.productNameSnapshot(),
                                        line.unitCode(),
                                        line.quantity(),
                                        line.remark()))
                .toList();
    }

    private static Map<String, Object> lineContent(List<Map<String, Object>> rows) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("list", rows == null ? List.of() : rows);
        return content;
    }

    private static List<Map<String, Object>> transferOrderLinePayloads(
            List<TransferOrderLine> lines) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (TransferOrderLine line : lines == null ? List.<TransferOrderLine>of() : lines) {
            if (line == null) continue;
            Map<String, Object> row = map(line.attributes());
            putPayloadValue(row, "goods_id", line.productSourceId());
            putPayloadValue(row, "goods_num", line.productCode());
            putPayloadValue(row, "goods_name", line.productName());
            putPayloadValue(row, "options_id", line.skuSourceId());
            putPayloadValue(row, "options_goods_num", line.skuCode());
            putPayloadValue(row, "options_name", line.skuName());
            putPayloadValue(row, "base_units", line.unitName());
            putPayloadValue(row, "container_units", line.containerUnitName());
            putPayloadValue(row, "conversion_number", line.conversionNumber());
            putPayloadValue(row, "transfer_number", line.quantity());
            putPayloadValue(row, "remark", line.remark());
            rows.add(row);
        }
        return List.copyOf(rows);
    }

    private static List<Map<String, Object>> transferStockOutVoucherLinePayloads(
            List<TransferStockOutVoucherLine> lines) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (TransferStockOutVoucherLine line :
                lines == null ? List.<TransferStockOutVoucherLine>of() : lines) {
            if (line == null) continue;
            Map<String, Object> row = map(line.attributes());
            putPayloadValue(row, "goods_id", line.productSourceId());
            putPayloadValue(row, "goods_num", line.productCode());
            putPayloadValue(row, "goods_name", line.productName());
            putPayloadValue(row, "options_id", line.skuSourceId());
            putPayloadValue(row, "options_goods_num", line.skuCode());
            putPayloadValue(row, "options_name", line.skuName());
            putPayloadValue(row, "base_units", line.unitName());
            putPayloadValue(row, "container_units", line.containerUnitName());
            putPayloadValue(row, "conversion_number", line.conversionNumber());
            putPayloadValue(row, "ships_number", line.quantity());
            putPayloadValue(row, "remark", line.remark());
            rows.add(row);
        }
        return List.copyOf(rows);
    }

    private static List<Map<String, Object>> transferStockInVoucherLinePayloads(
            List<TransferStockInVoucherLine> lines) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (TransferStockInVoucherLine line :
                lines == null ? List.<TransferStockInVoucherLine>of() : lines) {
            if (line == null) continue;
            Map<String, Object> row = map(line.attributes());
            putPayloadValue(row, "goods_id", line.productSourceId());
            putPayloadValue(row, "goods_num", line.productCode());
            putPayloadValue(row, "goods_name", line.productName());
            putPayloadValue(row, "options_id", line.skuSourceId());
            putPayloadValue(row, "options_goods_num", line.skuCode());
            putPayloadValue(row, "options_name", line.skuName());
            putPayloadValue(row, "base_units", line.unitName());
            putPayloadValue(row, "container_units", line.containerUnitName());
            putPayloadValue(row, "conversion_number", line.conversionNumber());
            putPayloadValue(row, "warehousing_number", line.quantity());
            putPayloadValue(row, "remark", line.remark());
            rows.add(row);
        }
        return List.copyOf(rows);
    }

    private static void putPayloadValue(Map<String, Object> row, String key, Object value) {
        if (row == null || row.containsKey(key) || value == null) {
            return;
        }
        if (value instanceof String text && text.isBlank()) {
            return;
        }
        row.put(key, value);
    }

    private PreparedTransferStockOut prepareTransferStockOut(
            UUID tenantId,
            UUID connectorId,
            String sourceShipmentNo,
            Shipment summary,
            ShipmentDetail detail,
            Map<String, Object> payload,
            Map<String, EmployeeProjection> employeeCache) {
        Map<String, Object> list = map(payload == null ? null : mapObject(payload.get("list")));
        Map<String, Object> content =
                map(payload == null ? null : mapObject(payload.get("detail")));
        EmployeeProjection outboundOperator =
                operatorEmployee(tenantId, connectorId, employeeCache, content, list);
        Long sourceWarehouseId =
                warehouseId(tenantId, connectorId, sourceShipmentNo, summary, content, list);
        if (sourceWarehouseId == null) {
            throw new ProjectionRejected(
                    "DHB_TRANSFER_SOURCE_WAREHOUSE_MAPPING_MISSING",
                    "订货宝调拨出库缺少来源仓库映射，不能反推我方调拨单",
                    "MAPPING",
                    Map.of("required", "source warehouse mapping"),
                    Map.of("sourceShipmentNo", sourceShipmentNo));
        }
        Long targetWarehouseId =
                targetWarehouseId(tenantId, connectorId, sourceShipmentNo, content, list);
        TransferInboundMatch inboundMatch = null;
        if (targetWarehouseId == null) {
            inboundMatch =
                    resolveTransferInboundReceipt(
                            tenantId,
                            connectorId,
                            sourceShipmentNo,
                            sourceWarehouseId,
                            summary,
                            detail,
                            content,
                            employeeCache);
            targetWarehouseId = inboundMatch == null ? null : inboundMatch.targetWarehouseId();
            if (targetWarehouseId == null) {
                throw new ProjectionRejected(
                        "DHB_TRANSFER_TARGET_WAREHOUSE_MAPPING_MISSING",
                        "订货宝调拨出库缺少目标仓库映射，不能反推我方调拨单",
                        "MAPPING",
                        Map.of(
                                "required",
                                "target warehouse mapping or unique transfer inbound receipt"),
                        Map.of("sourceShipmentNo", sourceShipmentNo));
            }
        }
        List<ExternalTransferStockOutProjectionLineCommand> lines =
                inventoryStockOutLines(tenantId, connectorId, sourceShipmentNo, content).stream()
                        .map(
                                line ->
                                        new ExternalTransferStockOutProjectionLineCommand(
                                                line.productId(),
                                                line.productVariantId(),
                                                line.productCodeSnapshot(),
                                                line.skuCodeSnapshot(),
                                                line.productNameSnapshot(),
                                                line.unitCode(),
                                                line.quantity(),
                                                line.remark()))
                        .toList();
        ExternalTransferStockOutProjectionCommand command =
                new ExternalTransferStockOutProjectionCommand(
                        connectorId,
                        SOURCE_SYSTEM_DINGHUOBAO,
                        sourceShipmentNo,
                        sourceWarehouseId,
                        targetWarehouseId,
                        shipmentStockOutTime(sourceShipmentNo, summary, detail, content, list),
                        Boolean.FALSE,
                        outboundOperator.employeeCode(),
                        outboundOperator.employeeName(),
                        inboundMatch == null ? null : inboundMatch.operatorStaffCode(),
                        inboundMatch == null ? null : inboundMatch.operatorStaffName(),
                        lines,
                        firstNonBlank(
                                transferRemark(content, list, inboundMatch),
                                "订货宝调拨出库 " + sourceShipmentNo));
        return new PreparedTransferStockOut(sourceShipmentNo, null, command);
    }

    private TransferInboundMatch resolveTransferInboundReceipt(
            UUID tenantId,
            UUID connectorId,
            String sourceShipmentNo,
            Long sourceWarehouseId,
            Shipment summary,
            ShipmentDetail detail,
            Map<String, Object> stockOutContent,
            Map<String, EmployeeProjection> employeeCache) {
        TransferLineSignature stockOutSignature =
                transferLineSignature(
                        stockOutContent,
                        "body",
                        "Body",
                        "Products",
                        "OrderProduct",
                        "OrderProducts",
                        "Goods",
                        "list",
                        "details");
        if (stockOutSignature.empty()) return null;
        Instant stockOutTime =
                shipmentStockOutTime(sourceShipmentNo, summary, detail, stockOutContent, Map.of());
        List<TransferInboundMatch> rawMatches =
                store.findTransferInboundReceiptCandidates(tenantId, connectorId, 1000).stream()
                        .filter(candidate -> transferInboundReceipt(candidate.payload()))
                        .filter(
                                candidate ->
                                        stockOutSignature.equals(
                                                transferLineSignature(
                                                        candidate.payload(),
                                                        "list_detail",
                                                        "ListDetail",
                                                        "details",
                                                        "Details",
                                                        "body",
                                                        "Body",
                                                        "list",
                                                        "List")))
                        .map(
                                candidate ->
                                        transferInboundMatch(
                                                tenantId,
                                                connectorId,
                                                sourceShipmentNo,
                                                sourceWarehouseId,
                                                stockOutTime,
                                                candidate,
                                                employeeCache))
                        .filter(Objects::nonNull)
                        .toList();
        List<TransferInboundMatch> matches = distinctTransferInboundMatches(rawMatches);
        if (matches.isEmpty()) return null;
        if (matches.size() > 1) {
            ManualResolution resolution =
                    store.findActiveManualResolution(
                            tenantId,
                            connectorId,
                            MANUAL_RESOLUTION_TRANSFER_INBOUND_RECEIPT,
                            SOURCE_OBJECT_ERP_STOCK_OUT,
                            sourceShipmentNo);
            if (resolution != null) {
                return transferInboundMatchByManualResolution(
                        sourceShipmentNo, resolution, matches);
            }
            throw new ProjectionRejected(
                    "DHB_TRANSFER_INBOUND_AMBIGUOUS",
                    "订货宝调拨出库匹配到多个调拨入库候选，不能按时间猜目标仓库",
                    "RECONCILIATION",
                    Map.of("required", "unique transfer inbound receipt by line signature"),
                    Map.of(
                            "sourceShipmentNo",
                            sourceShipmentNo,
                            "manualResolutionType",
                            MANUAL_RESOLUTION_TRANSFER_INBOUND_RECEIPT,
                            "manualResolutionSourceObjectType",
                            SOURCE_OBJECT_ERP_STOCK_OUT,
                            "manualResolutionSelectedSourceObjectType",
                            RAW_OBJECT_WAREHOUSING_RECEIPT,
                            "rawCandidateCount",
                            rawMatches.size(),
                            "candidateReceipts",
                            matches.stream().map(TransferInboundMatch::sourceReceiptNo).toList()));
        }
        return matches.getFirst();
    }

    private static List<TransferInboundMatch> distinctTransferInboundMatches(
            List<TransferInboundMatch> matches) {
        Map<String, TransferInboundMatch> unique = new LinkedHashMap<>();
        for (TransferInboundMatch match : matches) {
            String sourceReceiptNo = firstNonBlank(match.sourceReceiptNo());
            if (sourceReceiptNo == null) continue;
            unique.putIfAbsent(sourceReceiptNo, match);
        }
        return List.copyOf(unique.values());
    }

    private TransferInboundMatch transferInboundMatchByManualResolution(
            String sourceShipmentNo,
            ManualResolution resolution,
            List<TransferInboundMatch> matches) {
        String selected = resolution.selectedSourceId();
        for (TransferInboundMatch match : matches) {
            if (Objects.equals(match.sourceReceiptNo(), selected)) {
                return match.withManualResolutionId(resolution.id());
            }
        }
        throw new ProjectionRejected(
                "DHB_TRANSFER_MANUAL_RESOLUTION_STALE",
                "订货宝调拨人工裁决选择的入库单已不在当前候选集中，需重新确认",
                "RECONCILIATION",
                Map.of(
                        "required",
                        "selected inbound receipt must be present in current candidates"),
                Map.of(
                        "sourceShipmentNo",
                        sourceShipmentNo,
                        "manualResolutionId",
                        resolution.id().toString(),
                        "selectedSourceObjectType",
                        safeValue(resolution.selectedSourceObjectType()),
                        "selectedSourceId",
                        safeValue(selected),
                        "candidateReceipts",
                        matches.stream().map(TransferInboundMatch::sourceReceiptNo).toList()));
    }

    private TransferInboundMatch transferInboundMatch(
            UUID tenantId,
            UUID connectorId,
            String sourceShipmentNo,
            Long sourceWarehouseId,
            Instant stockOutTime,
            TransferInboundReceiptCandidate candidate,
            Map<String, EmployeeProjection> employeeCache) {
        Map<String, Object> payload = candidate.payload();
        List<String> warehouseCandidates =
                candidates(
                        payload,
                        "StockID",
                        "StockId",
                        "stockId",
                        "stock_id",
                        "StockGuid",
                        "StockGUID",
                        "stockGuid",
                        "stock_guid",
                        "StockNum",
                        "stockNum",
                        "stock_num",
                        "StockNO",
                        "StockNo",
                        "stockNo",
                        "stock_no");
        if (warehouseCandidates.isEmpty()) {
            throw new ProjectionRejected(
                    "DHB_TRANSFER_INBOUND_WAREHOUSE_MISSING",
                    "订货宝调拨入库单缺少入库仓库，不能反推调拨目标仓",
                    "DETAIL",
                    Map.of("required", "inbound warehouse"),
                    Map.of(
                            "sourceShipmentNo",
                            sourceShipmentNo,
                            "sourceReceiptNo",
                            firstNonBlank(candidate.sourceNo(), candidate.sourceId())));
        }
        ExternalObjectMapping warehouse;
        try {
            warehouse =
                    mappingAny(
                            tenantId,
                            connectorId,
                            List.of("WAREHOUSE"),
                            warehouseCandidates,
                            sourceShipmentNo,
                            "调拨入库仓库");
        } catch (ProjectionRejected exception) {
            throw new ProjectionRejected(
                    "DHB_TRANSFER_INBOUND_WAREHOUSE_MAPPING_MISSING",
                    "订货宝调拨入库仓库缺少我方仓库映射，不能反推调拨目标仓",
                    "MAPPING",
                    Map.of("required", "WAREHOUSE mapping"),
                    Map.of(
                            "sourceShipmentNo",
                            sourceShipmentNo,
                            "sourceReceiptNo",
                            firstNonBlank(candidate.sourceNo(), candidate.sourceId()),
                            "warehouseCandidates",
                            warehouseCandidates));
        }
        if (Objects.equals(sourceWarehouseId, warehouse.internalObjectId())) {
            return null;
        }
        EmployeeProjection inboundOperator =
                operatorEmployee(tenantId, connectorId, employeeCache, payload);
        return new TransferInboundMatch(
                firstNonBlank(candidate.sourceNo(), candidate.sourceId()),
                warehouse.internalObjectId(),
                firstNonBlank(warehouse.internalObjectNo(), warehouse.sourceObjectNo()),
                transferInboundTime(candidate),
                stockOutTime,
                inboundOperator.employeeCode(),
                inboundOperator.employeeName(),
                null);
    }

    private PreparedGenericStockOut prepareGenericStockOut(
            UUID tenantId,
            UUID connectorId,
            String sourceShipmentNo,
            String stockOutTypeCode,
            Shipment summary,
            ShipmentDetail detail,
            Map<String, Object> payload) {
        Map<String, Object> list = map(payload == null ? null : mapObject(payload.get("list")));
        Map<String, Object> content =
                map(payload == null ? null : mapObject(payload.get("detail")));
        Long warehouseId =
                warehouseId(tenantId, connectorId, sourceShipmentNo, summary, content, list);
        if (warehouseId == null) {
            throw new ProjectionRejected(
                    "DHB_STOCK_OUT_WAREHOUSE_MAPPING_MISSING",
                    "订货宝出库单缺少仓库映射，不能生成ERP出库单",
                    "MAPPING",
                    Map.of("required", "warehouse mapping"),
                    Map.of(
                            "sourceShipmentNo",
                            sourceShipmentNo,
                            "stockOutTypeCode",
                            stockOutTypeCode));
        }
        List<ExternalGenericStockOutProjectionLineCommand> lines =
                inventoryStockOutLines(tenantId, connectorId, sourceShipmentNo, content).stream()
                        .map(
                                line ->
                                        new ExternalGenericStockOutProjectionLineCommand(
                                                line.productId(),
                                                line.productVariantId(),
                                                line.productCodeSnapshot(),
                                                line.skuCodeSnapshot(),
                                                line.productNameSnapshot(),
                                                line.unitCode(),
                                                line.quantity(),
                                                line.remark()))
                        .toList();
        ExternalGenericStockOutProjectionCommand command =
                new ExternalGenericStockOutProjectionCommand(
                        connectorId,
                        SOURCE_SYSTEM_DINGHUOBAO,
                        sourceShipmentNo,
                        stockOutTypeCode,
                        warehouseId,
                        shipmentStockOutTime(sourceShipmentNo, summary, detail, content, list),
                        lines,
                        false,
                        firstNonBlank(
                                first(content, list, "Remark", "remark"),
                                "订货宝出库 " + sourceShipmentNo));
        return new PreparedGenericStockOut(sourceShipmentNo, stockOutTypeCode, command);
    }

    private ProjectedStockOut projectExternalStockOut(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            RawObjectPersistResult raw,
            ExternalObjectMapping existing,
            PreparedStockOut prepared) {
        if (existing != null
                && existing.internalObjectId() != null
                && existing.internalObjectNo() != null) {
            resolveProjectionIssues(
                    caller, SOURCE_OBJECT_ERP_STOCK_OUT, prepared.sourceShipmentNo());
            return new ProjectedStockOut(
                    existing.internalObjectId(),
                    existing.internalObjectNo(),
                    prepared.stockOutTypeCode(),
                    true);
        }
        if (erpStockOutProjectionClient == null) {
            throw new ProjectionRejected(
                    "DHB_STOCK_OUT_ERP_CLIENT_MISSING",
                    "订货宝出库单需要投影到ERP出库单，但Integration未配置ERP出库客户端",
                    "CONFIG",
                    Map.of("required", "ErpStockOutProjectionClient"),
                    Map.of("sourceShipmentNo", prepared.sourceShipmentNo()));
        }
        InternalStockOutOrderDetailView projected =
                erpStockOutProjectionClient.confirmExternalStockOut(
                        orderServiceCaller(caller.tenantId()), prepared.command());
        store.upsertExternalObjectMapping(
                caller.tenantId(),
                caller.userId(),
                new ExternalObjectMappingWrite(
                        task.connectorId(),
                        SOURCE_OBJECT_ERP_STOCK_OUT,
                        prepared.sourceShipmentNo(),
                        prepared.sourceShipmentNo(),
                        "ERP",
                        "STOCK_OUT_ORDER",
                        projected.id(),
                        projected.stockOutNo(),
                        "ACTIVE",
                        runId,
                        Instant.now(),
                        raw.payloadChecksum(),
                        null,
                        "订货宝出库单已投影到ERP统一出库单"));
        resolveProjectionIssues(caller, SOURCE_OBJECT_ERP_STOCK_OUT, prepared.sourceShipmentNo());
        return new ProjectedStockOut(
                projected.id(), projected.stockOutNo(), projected.stockOutTypeCode(), false);
    }

    private ProjectedTransferStockOut projectExternalTransferStockOut(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            RawObjectPersistResult raw,
            ExternalObjectMapping existingStockOut,
            PreparedTransferStockOut prepared) {
        String transferSourceNo =
                firstNonBlank(prepared.transferSourceDocumentNo(), prepared.sourceShipmentNo());
        if (existingStockOut != null
                && existingStockOut.internalObjectId() != null
                && existingStockOut.internalObjectNo() != null) {
            ExternalObjectMapping existingTransfer =
                    store.findActiveMapping(
                            caller.tenantId(),
                            task.connectorId(),
                            SOURCE_OBJECT_ERP_TRANSFER_ORDER,
                            transferSourceNo);
            resolveProjectionIssues(
                    caller, SOURCE_OBJECT_ERP_STOCK_OUT, prepared.sourceShipmentNo());
            if (existingTransfer != null && existingTransfer.internalObjectId() != null) {
                resolveProjectionIssues(caller, SOURCE_OBJECT_ERP_TRANSFER_ORDER, transferSourceNo);
            }
            return new ProjectedTransferStockOut(
                    existingTransfer == null ? null : existingTransfer.internalObjectId(),
                    existingTransfer == null ? null : existingTransfer.internalObjectNo(),
                    existingStockOut.internalObjectId(),
                    existingStockOut.internalObjectNo(),
                    true);
        }
        if (erpStockOutProjectionClient == null) {
            throw new ProjectionRejected(
                    "DHB_STOCK_OUT_ERP_CLIENT_MISSING",
                    "订货宝调拨出库需要投影到ERP，但Integration未配置ERP出库客户端",
                    "CONFIG",
                    Map.of("required", "ErpStockOutProjectionClient"),
                    Map.of("sourceShipmentNo", prepared.sourceShipmentNo()));
        }
        InternalTransferOrderDetailView projected =
                erpStockOutProjectionClient.confirmExternalTransferStockOut(
                        orderServiceCaller(caller.tenantId()), prepared.command());
        store.upsertExternalObjectMapping(
                caller.tenantId(),
                caller.userId(),
                new ExternalObjectMappingWrite(
                        task.connectorId(),
                        SOURCE_OBJECT_ERP_TRANSFER_ORDER,
                        transferSourceNo,
                        transferSourceNo,
                        "ERP",
                        "TRANSFER_ORDER",
                        projected.id(),
                        projected.transferNo(),
                        "ACTIVE",
                        runId,
                        Instant.now(),
                        raw.payloadChecksum(),
                        null,
                        "订货宝调拨出库已反推ERP调拨单"));
        store.upsertExternalObjectMapping(
                caller.tenantId(),
                caller.userId(),
                new ExternalObjectMappingWrite(
                        task.connectorId(),
                        SOURCE_OBJECT_ERP_STOCK_OUT,
                        prepared.sourceShipmentNo(),
                        prepared.sourceShipmentNo(),
                        "ERP",
                        "STOCK_OUT_ORDER",
                        projected.stockOutOrderId(),
                        projected.stockOutNo(),
                        "ACTIVE",
                        runId,
                        Instant.now(),
                        raw.payloadChecksum(),
                        null,
                        "订货宝调拨出库已投影到ERP统一出库单"));
        resolveProjectionIssues(caller, SOURCE_OBJECT_ERP_TRANSFER_ORDER, transferSourceNo);
        resolveProjectionIssues(caller, SOURCE_OBJECT_ERP_STOCK_OUT, prepared.sourceShipmentNo());
        return new ProjectedTransferStockOut(
                projected.id(),
                projected.transferNo(),
                projected.stockOutOrderId(),
                projected.stockOutNo(),
                false);
    }

    private ProjectedStockOut projectExternalGenericStockOut(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            RawObjectPersistResult raw,
            ExternalObjectMapping existing,
            PreparedGenericStockOut prepared) {
        if (existing != null
                && existing.internalObjectId() != null
                && existing.internalObjectNo() != null) {
            resolveProjectionIssues(
                    caller, SOURCE_OBJECT_ERP_STOCK_OUT, prepared.sourceShipmentNo());
            return new ProjectedStockOut(
                    existing.internalObjectId(),
                    existing.internalObjectNo(),
                    prepared.stockOutTypeCode(),
                    true);
        }
        if (erpStockOutProjectionClient == null) {
            throw new ProjectionRejected(
                    "DHB_STOCK_OUT_ERP_CLIENT_MISSING",
                    "订货宝出库单需要投影到ERP出库单，但Integration未配置ERP出库客户端",
                    "CONFIG",
                    Map.of("required", "ErpStockOutProjectionClient"),
                    Map.of("sourceShipmentNo", prepared.sourceShipmentNo()));
        }
        InternalStockOutOrderDetailView projected =
                erpStockOutProjectionClient.confirmExternalGenericStockOut(
                        orderServiceCaller(caller.tenantId()), prepared.command());
        store.upsertExternalObjectMapping(
                caller.tenantId(),
                caller.userId(),
                new ExternalObjectMappingWrite(
                        task.connectorId(),
                        SOURCE_OBJECT_ERP_STOCK_OUT,
                        prepared.sourceShipmentNo(),
                        prepared.sourceShipmentNo(),
                        "ERP",
                        "STOCK_OUT_ORDER",
                        projected.id(),
                        projected.stockOutNo(),
                        "ACTIVE",
                        runId,
                        Instant.now(),
                        raw.payloadChecksum(),
                        null,
                        "订货宝出库单已投影到ERP统一出库单"));
        resolveProjectionIssues(caller, SOURCE_OBJECT_ERP_STOCK_OUT, prepared.sourceShipmentNo());
        return new ProjectedStockOut(
                projected.id(), projected.stockOutNo(), projected.stockOutTypeCode(), false);
    }

    private Long warehouseId(
            UUID tenantId,
            UUID connectorId,
            String sourceShipmentNo,
            Shipment summary,
            Map<String, Object> content,
            Map<String, Object> list) {
        List<String> candidates = new ArrayList<>();
        addCandidate(candidates, summary == null ? null : summary.warehouseGuid());
        addCandidate(candidates, summary == null ? null : summary.warehouseNumber());
        candidates.addAll(
                candidates(
                        content,
                        list,
                        "StockID",
                        "StockId",
                        "stockId",
                        "stock_id",
                        "StockGuid",
                        "stockGuid",
                        "stock_guid",
                        "StockNum",
                        "stockNum",
                        "stock_num",
                        "StockNO",
                        "stockNo",
                        "stock_no"));
        if (candidates.isEmpty()) return null;
        try {
            return mappingAny(
                            tenantId,
                            connectorId,
                            List.of("WAREHOUSE"),
                            candidates,
                            sourceShipmentNo,
                            "仓库")
                    .internalObjectId();
        } catch (ProjectionRejected ignored) {
            return null;
        }
    }

    private Long targetWarehouseId(
            UUID tenantId,
            UUID connectorId,
            String sourceShipmentNo,
            Map<String, Object> content,
            Map<String, Object> list) {
        List<String> candidates =
                candidates(
                        content,
                        list,
                        "TargetStockID",
                        "TargetStockId",
                        "targetStockID",
                        "targetStockId",
                        "target_stock_id",
                        "TargetStockGuid",
                        "TargetStockGUID",
                        "targetStockGuid",
                        "target_stock_guid",
                        "TargetStockNum",
                        "targetStockNum",
                        "target_stock_num",
                        "ToStockID",
                        "ToStockId",
                        "toStockID",
                        "toStockId",
                        "to_stock_id",
                        "ToStockGuid",
                        "ToStockGUID",
                        "toStockGuid",
                        "to_stock_guid",
                        "ToStockNum",
                        "toStockNum",
                        "to_stock_num",
                        "InStockID",
                        "InStockId",
                        "inStockID",
                        "inStockId",
                        "in_stock_id",
                        "InStockGuid",
                        "InStockGUID",
                        "inStockGuid",
                        "in_stock_guid",
                        "InStockNum",
                        "inStockNum",
                        "in_stock_num",
                        "ReceiveStockID",
                        "ReceiveStockId",
                        "receiveStockID",
                        "receiveStockId",
                        "receive_stock_id",
                        "ReceiveStockGuid",
                        "ReceiveStockGUID",
                        "receiveStockGuid",
                        "receive_stock_guid",
                        "ReceiveStockNum",
                        "receiveStockNum",
                        "receive_stock_num");
        if (candidates.isEmpty()) return null;
        try {
            return mappingAny(
                            tenantId,
                            connectorId,
                            List.of("WAREHOUSE"),
                            candidates,
                            sourceShipmentNo,
                            "目标仓库")
                    .internalObjectId();
        } catch (ProjectionRejected ignored) {
            return null;
        }
    }

    private List<InventoryStockOutLine> inventoryStockOutLines(
            UUID tenantId, UUID connectorId, String sourceShipmentNo, Map<String, Object> content) {
        List<Map<String, Object>> rows =
                rows(
                        content,
                        "body",
                        "Body",
                        "Products",
                        "OrderProduct",
                        "OrderProducts",
                        "Goods",
                        "list",
                        "details");
        if (rows.isEmpty()) {
            throw new ProjectionRejected(
                    "DHB_STOCK_OUT_LINE_MISSING",
                    "订货宝出库单详情缺少商品明细，不能生成ERP出库单",
                    "DETAIL",
                    Map.of("required", "stock out lines"),
                    Map.of("sourceShipmentNo", sourceShipmentNo));
        }
        Map<String, InventoryStockOutLineAccumulator> merged = new LinkedHashMap<>();
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            Map<String, Object> row = rows.get(rowIndex);
            List<String> productSourceIds =
                    candidates(
                            row,
                            "Guid",
                            "TrueGuid",
                            "GoodsGuid",
                            "GoodsGUID",
                            "goods_guid",
                            "goods_id",
                            "GoodsId",
                            "GoodsID",
                            "goodsId",
                            "ProductGuid",
                            "ProductGUID",
                            "productGuid",
                            "ProductID",
                            "ProductId",
                            "productId",
                            "product_id");
            List<String> productCodes =
                    candidates(
                            row,
                            "Coding",
                            "GoodsCoding",
                            "ProductCode",
                            "productCode",
                            "goods_num",
                            "GoodsNo",
                            "GoodsNO",
                            "goodsNo",
                            "goods_no",
                            "ProductNo",
                            "productNo",
                            "product_no",
                            "barcode",
                            "BarCode");
            String productSourceId =
                    productSourceIds.isEmpty() ? null : productSourceIds.getFirst();
            String productCode = productCodes.isEmpty() ? null : productCodes.getFirst();
            List<String> productCandidates = new ArrayList<>();
            productCandidates.addAll(productSourceIds);
            productCandidates.addAll(productCodes);
            ExternalObjectMapping product =
                    mappingAny(
                            tenantId,
                            connectorId,
                            List.of("PRODUCT_SPU", "PRODUCT"),
                            productCandidates,
                            sourceShipmentNo,
                            "商品");
            List<String> skuSources =
                    candidates(
                            row,
                            "OptionsGoodsNo",
                            "options_goods_no",
                            "OptionsGoodsNum",
                            "options_goods_num",
                            "OptionsId",
                            "OptionsID",
                            "optionsId",
                            "optionsID",
                            "options_id",
                            "OptionsGuid",
                            "OptionsGUID",
                            "optionsGuid",
                            "options_guid",
                            "GoodsOptionsId",
                            "GoodsOptionsID",
                            "goodsOptionsId",
                            "SkuId",
                            "SkuID",
                            "skuId",
                            "sku_id",
                            "skuNo",
                            "SkuNo",
                            "sku_no",
                            "SkuCode",
                            "skuCode",
                            "BarCode",
                            "barcode");
            if (skuSources.isEmpty()
                    && (!productSourceIds.isEmpty() || !blank(product.sourceObjectId()))) {
                skuSources = List.of("0");
            }
            List<String> skuCandidates = new ArrayList<>();
            for (String skuSource : skuSources) {
                addNormalizedSkuCandidate(skuCandidates, productSourceId, skuSource);
                addNormalizedSkuCandidate(skuCandidates, product.sourceObjectId(), skuSource);
                addNormalizedSkuCandidate(skuCandidates, product.sourceObjectNo(), skuSource);
                addNormalizedSkuCandidate(skuCandidates, productCode, skuSource);
                addCandidate(skuCandidates, skuSource);
            }
            skuCandidates.addAll(productCodes);
            ExternalObjectMapping sku =
                    mappingAny(
                            tenantId,
                            connectorId,
                            List.of("PRODUCT_SKU", "PRODUCT_VARIANT", "SKU"),
                            skuCandidates,
                            sourceShipmentNo,
                            "商品规格");
            BigDecimal quantity =
                    orderUnitQuantity(
                            row,
                            decimal(
                                    firstObject(
                                            row,
                                            "ShipsNumber",
                                            "ships_number",
                                            "OutNumber",
                                            "outNumber",
                                            "transfer_number",
                                            "TransferNumber",
                                            "warehousing_number",
                                            "WarehousingNumber",
                                            "ContentNumber",
                                            "Number",
                                            "Quantity",
                                            "quantity",
                                            "GoodsNumber")));
            if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
                throw new ProjectionRejected(
                        "DHB_STOCK_OUT_LINE_QUANTITY_INVALID",
                        "订货宝出库单明细数量为空或小于等于0",
                        "DETAIL",
                        Map.of("required", "quantity > 0"),
                        Map.of("sourceShipmentNo", sourceShipmentNo, "product", productSourceId));
            }
            Long productId = requiredInternalId(product, sourceShipmentNo, "商品");
            Long variantId = requiredInternalId(sku, sourceShipmentNo, "商品规格");
            String sourceUnit = first(row, SOURCE_UNIT_FIELD_NAMES);
            InventoryStockOutLine line =
                    new InventoryStockOutLine(
                            productId,
                            variantId,
                            firstNonBlank(product.internalObjectNo(), productCode),
                            firstNonBlank(
                                    sku.internalObjectNo(),
                                    skuSources.isEmpty() ? null : skuSources.getFirst()),
                            firstNonBlank(
                                    first(
                                            row,
                                            "Name",
                                            "GoodsName",
                                            "goodsName",
                                            "goods_name",
                                            "ProductName",
                                            "productName",
                                            "product_name"),
                                    product.sourceObjectNo(),
                                    product.internalObjectNo(),
                                    "订货宝商品"),
                            optionalUnitCode(sourceUnit),
                            quantity,
                            first(row, "remark", "Remark"));
            merged.compute(
                    productId + "::" + variantId,
                    (ignored, current) ->
                            current == null
                                    ? InventoryStockOutLineAccumulator.from(line)
                                    : current.merge(line));
        }
        return merged.values().stream().map(InventoryStockOutLineAccumulator::toLine).toList();
    }

    private List<SalesShipmentLineCommand> shipmentLines(
            UUID tenantId,
            UUID connectorId,
            String sourceShipmentNo,
            Map<String, Object> content,
            SalesOrderDetailView salesOrder, boolean historicalOrder) {
        List<Map<String, Object>> rows =
                rows(
                        content,
                        "body",
                        "Body",
                        "Products",
                        "OrderProduct",
                        "OrderProducts",
                        "Goods",
                        "list",
                        "details");
        if (rows.isEmpty()) {
            throw new ProjectionRejected(
                    "DHB_SHIPMENT_LINE_MISSING",
                    "订货宝发货单详情缺少商品明细，不能生成销售发货单",
                    "DETAIL",
                    Map.of("required", "shipment lines"),
                    Map.of("sourceShipmentNo", sourceShipmentNo));
        }
        Map<String, SalesShipmentLineAccumulator> merged = new LinkedHashMap<>();
        Set<String> historicalLineIds = new LinkedHashSet<>();
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            Map<String, Object> row = rows.get(rowIndex);
            List<String> productSourceIds =
                    candidates(
                            row,
                            "Guid",
                            "TrueGuid",
                            "GoodsGuid",
                            "GoodsGUID",
                            "goods_guid",
                            "goods_id",
                            "GoodsId",
                            "GoodsID",
                            "goodsId",
                            "ProductGuid",
                            "ProductGUID",
                            "productGuid",
                            "ProductID",
                            "ProductId",
                            "productId",
                            "product_id");
            List<String> productCodes =
                    candidates(
                            row,
                            "Coding",
                            "GoodsCoding",
                            "ProductCode",
                            "productCode",
                            "goods_num",
                            "GoodsNo",
                            "GoodsNO",
                            "goodsNo",
                            "goods_no",
                            "ProductNo",
                            "productNo",
                            "product_no",
                            "barcode",
                            "BarCode");
            String productSourceId =
                    productSourceIds.isEmpty() ? null : productSourceIds.getFirst();
            String productCode = productCodes.isEmpty() ? null : productCodes.getFirst();
            List<String> productCandidates = new ArrayList<>();
            productCandidates.addAll(productSourceIds);
            productCandidates.addAll(productCodes);
            ExternalObjectMapping product =
                    mappingAny(
                            tenantId,
                            connectorId,
                            List.of("PRODUCT_SPU", "PRODUCT"),
                            productCandidates,
                            sourceShipmentNo,
                            "商品");
            List<String> skuSources =
                    candidates(
                            row,
                            "OptionsGoodsNo",
                            "options_goods_no",
                            "OptionsGoodsNum",
                            "options_goods_num",
                            "OptionsId",
                            "OptionsID",
                            "optionsId",
                            "optionsID",
                            "options_id",
                            "OptionsGuid",
                            "OptionsGUID",
                            "optionsGuid",
                            "options_guid",
                            "GoodsOptionsId",
                            "GoodsOptionsID",
                            "goodsOptionsId",
                            "SkuId",
                            "SkuID",
                            "skuId",
                            "sku_id",
                            "skuNo",
                            "SkuNo",
                            "sku_no",
                            "SkuCode",
                            "skuCode",
                            "BarCode",
                            "barcode");
            if (skuSources.isEmpty()
                    && (!productSourceIds.isEmpty() || !blank(product.sourceObjectId()))) {
                skuSources = List.of("0");
            }
            List<String> skuCandidates = new ArrayList<>();
            for (String skuSource : skuSources) {
                addNormalizedSkuCandidate(skuCandidates, productSourceId, skuSource);
                addNormalizedSkuCandidate(skuCandidates, product.sourceObjectId(), skuSource);
                addNormalizedSkuCandidate(skuCandidates, product.sourceObjectNo(), skuSource);
                addNormalizedSkuCandidate(skuCandidates, productCode, skuSource);
                addCandidate(skuCandidates, skuSource);
            }
            skuCandidates.addAll(productCodes);
            ExternalObjectMapping sku =
                    mappingAny(
                            tenantId,
                            connectorId,
                            List.of("PRODUCT_SKU", "PRODUCT_VARIANT", "SKU"),
                            skuCandidates,
                            sourceShipmentNo,
                            "商品规格");
            BigDecimal sourceQuantity = decimal(firstObject(row,
                    "ShipsNumber", "ships_number", "OutNumber", "outNumber", "ContentNumber",
                    "Number", "Quantity", "quantity", "GoodsNumber"));
            BigDecimal quantity = blank(first(row, "ships_units_name"))
                    ? orderUnitQuantity(row, sourceQuantity) : sourceQuantity;
            if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
                throw new ProjectionRejected(
                        "DHB_SHIPMENT_LINE_QUANTITY_INVALID",
                        "订货宝发货单明细数量为空或小于等于0",
                        "DETAIL",
                        Map.of("required", "quantity > 0"),
                        Map.of("sourceShipmentNo", sourceShipmentNo, "product", productSourceId));
            }
            Long productId = requiredInternalId(product, sourceShipmentNo, "商品");
            Long variantId = requiredInternalId(sku, sourceShipmentNo, "商品规格");
            String sourceProductName =
                    first(
                            row,
                            "Name",
                            "GoodsName",
                            "goodsName",
                            "goods_name",
                            "ProductName",
                            "productName",
                            "product_name");
            String sourceSpecification = sourceSpecificationName(row);
            SalesOrderLineView orderLine = salesOrderLine(salesOrder, productId, variantId);
            if (historicalOrder && (!matchesHistoricalShipmentLine(row, orderLine, quantity)
                    || !historicalLineIds.add(orderLine.sourceLineId()))) {
                throw new ProjectionRejected(
                        "DHB_HISTORICAL_SHIPMENT_LINE_MISMATCH",
                        "历史发货明细与已核定销售行的行号、规格、单位或发货量不一致",
                        "DETAIL", Map.of("sourceShipmentNo", sourceShipmentNo),
                        Map.of("sourceLineId", Objects.toString(first(row, "orders_list_id"), "")));
            }
            if (orderLine == null) {
                orderLine =
                        salesOrderLineByProductNameAndSpecification(
                                salesOrder, sourceProductName, sourceSpecification);
            }
            if (orderLine == null) {
                orderLine = salesOrderLineByProductName(salesOrder, sourceProductName);
            }
            Long resolvedProductId = orderLine == null ? productId : orderLine.productId();
            Long resolvedVariantId = orderLine == null ? variantId : orderLine.productVariantId();
            // 发货数量以实际发货单位计量，不能配上原销售单的包装单位。
            String sourceUnit = firstNonBlank(first(row, "ships_units_name"), first(row, SOURCE_UNIT_FIELD_NAMES));
            String lineUnitCode =
                    sourceUnit == null
                            ? orderLine == null ? null : orderLine.unitCode()
                            : unitCode(sourceUnit);
            if (blank(lineUnitCode)) {
                throw new ProjectionRejected(
                        "DHB_SHIPMENT_LINE_UNIT_MISSING",
                        "订货宝发货单明细缺少单位，且无法从对应销售订单明细回填",
                        "DETAIL",
                        Map.of("required", "unitCode"),
                        Map.of(
                                "sourceShipmentNo",
                                sourceShipmentNo,
                                "productId",
                                productId,
                                "productVariantId",
                                variantId));
            }
            SalesShipmentLineCommand line =
                    new SalesShipmentLineCommand(
                            orderLine == null ? null : orderLine.id(),
                            resolvedProductId,
                            resolvedVariantId,
                            firstNonBlank(
                                    orderLine == null ? null : orderLine.productCodeSnapshot(),
                                    product.internalObjectNo(),
                                    productCode),
                            firstNonBlank(
                                    orderLine == null ? null : orderLine.skuCodeSnapshot(),
                                    sku.internalObjectNo(),
                                    skuSources.isEmpty() ? null : skuSources.getFirst()),
                            firstNonBlank(
                                    sourceProductName,
                                    product.sourceObjectNo(),
                                    product.internalObjectNo(),
                                    orderLine == null ? null : orderLine.productNameSnapshot(),
                                    "订货宝商品"),
                            firstNonBlank(
                                    sourceSpecification,
                                    orderLine == null ? null : orderLine.specificationSnapshot()),
                            lineUnitCode,
                            quantity,
                            first(row, "remark", "Remark"));
            merged.compute(
                    resolvedProductId + "::" + resolvedVariantId,
                    (ignored, current) ->
                            current == null
                                    ? SalesShipmentLineAccumulator.from(line)
                                    : current.merge(line));
        }
        return merged.values().stream().map(SalesShipmentLineAccumulator::toCommand).toList();
    }

    private static boolean matchesHistoricalShipmentLine(
            Map<String, Object> row, SalesOrderLineView line, BigDecimal quantity) {
        if (line == null || blank(line.sourceLineId()) || line.quantity() == null) return false;
        var info = map(mapObject(row.get("orders_list_info")));
        String soldUnit = first(info, "order_units_name");
        String shipUnit = first(row, "ships_units_name");
        BigDecimal sourceShipped = decimal(info.get("shiped_number"));
        if (!line.sourceLineId().equals(first(row, "orders_list_id"))
                || !line.sourceLineId().equals(first(info, "orders_list_id"))
                || blank(soldUnit) || blank(shipUnit) || blank(line.unitCode())
                || !line.unitCode().equals(optionalUnitCode(soldUnit))
                || sourceShipped == null || quantity.compareTo(sourceShipped) > 0) return false;
        BigDecimal limit = line.quantity();
        if (!shipUnit.equals(soldUnit)) {
            BigDecimal conversion = decimal(info.get("conversion_number"));
            if (!shipUnit.equals(first(info, "base_units_name"))
                    || conversion == null || conversion.signum() <= 0) return false;
            limit = limit.multiply(conversion);
        }
        return quantity.compareTo(limit) <= 0;
    }

    private static SalesOrderLineView salesOrderLine(
            SalesOrderDetailView order, Long productId, Long variantId) {
        if (order == null || order.lines() == null || productId == null || variantId == null) {
            return null;
        }
        for (SalesOrderLineView line : order.lines()) {
            if (line != null
                    && Objects.equals(line.productId(), productId)
                    && Objects.equals(line.productVariantId(), variantId)) {
                return line;
            }
        }
        return null;
    }

    private static SalesOrderLineView salesOrderLineByProductName(
            SalesOrderDetailView order, String productName) {
        if (order == null || order.lines() == null || blank(productName)) {
            return null;
        }
        String normalized = normalizeLineName(productName);
        SalesOrderLineView matched = null;
        for (SalesOrderLineView line : order.lines()) {
            if (line == null || blank(line.productNameSnapshot())) continue;
            if (!normalizeLineName(line.productNameSnapshot()).equals(normalized)) continue;
            if (matched != null) return null;
            matched = line;
        }
        return matched;
    }

    private static SalesOrderLineView salesOrderLineByProductNameAndSpecification(
            SalesOrderDetailView order, String productName, String specification) {
        if (order == null || order.lines() == null || blank(productName) || blank(specification)) {
            return null;
        }
        String normalizedProductName = normalizeLineName(productName);
        String normalizedSpecification = normalizeLineName(specification);
        SalesOrderLineView matched = null;
        for (SalesOrderLineView line : order.lines()) {
            if (line == null
                    || blank(line.productNameSnapshot())
                    || blank(line.specificationSnapshot())) {
                continue;
            }
            if (!normalizeLineName(line.productNameSnapshot()).equals(normalizedProductName))
                continue;
            if (!normalizeLineName(line.specificationSnapshot()).equals(normalizedSpecification))
                continue;
            if (matched != null) return null;
            matched = line;
        }
        return matched;
    }

    private static String sourceSpecificationName(Map<String, Object> row) {
        String direct =
                first(
                        row,
                        "multiName",
                        "MultiName",
                        "SpecName",
                        "SpecificationName",
                        "specificationName",
                        "goods_options",
                        "GoodsOptions",
                        "OptionsName",
                        "optionsName",
                        "options_name");
        if (!blank(direct)) return direct;
        for (Map<String, Object> option :
                rows(row, "options_info", "OptionsInfo", "optionsInfo", "options", "Options")) {
            String value =
                    first(option, "options_name", "OptionsName", "optionName", "name", "Name");
            if (!blank(value)) return value;
        }
        return null;
    }

    private static String normalizeLineName(String value) {
        return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
    }

    private EmployeeProjection resolveEmployee(
            UUID tenantId,
            UUID connectorId,
            List<String> sourceStaffIds,
            List<String> sourceStaffNames,
            Map<String, EmployeeProjection> employeeCache) {
        List<String> cleanedSourceStaffIds = cleanDistinct(sourceStaffIds);
        List<String> cleanedSourceStaffNames = cleanDistinct(sourceStaffNames);
        String cleanedFallbackName =
                cleanedSourceStaffNames.isEmpty() ? null : cleanedSourceStaffNames.getFirst();
        if (cleanedSourceStaffIds.isEmpty() && cleanedSourceStaffNames.isEmpty()) {
            return new EmployeeProjection(null, null);
        }
        String cacheKey =
                connectorId
                        + "::ids="
                        + String.join("|", cleanedSourceStaffIds)
                        + "::names="
                        + String.join("|", cleanedSourceStaffNames);
        EmployeeProjection cached = employeeCache.get(cacheKey);
        if (cached != null) return cached;
        EmployeeProjection result = new EmployeeProjection(null, cleanedFallbackName);
        try {
            List<ResolvedEmployee> resolved =
                    hrEmployeeClient.resolve(
                            orderServiceCaller(tenantId),
                            connectorId.toString(),
                            cleanedSourceStaffIds,
                            cleanedSourceStaffNames);
            if (resolved != null && !resolved.isEmpty()) {
                ResolvedEmployee employee = resolved.getFirst();
                result =
                        new EmployeeProjection(
                                firstNonBlank(employee.employeeCode(), null),
                                firstNonBlank(employee.employeeName(), cleanedFallbackName));
            }
        } catch (RuntimeException error) {
            log.warn(
                    "订货宝订单员工解析失败 tenantId={} connectorId={} sourceStaffIds={} sourceStaffNames={}"
                            + " reason={}",
                    tenantId,
                    connectorId,
                    cleanedSourceStaffIds,
                    cleanedSourceStaffNames,
                    safeMessage(error));
        }
        employeeCache.put(cacheKey, result);
        return result;
    }

    private EmployeeProjection operatorEmployee(
            UUID tenantId,
            UUID connectorId,
            Map<String, EmployeeProjection> employeeCache,
            Map<String, Object>... payloads) {
        List<String> sourceStaffIds =
                candidatesFromPayloads(
                        payloads,
                        "StaffID",
                        "StaffId",
                        "staffID",
                        "staffId",
                        "staff_id",
                        "OperatorID",
                        "OperatorId",
                        "operatorID",
                        "operatorId",
                        "operator_id",
                        "AdminID",
                        "AdminId",
                        "adminID",
                        "adminId",
                        "admin_id",
                        "UserID",
                        "UserId",
                        "userID",
                        "userId",
                        "user_id",
                        "CollaboratorID",
                        "CollaboratorId",
                        "collaboratorID",
                        "collaboratorId",
                        "collaborator_id",
                        "AccountID",
                        "AccountId",
                        "accountID",
                        "accountId",
                        "accounts_id");
        List<String> sourceStaffNames =
                candidatesFromPayloads(
                        payloads,
                        "StaffName",
                        "staffName",
                        "staff_name",
                        "OperatorName",
                        "operatorName",
                        "operator_name",
                        "AdminName",
                        "adminName",
                        "admin_name",
                        "UserName",
                        "userName",
                        "user_name",
                        "CollaboratorName",
                        "collaboratorName",
                        "collaborator_name");
        return resolveEmployee(
                tenantId, connectorId, sourceStaffIds, sourceStaffNames, employeeCache);
    }

    private static List<String> candidatesFromPayloads(
            Map<String, Object>[] payloads, String... keys) {
        if (payloads == null || payloads.length == 0) return List.of();
        List<String> result = new ArrayList<>();
        for (Map<String, Object> payload : payloads) {
            result.addAll(candidates(payload, keys));
        }
        return cleanDistinct(result);
    }

    private List<SalesOrderLineCommand> salesOrderLines(
            UUID tenantId, UUID connectorId, String sourceOrderNo, Map<String, Object> content) {
        List<Map<String, Object>> rows =
                rows(
                        content,
                        "OrderProduct",
                        "OrderProducts",
                        "OrderGoods",
                        "Goods",
                        "Products",
                        "list",
                        "body");
        if (rows.isEmpty()) {
            throw new ProjectionRejected(
                    "DHB_ORDER_LINE_MISSING",
                    "订货宝订单详情缺少商品明细，不能生成销售订单",
                    "DETAIL",
                    Map.of("required", "order lines"),
                    Map.of("sourceOrderNo", sourceOrderNo));
        }
        Map<String, SalesOrderLineAccumulator> merged = new LinkedHashMap<>();
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            Map<String, Object> row = rows.get(rowIndex);
            List<String> productSourceIds =
                    candidates(
                            row,
                            "Guid",
                            "TrueGuid",
                            "GoodsGuid",
                            "GoodsGUID",
                            "goods_guid",
                            "goods_id",
                            "GoodsId",
                            "GoodsID",
                            "goodsId",
                            "ProductGuid",
                            "ProductGUID",
                            "productGuid",
                            "ProductID",
                            "ProductId",
                            "productId",
                            "product_id");
            List<String> productCodes =
                    candidates(
                            row,
                            "Coding",
                            "GoodsCoding",
                            "ProductCode",
                            "productCode",
                            "goods_num",
                            "GoodsNo",
                            "GoodsNO",
                            "goodsNo",
                            "goods_no",
                            "ProductNo",
                            "productNo",
                            "product_no",
                            "barcode",
                            "BarCode");
            String productSourceId =
                    productSourceIds.isEmpty() ? null : productSourceIds.getFirst();
            String productCode = productCodes.isEmpty() ? null : productCodes.getFirst();
            List<String> productCandidates = new ArrayList<>();
            productCandidates.addAll(productSourceIds);
            productCandidates.addAll(productCodes);
            ExternalObjectMapping product =
                    mappingAny(
                            tenantId,
                            connectorId,
                            List.of("PRODUCT_SPU", "PRODUCT"),
                            productCandidates,
                            sourceOrderNo,
                            "商品");
            List<String> skuSources =
                    candidates(
                            row,
                            "OptionsGoodsNo",
                            "options_goods_no",
                            "OptionsGoodsNum",
                            "options_goods_num",
                            "OptionsId",
                            "OptionsID",
                            "optionsId",
                            "optionsID",
                            "options_id",
                            "OptionsGuid",
                            "OptionsGUID",
                            "optionsGuid",
                            "options_guid",
                            "GoodsOptionsId",
                            "GoodsOptionsID",
                            "goodsOptionsId",
                            "SkuId",
                            "SkuID",
                            "skuId",
                            "sku_id",
                            "skuNo",
                            "SkuNo",
                            "sku_no",
                            "SkuCode",
                            "skuCode",
                            "BarCode",
                            "barcode");
            if (skuSources.isEmpty()
                    && (!productSourceIds.isEmpty() || !blank(product.sourceObjectId()))) {
                skuSources = List.of("0");
            }
            List<String> skuCandidates = new ArrayList<>();
            for (String skuSource : skuSources) {
                addNormalizedSkuCandidate(skuCandidates, productSourceId, skuSource);
                addNormalizedSkuCandidate(skuCandidates, product.sourceObjectId(), skuSource);
                addNormalizedSkuCandidate(skuCandidates, product.sourceObjectNo(), skuSource);
                addNormalizedSkuCandidate(skuCandidates, productCode, skuSource);
                addCandidate(skuCandidates, skuSource);
            }
            skuCandidates.addAll(productCodes);
            ExternalObjectMapping sku =
                    mappingAny(
                            tenantId,
                            connectorId,
                            List.of("PRODUCT_SKU", "PRODUCT_VARIANT", "SKU"),
                            skuCandidates,
                            sourceOrderNo,
                            "商品规格");
            Long productId = requiredInternalId(product, sourceOrderNo, "商品");
            Long variantId = requiredInternalId(sku, sourceOrderNo, "商品规格");
            String duplicateKey = salesOrderLineKey(row, productId, variantId, rowIndex);
            BigDecimal quantity =
                    orderUnitQuantity(
                            row,
                            decimal(
                                    firstObject(
                                            row,
                                            "ContentNumber",
                                            "Number",
                                            "OrderNumber",
                                            "Quantity",
                                            "quantity",
                                            "orders_number",
                                            "GoodsNumber")));
            if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
                throw new ProjectionRejected(
                        "DHB_ORDER_LINE_QUANTITY_INVALID",
                        "订货宝订单明细数量为空或小于等于0",
                        "DETAIL",
                        Map.of("required", "quantity > 0"),
                        Map.of("sourceOrderNo", sourceOrderNo, "product", productSourceId));
            }
            BigDecimal lineAmount =
                    decimal(
                            firstObject(
                                    row,
                                    "ContentMoney",
                                    "content_money",
                                    "LineAmount",
                                    "lineAmount",
                                    "line_amount",
                                    "OrderAmount",
                                    "order_amount",
                                    "Amount",
                                    "amount",
                                    "TotalPrice",
                                    "totalPrice",
                                    "TotalAmount",
                                    "totalAmount",
                                    "GoodsAmount",
                                    "goodsAmount"));
            BigDecimal unitPrice =
                    orderUnitPrice(
                            row,
                            decimal(
                                    firstObject(
                                            row,
                                            "ContentPrice",
                                            "Price",
                                            "OrderPrice",
                                            "UnitPrice",
                                            "unitPrice",
                                            "unit_price",
                                            "SalePrice",
                                            "salePrice")));
            if (unitPrice == null && lineAmount != null) {
                unitPrice = lineAmount.divide(quantity, 6, RoundingMode.HALF_UP);
            }
            BigDecimal lineDiscountAmount =
                    decimal(
                            firstObject(
                                    row,
                                    "DiscountMoney",
                                    "discountMoney",
                                    "discount_money",
                                    "DiscountAmount",
                                    "discountAmount",
                                    "discount_amount"));
            if (lineDiscountAmount == null && unitPrice != null && lineAmount != null) {
                BigDecimal originalLineAmount = quantity.multiply(unitPrice);
                if (originalLineAmount.compareTo(lineAmount) > 0) {
                    lineDiscountAmount = originalLineAmount.subtract(lineAmount);
                }
            }
            SalesOrderLineCommand line =
                    new SalesOrderLineCommand(
                            productId,
                            variantId,
                            firstNonBlank(product.internalObjectNo(), productCode),
                            firstNonBlank(
                                    sku.internalObjectNo(),
                                    skuSources.isEmpty() ? null : skuSources.getFirst()),
                            firstNonBlank(
                                    first(
                                            row,
                                            "Name",
                                            "GoodsName",
                                            "goodsName",
                                            "goods_name",
                                            "ProductName",
                                            "productName",
                                            "product_name"),
                                    product.sourceObjectNo(),
                                    product.internalObjectNo(),
                                    "订货宝商品"),
                            first(
                                    row,
                                    "multiName",
                                    "MultiName",
                                    "SpecName",
                                    "SpecificationName",
                                    "specificationName",
                                    "goods_options",
                                    "GoodsOptions",
                                    "OptionsName",
                                    "optionsName"),
                            unitCode(first(row, SOURCE_UNIT_FIELD_NAMES)),
                            quantity,
                            zeroIfNull(unitPrice),
                            null,
                            zeroIfNull(lineDiscountAmount),
                            first(row, "remark", "Remark"),
                            first(
                                    row,
                                    "orders_list_id",
                                    "OrdersListId",
                                    "OrdersListID",
                                    "orderListId",
                                    "order_list_id",
                                    "OrderProductId",
                                    "OrderProductID",
                                    "OrderGoodsId",
                                    "OrderGoodsID",
                                    "ContentId",
                                    "ContentID",
                                    "id",
                                    "Id",
                                    "ID"));
            merged.compute(
                    duplicateKey,
                    (ignored, current) ->
                            current == null
                                    ? SalesOrderLineAccumulator.from(line)
                                    : current.merge(line));
        }
        return merged.values().stream().map(SalesOrderLineAccumulator::toCommand).toList();
    }

    private String salesOrderLineKey(
            Map<String, Object> row, Long productId, Long variantId, int rowIndex) {
        String sourceLineId =
                first(
                        row,
                        "orders_list_id",
                        "OrdersListId",
                        "OrdersListID",
                        "orderListId",
                        "order_list_id",
                        "OrderProductId",
                        "OrderProductID",
                        "OrderGoodsId",
                        "OrderGoodsID",
                        "ContentId",
                        "ContentID",
                        "id",
                        "Id",
                        "ID");
        if (!blank(sourceLineId)) {
            return productId + "::" + variantId + "::" + sourceLineId.strip();
        }
        return productId + "::" + variantId + "::row-" + rowIndex;
    }

    private ExternalObjectMapping mapping(
            UUID tenantId,
            UUID connectorId,
            String objectType,
            String sourceId,
            String sourceOrderNo,
            String label) {
        return mappingAny(
                tenantId, connectorId, List.of(objectType), sourceId, null, sourceOrderNo, label);
    }

    private ExternalObjectMapping mappingAny(
            UUID tenantId,
            UUID connectorId,
            List<String> objectTypes,
            String preferredSourceId,
            String fallbackSourceId,
            String sourceOrderNo,
            String label) {
        List<String> candidates = new ArrayList<>();
        if (!blank(preferredSourceId)) candidates.add(preferredSourceId.strip());
        if (!blank(fallbackSourceId)) candidates.add(fallbackSourceId.strip());
        return mappingAny(tenantId, connectorId, objectTypes, candidates, sourceOrderNo, label);
    }

    private ExternalObjectMapping mappingAny(
            UUID tenantId,
            UUID connectorId,
            List<String> objectTypes,
            List<String> sourceIds,
            String sourceOrderNo,
            String label) {
        if (DOCUMENT_DEPENDENCIES.get() != null)
            verifyDependencyMayAutoSync(
                    tenantId, connectorId, objectTypes, sourceIds, sourceOrderNo);
        ExternalObjectMapping mapping =
                optionalMappingAny(tenantId, connectorId, objectTypes, sourceIds);
        if (mapping != null) return mapping;
        var dependencies = DOCUMENT_DEPENDENCIES.get();
        String advice = "请到对应档案同步或核对来源关联";
        if (dependencies != null && sourceIds != null && !sourceIds.isEmpty()) {
            var refreshed = dependencies.refresh(objectTypes);
            advice = refreshed.message();
            var cache = MAPPING_LOOKUP_CACHE.get();
            if (cache != null)
                cache.keySet()
                        .removeIf(
                                k ->
                                        k.tenantId().equals(tenantId)
                                                && k.connectorId().equals(connectorId)
                                                && objectTypes.contains(k.sourceObjectType()));
            mapping = optionalMappingAny(tenantId, connectorId, objectTypes, sourceIds);
            if (mapping != null) return mapping;
        }
        throw new ProjectionRejected(
                "DHB_ORDER_MAPPING_MISSING",
                "单据 "
                        + sourceOrderNo
                        + " 的"
                        + label
                        + "尚未关联（来源编码："
                        + String.join("、", sourceIds == null ? List.of() : sourceIds)
                        + "）；"
                        + advice,
                "MAPPING",
                Map.of("required", label + " mapping"),
                Map.of(
                        "sourceOrderNo",
                        sourceOrderNo,
                        "sourceIds",
                        sourceIds == null ? List.of() : sourceIds));
    }

    private void verifyDependencyMayAutoSync(
            UUID tenantId,
            UUID connectorId,
            List<String> objectTypes,
            List<String> sourceIds,
            String sourceNo) {
        if (sourceIds != null
                && !sourceIds.isEmpty()
                && store.dependencyAutoSyncBlocked(tenantId, connectorId, objectTypes, sourceIds))
            throw new ProjectionRejected(
                    "DHB_DEPENDENCY_IDENTITY_CONFLICT",
                    "单据 " + sourceNo + " 的来源关联已被移除、忽略或存在冲突，请核对后恢复；系统不会自动改绑",
                    "MAPPING",
                    Map.of("required", "有效来源关联", "objectTypes", objectTypes),
                    Map.of("sourceIds", sourceIds));
    }

    private ExternalObjectMapping optionalMappingAny(
            UUID tenantId, UUID connectorId, List<String> objectTypes, List<String> sourceIds) {
        ExternalObjectMapping customerMatch = null;
        for (String sourceId : sourceIds == null ? List.<String>of() : sourceIds) {
            if (blank(sourceId)) continue;
            for (String objectType : objectTypes) {
                ExternalObjectMapping mapping =
                        cachedActiveMapping(tenantId, connectorId, objectType, sourceId);
                if (mapping != null) {
                    if (customerMatch != null
                            && (!Objects.equals(
                                            customerMatch.internalObjectId(),
                                            mapping.internalObjectId())
                                    || !Objects.equals(
                                            customerMatch.internalDomain(),
                                            mapping.internalDomain())
                                    || !Objects.equals(
                                            customerMatch.internalObjectType(),
                                            mapping.internalObjectType())))
                        throw new ProjectionRejected(
                                objectTypes.equals(List.of("CUSTOMER"))
                                        ? "DHB_CUSTOMER_IDENTITY_CONFLICT"
                                        : "DHB_DEPENDENCY_IDENTITY_CONFLICT",
                                objectTypes.equals(List.of("CUSTOMER"))
                                        ? "客户编号和GUID指向不同门店，必须先核对映射"
                                        : "来源编码指向不同资料，已停止自动关联，请核对来源关联",
                                "MAPPING",
                                Map.of("required", "同一门店ID"),
                                Map.of("sourceId", sourceId));
                    customerMatch = mapping;
                }
            }
        }
        return customerMatch;
    }

    private ExternalObjectMapping cachedActiveMapping(
            UUID tenantId, UUID connectorId, String objectType, String sourceId) {
        ConcurrentMap<MappingLookupKey, Optional<ExternalObjectMapping>> cache =
                MAPPING_LOOKUP_CACHE.get();
        if (cache == null) {
            return store.findActiveMapping(tenantId, connectorId, objectType, sourceId);
        }
        MappingLookupKey key = new MappingLookupKey(tenantId, connectorId, objectType, sourceId);
        return cache.computeIfAbsent(
                        key,
                        ignored ->
                                Optional.ofNullable(
                                        store.findActiveMapping(
                                                tenantId, connectorId, objectType, sourceId)))
                .orElse(null);
    }

    private void recordRejected(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            RawObjectPersistResult raw,
            String sourceOrderNo,
            String code,
            String message,
            String checkType,
            Map<String, Object> expected,
            Map<String, Object> actual) {
        recordRejected(
                caller,
                task,
                runId,
                raw,
                SOURCE_OBJECT_SALES_ORDER,
                sourceOrderNo,
                code,
                message,
                checkType,
                expected,
                actual);
    }

    private void recordPaymentRejected(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            RawObjectPersistResult raw,
            String sourceReceiptNo,
            String code,
            String message,
            String checkType,
            Map<String, Object> expected,
            Map<String, Object> actual) {
        recordRejected(
                caller,
                task,
                runId,
                raw,
                SOURCE_OBJECT_SALES_PAYMENT,
                sourceReceiptNo,
                code,
                message,
                checkType,
                expected,
                actual);
    }

    private void recordFundPaymentRejected(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            RawObjectPersistResult raw,
            String sourcePaymentNo,
            String code,
            String message,
            String checkType,
            Map<String, Object> expected,
            Map<String, Object> actual) {
        recordRejected(
                caller,
                task,
                runId,
                raw,
                SOURCE_OBJECT_FUND_PAYMENT,
                sourcePaymentNo,
                code,
                message,
                checkType,
                expected,
                actual);
    }

    private void recordShipmentRejected(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            RawObjectPersistResult raw,
            String sourceShipmentNo,
            String code,
            String message,
            String checkType,
            Map<String, Object> expected,
            Map<String, Object> actual) {
        recordRejected(
                caller,
                task,
                runId,
                raw,
                SOURCE_OBJECT_SALES_SHIPMENT,
                sourceShipmentNo,
                code,
                message,
                checkType,
                expected,
                actual);
    }

    private void recordRejected(
            CallerIdentity caller,
            SyncTaskContext task,
            UUID runId,
            RawObjectPersistResult raw,
            String sourceObjectType,
            String sourceObjectNo,
            String code,
            String message,
            String checkType,
            Map<String, Object> expected,
            Map<String, Object> actual) {
        if (raw != null) {
            store.markRawFailed(caller.tenantId(), raw.rawLandingId(), code, message);
        }
        store.recordDeadLetter(
                caller.tenantId(),
                caller.userId(),
                new DeadLetterWrite(
                        runId,
                        raw == null ? null : raw.rawLandingId(),
                        sourceObjectType,
                        sourceObjectNo,
                        code,
                        message));
        store.recordReconciliationCase(
                caller.tenantId(),
                caller.userId(),
                new ReconciliationCaseWrite(
                        runId,
                        sourceObjectType,
                        sourceObjectNo,
                        checkType,
                        expected,
                        actual,
                        "ERROR",
                        message));
        store.recordSyncLog(
                caller.tenantId(),
                task.taskId(),
                runId,
                "WARN",
                "订货宝对象投影失败 sourceObjectType="
                        + sourceObjectType
                        + " sourceObjectNo="
                        + sourceObjectNo
                        + " reason="
                        + message,
                code);
    }

    private void resolveProjectionIssues(
            CallerIdentity caller, String sourceObjectType, String sourceObjectNo) {
        if (caller == null || blank(sourceObjectType) || blank(sourceObjectNo)) return;
        store.resolveProjectionIssues(
                caller.tenantId(), caller.userId(), sourceObjectType, sourceObjectNo);
    }

    private static Map<String, Object> combinedPayload(OrderSummary summary, OrderDetail detail) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("list", summary == null ? Map.of() : map(summary.attributes()));
        payload.put("detail", detail == null ? Map.of() : map(detail.attributes()));
        return payload;
    }

    private static Map<String, Object> combinedShipmentPayload(
            Shipment summary, ShipmentDetail detail) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("list", summary == null ? Map.of() : map(summary.attributes()));
        payload.put("detail", detail == null ? Map.of() : map(detail.attributes()));
        return payload;
    }

    private static Map<String, Object> combinedTransferPayload(
            TransferOrder summary, TransferOrder detail) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("list", summary == null ? Map.of() : map(summary.attributes()));
        payload.put("detail", detail == null ? Map.of() : map(detail.attributes()));
        payload.put(
                "lines", transferOrderLinePayloads(detail == null ? List.of() : detail.lines()));
        payload.put(
                "stockOutVouchers",
                detail == null
                        ? List.of()
                        : detail.stockOutVouchers().stream()
                                .map(
                                        voucher -> {
                                            Map<String, Object> row = map(voucher.attributes());
                                            row.put(
                                                    "lines",
                                                    transferStockOutVoucherLinePayloads(
                                                            voucher.lines()));
                                            return row;
                                        })
                                .toList());
        payload.put(
                "stockInVouchers",
                detail == null
                        ? List.of()
                        : detail.stockInVouchers().stream()
                                .map(
                                        voucher -> {
                                            Map<String, Object> row = map(voucher.attributes());
                                            row.put(
                                                    "lines",
                                                    transferStockInVoucherLinePayloads(
                                                            voucher.lines()));
                                            return row;
                                        })
                                .toList());
        return payload;
    }

    private static String shipmentSourceOrderNo(Shipment summary, Map<String, Object> payload) {
        Map<String, Object> list = map(payload == null ? null : mapObject(payload.get("list")));
        Map<String, Object> content =
                map(payload == null ? null : mapObject(payload.get("detail")));
        return firstNonBlank(
                summary == null ? null : summary.orderNumber(),
                first(content, list, "OrdersNum", "orders_num", "OrderSN", "orderSn", "order_no"));
    }

    private static Instant shipmentStockOutTime(
            String sourceShipmentNo,
            Shipment summary,
            ShipmentDetail detail,
            Map<String, Object> content,
            Map<String, Object> list) {
        return sourceBusinessTime(
                "DHB_SHIPMENT_BUSINESS_TIME_MISSING",
                "订货宝发货单缺少发货/创建/更新时间，不能生成ERP销售出库单",
                "sourceShipmentNo",
                sourceShipmentNo,
                instant(firstObject(content, "ShipsDate", "shipsDate", "ships_date")),
                summary == null ? null : summary.shipmentAt(),
                instant(firstObject(list, "ShipsDate", "shipsDate", "ships_date")),
                instant(firstObject(content, "CreateDate", "createDate", "create_date")),
                summary == null ? null : summary.createdAt(),
                instant(firstObject(list, "CreateDate", "createDate", "create_date")),
                instant(firstObject(content, "UpdateDate", "updateDate", "update_date")),
                summary == null ? null : summary.updatedAt(),
                instant(firstObject(list, "UpdateDate", "updateDate", "update_date")));
    }

    private static boolean transferInboundReceipt(Map<String, Object> payload) {
        String typeId = first(payload, "TypeID", "TypeId", "typeID", "typeId", "type_id");
        String typeName = first(payload, "TypeName", "typeName", "type_name", "StorageTypeName");
        return "8".equals(text(typeId)) || (typeName != null && typeName.contains("调拨入库"));
    }

    private static TransferLineSignature transferLineSignature(
            Map<String, Object> payload, String... rowKeys) {
        Map<String, BigDecimal> merged = new LinkedHashMap<>();
        for (Map<String, Object> row : rows(payload, rowKeys)) {
            String product =
                    first(
                            row,
                            "Guid",
                            "TrueGuid",
                            "GoodsGuid",
                            "GoodsGUID",
                            "goods_guid",
                            "goods_id",
                            "GoodsId",
                            "GoodsID",
                            "goodsId",
                            "ProductGuid",
                            "ProductGUID",
                            "productGuid",
                            "ProductID",
                            "ProductId",
                            "productId",
                            "product_id",
                            "Coding",
                            "GoodsCoding",
                            "ProductCode",
                            "productCode",
                            "goods_num",
                            "GoodsNo",
                            "GoodsNO",
                            "goodsNo",
                            "goods_no",
                            "ProductNo",
                            "productNo",
                            "product_no");
            String sku =
                    first(
                            row,
                            "OptionsGoodsNo",
                            "options_goods_no",
                            "OptionsGoodsNum",
                            "options_goods_num",
                            "OptionsId",
                            "OptionsID",
                            "optionsId",
                            "optionsID",
                            "options_id",
                            "OptionsGuid",
                            "OptionsGUID",
                            "optionsGuid",
                            "options_guid",
                            "GoodsOptionsId",
                            "GoodsOptionsID",
                            "goodsOptionsId",
                            "SkuId",
                            "SkuID",
                            "skuId",
                            "sku_id",
                            "skuNo",
                            "SkuNo",
                            "sku_no",
                            "SkuCode",
                            "skuCode");
            BigDecimal quantity =
                    decimal(
                            firstObject(
                                    row,
                                    "ShipsNumber",
                                    "ships_number",
                                    "OutNumber",
                                    "outNumber",
                                    "StorageNumber",
                                    "storage_number",
                                    "storageNumber",
                                    "WarehousingNumber",
                                    "warehousing_number",
                                    "warehousingNumber",
                                    "WarehousingListUnitsNumber",
                                    "warehousing_list_units_number",
                                    "warehousingListUnitsNumber",
                                    "InNumber",
                                    "inNumber",
                                    "ContentNumber",
                                    "Number",
                                    "Quantity",
                                    "quantity",
                                    "GoodsNumber"));
            if (blank(product) || quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            String key = product.strip() + "::" + firstNonBlank(sku, "0");
            merged.merge(key, quantity.stripTrailingZeros(), BigDecimal::add);
        }
        List<String> lines =
                merged.entrySet().stream()
                        .map(
                                entry ->
                                        entry.getKey()
                                                + "::"
                                                + entry.getValue()
                                                        .stripTrailingZeros()
                                                        .toPlainString())
                        .sorted()
                        .toList();
        return new TransferLineSignature(lines);
    }

    private static Instant transferInboundTime(TransferInboundReceiptCandidate candidate) {
        Map<String, Object> payload = candidate.payload();
        return firstNonNull(
                instant(
                        firstObject(
                                payload,
                                "StorageDate",
                                "storageDate",
                                "storage_date",
                                "WarehousingDate",
                                "warehousingDate",
                                "warehousing_date")),
                candidate.sourceUpdatedAt(),
                candidate.receivedAt());
    }

    private static String transferRemark(
            Map<String, Object> content,
            Map<String, Object> list,
            TransferInboundMatch inboundMatch) {
        String remark = first(content, list, "Remark", "remark");
        if (inboundMatch == null) return remark;
        String prefix = inboundMatch.manualResolutionId() == null ? "匹配" : "人工确认匹配";
        String inbound =
                prefix
                        + "订货宝调拨入库 "
                        + inboundMatch.sourceReceiptNo()
                        + "，目标仓 "
                        + inboundMatch.targetWarehouseNo();
        return blank(remark) ? inbound : remark + "；" + inbound;
    }

    private static String stockOutTypeCode(Shipment summary, Map<String, Object> payload) {
        Map<String, Object> list = map(payload == null ? null : mapObject(payload.get("list")));
        Map<String, Object> content =
                map(payload == null ? null : mapObject(payload.get("detail")));
        String sourceTypeId =
                firstNonBlank(
                        summary == null ? null : summary.typeId(),
                        first(content, list, "TypeID", "TypeId", "typeID", "typeId", "type_id"));
        String sourceTypeName =
                firstNonBlank(
                        summary == null ? null : summary.typeName(),
                        first(content, list, "TypeName", "typeName", "type_name", "ShipsTypeName"));
        String normalizedTypeId = sourceTypeId == null ? "" : sourceTypeId.strip();
        if ("-2".equals(normalizedTypeId)) return "PURCHASE_RETURN";
        if ("10".equals(normalizedTypeId)) return "SALES";
        if ("11".equals(normalizedTypeId)) return "INVENTORY_LOSS";
        if ("17".equals(normalizedTypeId)) return "OTHER";
        if ("18".equals(normalizedTypeId)) return "TRANSFER";
        if ("19".equals(normalizedTypeId)) return "JOINT_OPERATION";
        String normalizedTypeName = sourceTypeName == null ? "" : sourceTypeName.strip();
        if (normalizedTypeName.contains("采购退货")) return "PURCHASE_RETURN";
        if (normalizedTypeName.contains("销售")) return "SALES";
        if (normalizedTypeName.contains("盘亏")) return "INVENTORY_LOSS";
        if (normalizedTypeName.contains("其他")) return "OTHER";
        if (normalizedTypeName.contains("调拨")) return "TRANSFER";
        if (normalizedTypeName.contains("联营")) return "JOINT_OPERATION";
        throw new ProjectionRejected(
                "DHB_STOCK_OUT_TYPE_UNSUPPORTED",
                "订货宝出库类型暂不支持，不能投影到ERP出库单",
                "DETAIL",
                Map.of("supported", "type_id=-2采购退货,10销售出库,11盘亏,17其他,18调拨出库,19联营"),
                Map.of(
                        "sourceTypeId",
                        safeValue(sourceTypeId),
                        "sourceTypeName",
                        safeValue(sourceTypeName)));
    }

    private static SalesOrderCommand withRevision(SalesOrderCommand source, Integer revision) {
        return new SalesOrderCommand(
                source.customerId(),
                source.sourceSystemCode(),
                source.sourceOrderNo(),
                source.sourceStatusCode(),
                source.sourceCreatorId(),
                source.sourceCreatorStaffCode(),
                source.sourceCreatorName(),
                source.customerCodeSnapshot(),
                source.customerNameSnapshot(),
                source.contactNameSnapshot(),
                source.contactPhoneSnapshot(),
                source.regionCode(),
                source.ownerSalesUserId(),
                source.ownerSalesName(),
                source.ownerEmployeeCode(),
                source.ownerEmployeeNameSnapshot(),
                source.orderDate(),
                source.orderTypeCode(),
                source.paymentMethodCode(),
                source.paymentVoucherKeys(),
                source.sourceUnpaidAmount(),
                source.discountRate(),
                source.discountAmount(),
                source.remark(),
                source.lines(),
                source.submit(),
                revision,
                source.businessOrderNoOverride(),
                source.sourceCreatedAt(),
                source.sourceUpdatedAt(),
                source.sourceModifierId(),
                source.sourceModifierName(),
                source.syncedBy(),
                source.syncedAt());
    }

    private static SalesOrderCommand withOrderDate(SalesOrderCommand source, Instant orderDate) {
        return new SalesOrderCommand(
                source.customerId(),
                source.sourceSystemCode(),
                source.sourceOrderNo(),
                source.sourceStatusCode(),
                source.sourceCreatorId(),
                source.sourceCreatorStaffCode(),
                source.sourceCreatorName(),
                source.customerCodeSnapshot(),
                source.customerNameSnapshot(),
                source.contactNameSnapshot(),
                source.contactPhoneSnapshot(),
                source.regionCode(),
                source.ownerSalesUserId(),
                source.ownerSalesName(),
                source.ownerEmployeeCode(),
                source.ownerEmployeeNameSnapshot(),
                orderDate,
                source.orderTypeCode(),
                source.paymentMethodCode(),
                source.paymentVoucherKeys(),
                source.sourceUnpaidAmount(),
                source.discountRate(),
                source.discountAmount(),
                source.remark(),
                source.lines(),
                source.submit(),
                source.revision(),
                source.businessOrderNoOverride(),
                source.sourceCreatedAt(),
                source.sourceUpdatedAt(),
                source.sourceModifierId(),
                source.sourceModifierName(),
                source.syncedBy(),
                source.syncedAt());
    }

    private static SalesOrderCommand withExistingOrderContext(
            SalesOrderCommand source, SalesOrderDetailView current) {
        var vouchers = new LinkedHashSet<>(current.paymentVoucherKeys());
        if (source.paymentVoucherKeys() != null) vouchers.addAll(source.paymentVoucherKeys());
        return new SalesOrderCommand(
                source.customerId(),
                current.sourceSystemCode(),
                current.sourceOrderNo(),
                source.sourceStatusCode(),
                source.sourceCreatorId(),
                source.sourceCreatorStaffCode(),
                source.sourceCreatorName(),
                source.customerCodeSnapshot(),
                source.customerNameSnapshot(),
                source.contactNameSnapshot(),
                source.contactPhoneSnapshot(),
                firstNonBlank(current.regionCode(), source.regionCode()),
                firstNonBlank(current.ownerSalesUserId(), source.ownerSalesUserId()),
                firstNonBlank(current.ownerSalesName(), source.ownerSalesName()),
                firstNonBlank(current.ownerEmployeeCode(), source.ownerEmployeeCode()),
                firstNonBlank(
                        current.ownerEmployeeNameSnapshot(), source.ownerEmployeeNameSnapshot()),
                current.orderDate(),
                source.orderTypeCode(),
                source.paymentMethodCode(),
                List.copyOf(vouchers),
                source.sourceUnpaidAmount(),
                source.discountRate(),
                source.discountAmount(),
                withCityDefaultExplanation(source.remark(), current.remark()),
                source.lines(),
                source.submit(),
                source.revision(),
                source.businessOrderNoOverride(),
                source.sourceCreatedAt(),
                source.sourceUpdatedAt(),
                source.sourceModifierId(),
                source.sourceModifierName(),
                source.syncedBy(),
                source.syncedAt());
    }

    private static String withCityDefaultExplanation(String incoming, String existing) {
        if (existing == null) return incoming;
        // 来源备注可更新，首次默认归属的依据须继续留在订单上；不改变任何归属或同步保护规则。
        var reasons = existing.lines().map(String::strip)
                .filter(line -> line.startsWith("订货宝订单未设置业务员，按")).distinct().toList();
        String result = Objects.toString(incoming, "").strip();
        for (String reason : reasons) {
            if (!result.contains(reason)) result = result.isEmpty() ? reason : result + "\n" + reason;
        }
        return reasons.isEmpty() ? incoming : result;
    }

    private static List<String> mergedVouchers(List<String> existing, List<String> incoming) {
        var keys = new LinkedHashSet<String>();
        if (existing != null) keys.addAll(existing);
        if (incoming != null) keys.addAll(incoming);
        return List.copyOf(keys);
    }

    private static SalesPaymentRecordCommand withRevision(
            SalesPaymentRecordCommand source, Integer revision, List<String> existingVouchers) {
        return new SalesPaymentRecordCommand(
                source.connectorId(),
                source.sourceSystemCode(),
                source.sourceDocumentNo(),
                source.orderId(),
                source.collectorStaffCode(),
                source.collectorNameSnapshot(),
                source.paymentTime(),
                source.paymentMethodCode(),
                source.paidAmount(),
                mergedVouchers(existingVouchers, source.voucherKeys()),
                source.remark(),
                revision,
                source.sourceCreatedAt(),
                source.sourceUpdatedAt(),
                source.sourceModifierId(),
                source.sourceModifierName(),
                source.syncedBy(),
                source.syncedAt(),
                source.sourcePaymentStatusCode(),
                source.sourceCheckedBy(),
                source.sourceCheckedAt());
    }

    private static FundDocumentCommand withRevision(
            FundDocumentCommand source, Integer revision, List<String> existingVouchers) {
        return new FundDocumentCommand(
                source.connectorId(),
                source.sourceSystemCode(),
                source.directionCode(),
                source.relatedOrderId(),
                source.salesOrderNoSnapshot(),
                source.customerId(),
                source.customerCodeSnapshot(),
                source.customerNameSnapshot(),
                source.counterpartyTypeCode(),
                source.counterpartyCodeSnapshot(),
                source.counterpartyNameSnapshot(),
                source.handlerStaffCode(),
                source.handlerStaffNameSnapshot(),
                source.occurredTime(),
                source.settlementMethodCode(),
                source.businessTypeCode(),
                source.documentStatusCode(),
                source.amount(),
                source.sourceDocumentNo(),
                source.sourceOrderNo(),
                source.paymentSerialNo(),
                source.bankAccountName(),
                source.bankName(),
                source.bankAccountNo(),
                source.submittedAt(),
                source.confirmedAt(),
                source.sourceAttachmentKeys(),
                mergedVouchers(existingVouchers, source.voucherKeys()),
                source.remark(),
                revision);
    }

    private static SalesShipmentCommand withRevision(
            SalesShipmentCommand source, Integer revision) {
        return new SalesShipmentCommand(
                source.connectorId(),
                source.sourceSystemCode(),
                source.sourceDocumentNo(),
                source.salesOrderId(),
                source.warehouseId(),
                source.stockOutOrderId(),
                source.stockOutNo(),
                source.shipmentStatusCode(),
                source.logisticsCompany(),
                source.trackingNo(),
                source.shipTime(),
                source.lines(),
                source.remark(),
                revision);
    }

    private static SalesShipmentCommand withStockOut(
            SalesShipmentCommand source, ProjectedStockOut stockOut) {
        return new SalesShipmentCommand(
                source.connectorId(),
                source.sourceSystemCode(),
                source.sourceDocumentNo(),
                source.salesOrderId(),
                source.warehouseId(),
                stockOut.stockOutOrderId(),
                stockOut.stockOutNo(),
                source.shipmentStatusCode(),
                source.logisticsCompany(),
                source.trackingNo(),
                source.shipTime(),
                source.lines(),
                source.remark(),
                source.revision());
    }

    static CallerIdentity orderServiceCaller(UUID tenantId) {
        return new CallerIdentity(
                "SERVICE",
                SERVICE_PRINCIPAL_ID,
                tenantId,
                null,
                null,
                UUID.randomUUID(),
                0,
                0,
                0,
                Set.of("DHB_ORDER_SYNC_SERVICE"),
                DOMAIN_PERMISSIONS);
    }

    private static Long requiredInternalId(
            ExternalObjectMapping mapping, String sourceOrderNo, String label) {
        if (mapping == null
                || mapping.internalObjectId() == null
                || mapping.internalObjectId() < 1) {
            throw new ProjectionRejected(
                    "DHB_ORDER_MAPPING_TARGET_MISSING",
                    "订货宝订单" + label + "映射缺少内部对象ID",
                    "MAPPING",
                    Map.of("required", label + " internalObjectId"),
                    Map.of("sourceOrderNo", sourceOrderNo));
        }
        return mapping.internalObjectId();
    }

    private static boolean shouldSubmit(String internalStatusCode) {
        return Set.of(
                        "PENDING_OUTBOUND",
                        "PENDING_SHIPPED",
                        "RECEIVED",
                        "COMPLETED",
                        "FORCE_COMPLETED",
                        "RETURNED")
                .contains(internalStatusCode);
    }

    private static boolean isCancelled(String internalStatusCode) {
        return "CANCELLED".equals(internalStatusCode);
    }

    /** 订货宝来源状态 → 内部状态码；无法确认的状态返回 null，由调用方进问题池，不允许落入默认分支。 */
    private static String dhbOrderStatusCode(String sourceStatus) {
        String value = text(sourceStatus);
        if (value == null) return null;
        String normalized = value.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "pricing", "待核价" -> "PENDING_PRICING";
            case "pending", "待审核" -> "PENDING_REVIEW";
            case "stock_up", "stockup", "待出库" -> "PENDING_OUTBOUND";
            case "shipped", "待发货" -> "PENDING_SHIPPED";
            case "received", "待收货" -> "RECEIVED";
            case "finished", "已完成" -> "COMPLETED";
            case "forcedone", "强制完成" -> "FORCE_COMPLETED";
            case "cancel", "canceled", "cancelled", "closed", "已取消" -> "CANCELLED";
            case "return", "returned", "已退货" -> "RETURNED";
            case "delete", "deleted", "removed", "已删除" -> "DELETED";
            default -> null;
        };
    }

    /** 未映射的订货宝订单状态进入问题池，而不是用默认分支写入业务主表。 */
    private static String requireDhbOrderStatusCode(String sourceStatus, String sourceOrderNo) {
        String code = dhbOrderStatusCode(sourceStatus);
        if (code != null) return code;
        throw new ProjectionRejected(
                "DHB_ORDER_STATUS_UNKNOWN",
                "订货宝订单状态无法映射到内部状态，需人工核对后补字典",
                "STATUS",
                Map.of("required", "待核价/待审核/待出库/待发货/待收货/已完成/强制完成/已取消/已退货之一"),
                Map.of(
                        "sourceOrderNo",
                        safeValue(sourceOrderNo),
                        "sourceStatus",
                        safeValue(sourceStatus)));
    }

    private static boolean salesOrderDraft(SalesOrderDetailView current) {
        return current != null && "DRAFT".equalsIgnoreCase(current.orderStatusCode());
    }

    /** 只接受已核实状态；新状态不能通过默认分支变成有效回款。 */
    static String verifiedReceiptStatus(String sourceStatus) {
        String value = lower(sourceStatus);
        if (value == null) return "UNKNOWN";
        // 订货宝待财务确认已经是回款；财务确认仅推进到已核对。
        if ("pend_receipt".equals(value)) return "RECEIVED";
        if (paymentCancelled(value)) return "CANCELLED";
        if (Set.of(
                        "pend_receipted",
                        "confirmed",
                        "confirm",
                        "receipted",
                        "received",
                        "completed",
                        "finished",
                        "已收款",
                        "已确认",
                        "已审核")
                .contains(value)) return "CONFIRMED";
        if (value.startsWith("pend")
                || Set.of("draft", "new", "waiting", "wait", "created").contains(value)
                || value.contains("待")) return "PENDING";
        return "UNKNOWN";
    }

    /** 收款单入账状态：接口未返回状态时必须由明确的状态筛选提供证据； 显式出现未识别状态值时保留 UNKNOWN 交人工核对，取消状态仍按取消处理。 */
    static String receiptIntakeStatus(DhbClient.Receipt receipt) {
        if (receiptCancelled(receipt == null ? null : receipt.status())) return "CANCELLED";
        if (receipt == null) return "UNKNOWN";
        if (receipt.status() == null || receipt.status().isBlank()) return "UNKNOWN";
        return verifiedReceiptStatus(receipt.status());
    }

    private static boolean receiptCancelled(String sourceStatus) {
        String value = lower(sourceStatus);
        return "canceled".equals(value) || "cancelled".equals(value) || "c".equals(value);
    }

    private static boolean paymentCancelled(String sourceStatus) {
        String value = lower(sourceStatus);
        return "canceled".equals(value)
                || "cancelled".equals(value)
                || "c".equals(value)
                || "cancel".equals(value)
                || "closed".equals(value)
                || "已取消".equals(value);
    }

    private static String shipmentStatusCode(String sourceStatus) {
        String value = lower(sourceStatus);
        if (Set.of("shipped", "receivedin", "received", "cancelled")
                .contains(Objects.toString(value, "")))
            return DhbShipmentSourceMapper.status(value);
        if (value == null) return "CREATED";
        if (Set.of("signed", "received", "completed", "finished", "done", "confirm").contains(value)
                || value.contains("签收")
                || value.contains("完成")) {
            return "SIGNED";
        }
        if (Set.of("cancel", "canceled", "cancelled", "closed").contains(value)
                || value.contains("取消")) {
            return "CANCELLED";
        }
        if (Set.of("created", "new", "draft", "pending").contains(value) || value.contains("待")) {
            return "CREATED";
        }
        return "SHIPPED";
    }

    private static String fundDocumentStatusCode(
            String sourceStatus, Map<String, Object> attributes) {
        String source =
                firstNonBlank(
                        sourceStatus,
                        first(
                                attributes,
                                "Status",
                                "status",
                                "PayStatus",
                                "payStatus",
                                "paymentStatus"));
        String value = lower(source);
        if (value == null) return "PENDING";
        if ("pend_receipted".equals(value)) return "CONFIRMED";
        if (paymentCancelled(value) || value.contains("取消")) return "CANCELLED";
        if (Set.of(
                                "pending",
                                "wait",
                                "waiting",
                                "new",
                                "draft",
                                "created",
                                "pend",
                                "pend_receipt",
                                "pend_receipted")
                        .contains(value)
                || value.startsWith("pend")
                || value.contains("待")) {
            return "PENDING";
        }
        return "CONFIRMED";
    }

    private static String receiptFundBusinessTypeCode(
            String sourceBusinessType, Map<String, Object> attributes, String sourceOrderNo) {
        if ("refund_red_reversal".equals(lower(first(attributes, "TypeId")))) return "REVERSAL";
        String source =
                firstNonBlank(
                        sourceBusinessType,
                        first(
                                attributes,
                                "IncexpId",
                                "incexpId",
                                "businessType",
                                "BusinessType",
                                "IncexpName",
                                "incexpName",
                                "BusinessTypeName",
                                "businessTypeName"));
        String value = lower(source);
        if (value == null) return blank(sourceOrderNo) ? "CUSTOMER_RECHARGE" : "ORDER_RECEIPT";
        if (value.contains("充值") || value.contains("预存") || value.contains("余额")) {
            return "CUSTOMER_RECHARGE";
        }
        if (value.contains("冲正") || value.contains("回冲") || value.contains("红冲")) {
            return "REVERSAL";
        }
        return switch (value) {
            case "13" -> "ORDER_RECEIPT";
            case "1", "8", "19" -> "CUSTOMER_RECHARGE";
            case "9", "10" -> "REVERSAL";
            default -> blank(sourceOrderNo) ? "CUSTOMER_RECHARGE" : "ORDER_RECEIPT";
        };
    }

    private static String paymentFundBusinessTypeCode(
            String sourceBusinessType, Map<String, Object> attributes) {
        String source =
                firstNonBlank(
                        sourceBusinessType,
                        first(
                                attributes,
                                "IncexpId",
                                "incexpId",
                                "businessType",
                                "BusinessType",
                                "IncexpName",
                                "incexpName",
                                "BusinessTypeName",
                                "businessTypeName"));
        String value = lower(source);
        if (value == null) return "BALANCE_DEDUCTION";
        if (value.contains("退款") || value.contains("refund")) {
            return "CUSTOMER_REFUND";
        }
        if (value.contains("冲正") || value.contains("回冲") || value.contains("红冲")) {
            return "REVERSAL";
        }
        if (value.contains("余额")
                || value.contains("抵扣")
                || value.contains("消费")
                || value.contains("预存")) {
            return "BALANCE_DEDUCTION";
        }
        return switch (value) {
            case "2" -> "CUSTOMER_REFUND";
            case "5" -> "BALANCE_DEDUCTION";
            case "9", "10" -> "REVERSAL";
            default -> "BALANCE_DEDUCTION";
        };
    }

    private static String receiptSourceOrderNo(Receipt receipt, Map<String, Object> attributes) {
        return firstNonBlank(
                receipt == null ? null : receipt.orderNumber(),
                first(
                        attributes,
                        "OrdersNum",
                        "ordersNum",
                        "orders_num",
                        "OrderSN",
                        "orderSn",
                        "order_sn",
                        "OrderNo",
                        "orderNo",
                        "order_no",
                        "SourceOrderNo",
                        "sourceOrderNo",
                        "source_order_no"));
    }

    private static String paymentSourceOrderNo(Payment payment, Map<String, Object> attributes) {
        return firstNonBlank(
                payment == null ? null : payment.orderNumber(),
                first(
                        attributes,
                        "OrdersNum",
                        "ordersNum",
                        "orders_num",
                        "OrderSN",
                        "orderSn",
                        "order_sn",
                        "OrderNo",
                        "orderNo",
                        "order_no",
                        "SourceOrderNo",
                        "sourceOrderNo",
                        "source_order_no"));
    }

    private static String paymentMethodCode(Receipt receipt, Map<String, Object> attributes) {
        String source =
                firstNonBlank(
                        receipt == null ? null : receipt.paymentMethod(),
                        receipt == null ? null : receipt.businessType(),
                        first(
                                attributes,
                                "TypeId",
                                "typeId",
                                "BankPrefix",
                                "bankPrefix",
                                "BankName",
                                "bankName"));
        return paymentMethodCode(source);
    }

    private static String paymentMethodCode(Payment payment, Map<String, Object> attributes) {
        String source =
                firstNonBlank(
                        payment == null ? null : payment.paymentMethod(),
                        payment == null ? null : payment.businessType(),
                        first(
                                attributes,
                                "TypeId",
                                "typeId",
                                "BankPrefix",
                                "bankPrefix",
                                "BankName",
                                "bankName"));
        return paymentMethodCode(source);
    }

    private static String paymentMethodCode(String source) {
        String value = lower(source);
        if (value == null) return null;
        if (value.contains("alipay") || value.contains("支付宝")) return "ALIPAY";
        if (value.contains("wechat")
                || value.contains("weixin")
                || value.contains("micro")
                || value.contains("微信")) return "WECHAT";
        if (value.contains("cash") || value.contains("现金")) return "CASH";
        if (value.contains("deposit") || value.contains("预存")) return "DEPOSIT";
        if (value.contains("credit") || value.contains("赊")) return "CREDIT";
        if (value.contains("bank")
                || value.contains("offline")
                || value.contains("transfer")
                || value.contains("netbank")
                || value.contains("银行")
                || value.contains("转账")) {
            return "BANK_TRANSFER";
        }
        return "OTHER";
    }

    private static String receiptPaymentSerialNo(Receipt receipt, Map<String, Object> attributes) {
        return firstNonBlank(
                receipt == null ? null : receipt.serialNumber(),
                first(
                        attributes,
                        "SerialNumber",
                        "serialNumber",
                        "PaySerialNumber",
                        "paySerialNumber",
                        "TradeNo",
                        "tradeNo",
                        "TransactionNo",
                        "transactionNo",
                        "FlowNo",
                        "flowNo"));
    }

    private static String paymentSerialNo(Payment payment, Map<String, Object> attributes) {
        return firstNonBlank(
                payment == null ? null : payment.serialNumber(),
                first(
                        attributes,
                        "SerialNumber",
                        "serialNumber",
                        "PaySerialNumber",
                        "paySerialNumber",
                        "TradeNo",
                        "tradeNo",
                        "TransactionNo",
                        "transactionNo",
                        "FlowNo",
                        "flowNo"));
    }

    private static String receiptBankAccountName(Receipt receipt, Map<String, Object> attributes) {
        return firstNonBlank(
                receipt == null ? null : receipt.accountName(),
                first(
                        attributes,
                        "AccountName",
                        "accountName",
                        "OpenName",
                        "openName",
                        "BankAccountName",
                        "bankAccountName"));
    }

    private static String paymentBankAccountName(Payment payment, Map<String, Object> attributes) {
        return firstNonBlank(
                payment == null ? null : payment.accountName(),
                first(
                        attributes,
                        "AccountName",
                        "accountName",
                        "OpenName",
                        "openName",
                        "BankAccountName",
                        "bankAccountName"));
    }

    private static String receiptBankName(Receipt receipt, Map<String, Object> attributes) {
        return firstNonBlank(
                receipt == null ? null : receipt.bankName(),
                first(attributes, "BankName", "bankName", "Bank", "bank", "OpenBank", "openBank"));
    }

    private static String paymentBankName(Payment payment, Map<String, Object> attributes) {
        return firstNonBlank(
                payment == null ? null : payment.bankName(),
                first(attributes, "BankName", "bankName", "Bank", "bank", "OpenBank", "openBank"));
    }

    private static String receiptBankAccountNo(Receipt receipt, Map<String, Object> attributes) {
        return firstNonBlank(
                receipt == null ? null : receipt.accountNumber(),
                first(
                        attributes,
                        "AccountNumber",
                        "accountNumber",
                        "BankAccount",
                        "bankAccount",
                        "BankAccountNo",
                        "bankAccountNo",
                        "AccountNo",
                        "accountNo"));
    }

    private static String paymentBankAccountNo(Payment payment, Map<String, Object> attributes) {
        return firstNonBlank(
                payment == null ? null : payment.accountNumber(),
                first(
                        attributes,
                        "AccountNumber",
                        "accountNumber",
                        "BankAccount",
                        "bankAccount",
                        "BankAccountNo",
                        "bankAccountNo",
                        "AccountNo",
                        "accountNo"));
    }

    private static Instant sourceSubmittedAt(Instant typed, Map<String, Object> attributes) {
        return firstInstant(
                attributes,
                Map.of(),
                typed,
                "SubmitDate",
                "submitDate",
                "SubmitTime",
                "submitTime",
                "CreateDate",
                "createDate",
                "CreateTime",
                "createTime");
    }

    private static String sourceConfirmedBy(String status, Map<String, Object> attributes) {
        return "CONFIRMED".equals(status)
                ? first(attributes, "ConfirmName", "ConfirmUserName", "AuditName")
                : null;
    }

    private static Instant sourceConfirmedAt(
            String statusCode, Instant typed, Map<String, Object> attributes) {
        if (!"CONFIRMED".equals(statusCode)) return null;
        return firstInstant(
                attributes,
                Map.of(),
                null,
                "ConfirmDate",
                "confirmDate",
                "ConfirmTime",
                "confirmTime",
                "AuditDate",
                "auditDate",
                "AuditTime",
                "auditTime",
                "CheckDate",
                "checkDate");
    }

    private List<String> sourceAttachmentKeys(
            Connector connector, String sourceDocumentNo, Map<String, Object> attributes) {
        List<SourceAttachmentRef> refs = sourceAttachmentRefs(attributes);
        if (refs.isEmpty()) return List.of();
        if (fundAttachmentStorage == null || fundAttachmentKeyFactory == null)
            throw new IllegalStateException("DHB_ATTACHMENT_STORAGE_UNAVAILABLE: 自有附件存储未配置，稍后重试");
        List<String> values = new ArrayList<>();
        for (SourceAttachmentRef ref : refs) {
            if (blank(ref.sourceUrl()))
                throw new IllegalStateException("DHB_ATTACHMENT_URL_MISSING: 附件缺少下载地址");
            DownloadedFile downloaded = client.downloadAttachment(connector, ref.sourceUrl());
            String objectKey =
                    fundAttachmentKeyFactory.generate(
                            connector.tenantId().toString(),
                            sourceDocumentNo,
                            ref.sourceUrl(),
                            downloaded.content(),
                            ref.originalName(),
                            downloaded.contentType());
            fundAttachmentStorage.put(
                    connector.tenantId().toString(),
                    objectKey,
                    ref.originalName(),
                    downloaded.contentType(),
                    downloaded.content());
            addCandidate(values, objectKey);
        }
        return cleanDistinct(values);
    }

    private static List<SourceAttachmentRef> sourceAttachmentRefs(Map<String, Object> attributes) {
        List<SourceAttachmentRef> values = new ArrayList<>();
        for (String key :
                List.of(
                        "resource",
                        "Attachment",
                        "Attachments",
                        "attachment",
                        "attachments",
                        "File",
                        "Files",
                        "file",
                        "files",
                        "Voucher",
                        "Vouchers",
                        "voucher",
                        "vouchers",
                        "Bill",
                        "Bills",
                        "ReceiptImages",
                        "PaymentImages",
                        "Images",
                        "imgs",
                        "pics",
                        "file_url",
                        "fileUrl",
                        "url")) {
            addAttachmentValue(values, firstObject(attributes, key));
        }
        return List.copyOf(values);
    }

    private static void addAttachmentValue(List<SourceAttachmentRef> values, Object value) {
        if (value == null) return;
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                addAttachmentValue(values, item);
            }
            return;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> row = stringMap(map);
            String url =
                    first(row, "url", "fileUrl", "file_url", "path", "key", "objectKey", "cosKey");
            String name =
                    first(
                            row,
                            "old_name",
                            "name",
                            "fileName",
                            "file_name",
                            "originalName",
                            "original_name");
            addAttachmentCandidate(values, url, name);
            return;
        }
        String raw = text(value);
        if (raw == null) return;
        for (String token : raw.split("[,，;；|\\n]+")) {
            addAttachmentCandidate(values, token, null);
        }
    }

    private static void addAttachmentCandidate(
            List<SourceAttachmentRef> values, String sourceUrl, String originalName) {
        String url = text(sourceUrl);
        String name = text(originalName);
        if (url == null && name == null) return;
        SourceAttachmentRef ref = new SourceAttachmentRef(url, name);
        if (!values.contains(ref)) values.add(ref);
    }

    private static String receiptRemark(Receipt receipt, Map<String, Object> attributes) {
        List<String> parts = new ArrayList<>();
        addRemark(parts, receipt == null ? null : receipt.remark());
        addRemark(parts, receipt == null ? null : receipt.serialNumber());
        addRemark(parts, receipt == null ? null : receipt.bankName());
        addRemark(parts, receipt == null ? null : receipt.accountNumber());
        addRemark(parts, first(attributes, "Remark", "remark"));
        return parts.isEmpty() ? null : String.join("；", parts);
    }

    private static String paymentRemark(Payment payment, Map<String, Object> attributes) {
        List<String> parts = new ArrayList<>();
        addRemark(parts, payment == null ? null : payment.remark());
        addRemark(parts, payment == null ? null : payment.receiptNumber());
        addRemark(parts, payment == null ? null : payment.serialNumber());
        addRemark(parts, payment == null ? null : payment.bankName());
        addRemark(parts, payment == null ? null : payment.accountNumber());
        addRemark(parts, first(attributes, "Remark", "remark"));
        return parts.isEmpty() ? null : String.join("；", parts);
    }

    private static void addRemark(List<String> values, String value) {
        String text = text(value);
        if (text != null && !values.contains(text)) values.add(text);
    }

    private static String unitCode(String sourceUnit) {
        String value = text(sourceUnit);
        if (value == null) {
            throw new ProjectionRejected(
                    "DHB_ORDER_LINE_UNIT_MISSING",
                    "订货宝订单明细缺少单位，不能生成销售订单",
                    "DETAIL",
                    Map.of("required", "unitCode"),
                    Map.of());
        }
        String productUnitCode = productUnitCode(value);
        if (productUnitCode != null) return productUnitCode;
        throw new ProjectionRejected(
                "DHB_ORDER_LINE_UNIT_UNMAPPED",
                "订货宝订单明细单位未映射到我方PRODUCT_UNIT编码",
                "MAPPING",
                Map.of("required", "PRODUCT_UNIT", "rawDictionary", "DHB_UNIT"),
                Map.of("sourceUnit", value));
    }

    private static String optionalUnitCode(String sourceUnit) {
        if (blank(sourceUnit)) return null;
        try {
            return unitCode(sourceUnit);
        } catch (ProjectionRejected ignored) {
            return null;
        }
    }

    private static String productUnitCode(String sourceUnit) {
        String value = text(sourceUnit);
        if (value == null) return null;
        String alias = UNIT_ALIASES.get(value);
        if (alias != null) return alias;
        String normalized = value.toUpperCase(Locale.ROOT);
        if (INTERNAL_CODE.matcher(normalized).matches()
                && SUPPORTED_PRODUCT_UNIT_CODES.contains(normalized)) {
            return normalized;
        }
        return null;
    }

    private static List<Observation> unitDictionaryItems() {
        List<Observation> observations =
                new ArrayList<>(
                        PRODUCT_UNIT_DICTIONARY_ITEMS.size() + DHB_UNIT_DICTIONARY_ITEMS.size());
        observations.addAll(PRODUCT_UNIT_DICTIONARY_ITEMS);
        observations.addAll(DHB_UNIT_DICTIONARY_ITEMS);
        return List.copyOf(observations);
    }

    private static void validateTask(SyncTaskContext task) {
        if (task == null) {
            throw new IllegalArgumentException("订货宝同步任务不存在");
        }
        if (!"ORDER".equalsIgnoreCase(task.objectType())) {
            throw new IllegalArgumentException("当前订货同步只支持 objectType=ORDER");
        }
        if (!task.enabled()) {
            throw new IllegalStateException("订货宝同步任务已禁用");
        }
        if (!"ACTIVE".equalsIgnoreCase(task.connectorStatus())) {
            throw new IllegalStateException("订货宝连接器未启用");
        }
        if ("PAUSED".equalsIgnoreCase(task.taskStatus())) {
            throw new IllegalStateException("订货宝同步任务已暂停");
        }
    }

    private static ReplayTarget replayTarget(SyncRunCommand command) {
        if (command == null) return null;
        String sourceObjectType = text(command.sourceObjectType());
        String sourceId = text(command.sourceId());
        if (sourceObjectType == null && sourceId == null) return null;
        if (sourceObjectType == null || sourceId == null) {
            throw new IllegalArgumentException("订货宝单对象重放必须同时提供 sourceObjectType 和 sourceId");
        }
        if (command.from() != null || command.to() != null) {
            throw new IllegalArgumentException("订货宝单对象重放不能同时提供同步窗口 from/to");
        }
        String normalizedObjectType = sourceObjectType.toUpperCase(Locale.ROOT);
        if (!SOURCE_OBJECT_SALES_ORDER.equals(normalizedObjectType)
                && !SOURCE_OBJECT_ERP_STOCK_OUT.equals(normalizedObjectType)
                && !SOURCE_OBJECT_SALES_SHIPMENT.equals(normalizedObjectType)
                && !SOURCE_OBJECT_FUND_PAYMENT.equals(normalizedObjectType)) {
            throw new IllegalArgumentException(
                    "当前订货宝单对象重放只支持 sourceObjectType="
                            + SOURCE_OBJECT_SALES_ORDER
                            + "、"
                            + SOURCE_OBJECT_ERP_STOCK_OUT
                            + " 或 "
                            + SOURCE_OBJECT_SALES_SHIPMENT
                            + "、"
                            + SOURCE_OBJECT_FUND_PAYMENT);
        }
        return new ReplayTarget(normalizedObjectType, sourceId);
    }

    private Window resolveWindow(SyncTaskContext task, SyncRunCommand command) {
        Instant from = command == null ? null : command.from();
        Instant to = command == null ? null : command.to();
        if ((from == null) != (to == null)) {
            throw new IllegalArgumentException("同步窗口 from 和 to 必须同时提供");
        }
        if (from == null) {
            return checkpointWindow(task);
        }
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("同步窗口 from 必须早于 to");
        }
        return new Window(from, to);
    }

    private Window checkpointWindow(SyncTaskContext task) {
        Instant to = Instant.now().minus(SCHEDULED_WINDOW_SAFETY_LAG);
        SyncCheckpoint checkpoint = store.loadCheckpoint(task.tenantId(), task.taskId());
        Instant checkpointAt = checkpoint == null ? null : checkpoint.sourceUpdatedAt();
        if (checkpointAt == null && checkpoint != null) {
            checkpointAt = parseInstant(checkpoint.cursorValue());
        }
        int overlapSeconds =
                task.overlapSeconds() > 0
                        ? task.overlapSeconds()
                        : DEFAULT_INCREMENTAL_OVERLAP_SECONDS;
        Instant from =
                checkpointAt == null
                        ? to.minus(SCHEDULED_BOOTSTRAP_LOOKBACK)
                        : checkpointAt.minusSeconds(overlapSeconds);
        if (!from.isBefore(to)) {
            from = to.minusSeconds(1);
        }
        return new Window(from, to);
    }

    private static Instant parseInstant(String value) {
        if (blank(value)) return null;
        try {
            return Instant.parse(value.strip());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static TimeWindow timeWindow(Window window) {
        return window == null ? null : new TimeWindow(window.from(), window.to());
    }

    private static String sourceObjectTypeForShipment(String stockOutTypeCode) {
        return "SALES".equals(stockOutTypeCode)
                ? SOURCE_OBJECT_SALES_SHIPMENT
                : SOURCE_OBJECT_ERP_STOCK_OUT;
    }

    private static Instant windowFrom(Window window) {
        return window == null ? null : window.from();
    }

    private static Instant windowTo(Window window) {
        return window == null ? null : window.to();
    }

    private static int resolvePageSize(SyncTaskContext task, SyncRunCommand command) {
        int pageSize =
                command == null || command.pageSize() == null
                        ? task.batchSize()
                        : command.pageSize();
        if (pageSize <= 0) {
            pageSize = DEFAULT_PAGE_SIZE;
        }
        if (pageSize > 1000) {
            throw new IllegalArgumentException("订货宝订单分页 pageSize 不能超过1000");
        }
        return pageSize;
    }

    private static int resolveMaxPages(Integer value) {
        int maxPages = value == null ? DEFAULT_MAX_PAGES : value;
        if (maxPages < 1 || maxPages > 500) {
            throw new IllegalArgumentException("订货宝订单maxPages必须在1到500之间");
        }
        return maxPages;
    }

    private static int normalizeDetailConcurrency(int value) {
        if (value < 1 || value > MAX_DETAIL_CONCURRENCY) {
            throw new IllegalArgumentException("订货宝订单明细并发度必须在1到" + MAX_DETAIL_CONCURRENCY + "之间");
        }
        return value;
    }

    private ExecutorService newDetailExecutor() {
        if (detailConcurrency == 1) {
            return null;
        }
        int poolId = DETAIL_EXECUTOR_SEQUENCE.incrementAndGet();
        return Executors.newFixedThreadPool(
                detailConcurrency,
                runnable -> {
                    Thread thread = new Thread(runnable, "rigour-dhb-detail-" + poolId + "-worker");
                    thread.setDaemon(true);
                    return thread;
                });
    }

    private static void shutdownDetailExecutor(ExecutorService executor) {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private <T> List<ProjectionOutcome> projectDetails(
            ExecutorService executor,
            String workerName,
            List<T> items,
            Function<T, ProjectionOutcome> projector) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        if (executor == null || items.size() == 1) {
            List<ProjectionOutcome> outcomes = new ArrayList<>(items.size());
            for (T item : items) {
                outcomes.add(projector.apply(item));
            }
            return outcomes;
        }
        List<Future<ProjectionOutcome>> futures = new ArrayList<>(items.size());
        for (T item : items) {
            futures.add(executor.submit(() -> projector.apply(item)));
        }
        List<ProjectionOutcome> outcomes = new ArrayList<>(futures.size());
        for (Future<ProjectionOutcome> future : futures) {
            try {
                outcomes.add(future.get(DETAIL_PROJECTION_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("订货宝" + workerName + "并发处理被中断", exception);
            } catch (TimeoutException exception) {
                future.cancel(true);
                throw new IllegalStateException("订货宝" + workerName + "并发处理超时", exception);
            } catch (ExecutionException exception) {
                Throwable cause = exception.getCause();
                if (cause instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException("订货宝" + workerName + "并发处理失败", cause);
            }
        }
        return outcomes;
    }

    private static List<Map<String, Object>> rows(Map<String, Object> root, String... keys) {
        for (String key : keys) {
            Object value = firstObject(root, key);
            if (value instanceof Iterable<?> iterable) {
                List<Map<String, Object>> result = new ArrayList<>();
                for (Object item : iterable) {
                    if (item instanceof Map<?, ?> map) result.add(stringMap(map));
                }
                return List.copyOf(result);
            }
            if (value instanceof Map<?, ?> map) return List.of(stringMap(map));
        }
        return List.of();
    }

    private static String first(
            Map<String, Object> preferred, Map<String, Object> fallback, String... keys) {
        for (String key : keys) {
            String value = text(firstObject(preferred, key));
            if (value != null) return value;
            value = text(firstObject(fallback, key));
            if (value != null) return value;
        }
        return null;
    }

    private static String first(Map<String, Object> row, String... keys) {
        for (String key : keys) {
            String value = text(firstObject(row, key));
            if (value != null) return value;
        }
        return null;
    }

    private static List<String> candidates(
            Map<String, Object> preferred, Map<String, Object> fallback, String... keys) {
        List<String> result = new ArrayList<>();
        for (String key : keys) {
            addCandidate(result, text(firstObject(preferred, key)));
            addCandidate(result, text(firstObject(fallback, key)));
        }
        return List.copyOf(result);
    }

    private static List<String> candidates(Map<String, Object> source, String... keys) {
        return candidates(source, Map.<String, Object>of(), keys);
    }

    private static void addCandidate(List<String> values, String value) {
        if (blank(value)) return;
        String normalized = value.strip();
        if (!values.contains(normalized)) values.add(normalized);
    }

    private static void addNormalizedSkuCandidate(
            List<String> values, String productSourceId, String skuSourceId) {
        if (blank(productSourceId) || blank(skuSourceId)) return;
        addCandidate(
                values, DhbIntegrationService.normalizedSkuSourceId(productSourceId, skuSourceId));
    }

    private static List<String> cleanDistinct(List<String> values) {
        List<String> result = new ArrayList<>();
        for (String value : values == null ? List.<String>of() : values) {
            addCandidate(result, text(value));
        }
        return List.copyOf(result);
    }

    private static String firstClean(List<String> values) {
        List<String> cleaned = cleanDistinct(values);
        return cleaned.isEmpty() ? null : cleaned.getFirst();
    }

    private static Object firstObject(Map<String, Object> row, String... keys) {
        if (row == null || row.isEmpty()) return null;
        for (String key : keys) {
            Object direct = row.get(key);
            if (direct != null) return direct;
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(key)) return entry.getValue();
            }
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (!blank(value)) return value.strip();
        }
        return null;
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        if (values == null) return null;
        for (T value : values) {
            if (value != null) return value;
        }
        return null;
    }

    private static boolean paymentStatusOnly(CallerIdentity caller) {
        return caller != null && caller.roles() != null && caller.roles().contains("DHB_PAYMENT_STATUS_ONLY");
    }

    private static boolean protectHistory(CallerIdentity caller) {
        return "SERVICE".equals(caller.principalScope())
                && caller.roles().contains("DHB_PROTECT_HISTORY");
    }

    static Instant receiptBusinessTime(Receipt receipt, String sourceReceiptNo) {
        Instant business =
                sourceBusinessTime(
                        "DHB_RECEIPT_BUSINESS_TIME_MISSING",
                        "订货宝缺少付款日期 ReceiptsDate，无法判断历史补录边界",
                        "sourceReceiptNo",
                        sourceReceiptNo,
                        receipt == null ? null : receipt.transactionAt());
        return operationBusinessTime(business, receipt.createdAt(), sourceReceiptNo);
    }

    /** 先按原业务日期识别历史补录；切换后按用户确认的完整操作时间入账，不用修改时间兜底。 */
    static Instant operationBusinessTime(Instant business, Instant operation, String sourceNo) {
        if (business.isBefore(HISTORY_CUTOVER)) return business;
        if (operation == null || operation.isBefore(HISTORY_CUTOVER)) {
            throw new ProjectionRejected(
                    "DHB_OPERATION_TIME_REVIEW",
                    "订货宝操作时间缺失或早于历史切换点，需核对后同步",
                    "DETAIL",
                    Map.of("required", "CreateDate >= 2026-09-04 00:00 +08:00"),
                    Map.of("sourceNo", safeValue(sourceNo)));
        }
        return operation;
    }

    private static Instant sourceBusinessTime(
            String code, String message, String actualKey, String actualValue, Instant... values) {
        Instant value = firstNonNull(values);
        if (value != null) return value;
        throw new ProjectionRejected(
                code,
                message,
                "DETAIL",
                Map.of("required", "source business time"),
                Map.of(actualKey, safeValue(actualValue)));
    }

    private static Instant firstInstant(
            Map<String, Object> preferred,
            Map<String, Object> fallback,
            Instant typed,
            String... keys) {
        Instant value = instant(firstObject(preferred, keys));
        if (value != null) return value;
        value = instant(firstObject(fallback, keys));
        return value == null ? typed : value;
    }

    private static Instant instant(Object value) {
        if (value == null) return null;
        if (value instanceof Instant instant) return instant;
        String text = text(value);
        if (text == null) return null;
        if (text.matches("\\d{10}")) return Instant.ofEpochSecond(Long.parseLong(text));
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException ignored) {
            try {
                return LocalDateTime.parse(text, D_HMS).atZone(SOURCE_ZONE).toInstant();
            } catch (DateTimeParseException ignoredAgain) {
                try {
                    return LocalDate.parse(text).atStartOfDay(SOURCE_ZONE).toInstant();
                } catch (DateTimeParseException ignoredDate) {
                    return null;
                }
            }
        }
    }

    private static BigDecimal decimal(Object value) {
        if (value == null) return null;
        if (value instanceof BigDecimal decimal) return decimal;
        if (value instanceof Number number) return new BigDecimal(number.toString());
        String text = text(value);
        if (text == null) return null;
        try {
            return new BigDecimal(text.replace(",", ""));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static BigDecimal zeroIfNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static Map<String, Object> map(Map<String, Object> value) {
        return value == null ? Map.of() : new LinkedHashMap<>(value);
    }

    private static Map<String, Object> mapObject(Object value) {
        if (value instanceof Map<?, ?> map) return stringMap(map);
        return Map.of();
    }

    private static Map<String, Object> stringMap(Map<?, ?> value) {
        Map<String, Object> result = new LinkedHashMap<>();
        value.forEach(
                (key, item) -> {
                    if (key != null) result.put(String.valueOf(key), item);
                });
        return result;
    }

    private static String text(Object value) {
        if (value == null) return null;
        String result = String.valueOf(value).strip();
        return result.isEmpty() || "null".equalsIgnoreCase(result) ? null : result;
    }

    private static String lower(String value) {
        String text = text(value);
        return text == null ? null : text.toLowerCase(Locale.ROOT);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String safeValue(String value) {
        return value == null ? "" : value;
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return "订货宝同步失败";
        }
        String redacted =
                message.replaceAll(
                        "(?i)(password|token|skey|serialnumber|api[-_]?key|cookie|session|sid)\\s*[:=]\\s*[^,;\\s}]+",
                        "$1=[REDACTED]");
        return redacted.length() > 2000 ? redacted.substring(0, 2000) : redacted;
    }

    private static String safeLogValue(String value) {
        String text = text(value);
        if (text == null) return null;
        String redacted =
                text.replaceAll(
                        "(?i)(token|signature|sign|sid|session|key)=([^&\\s]+)", "$1=[REDACTED]");
        return redacted.length() > 80 ? redacted.substring(0, 80) : redacted;
    }

    private record Window(Instant from, Instant to) {}

    private record PreparedSalesOrder(
            String sourceOrderNo,
            String sourceStatus,
            SalesOrderCommand command,
            boolean cancelled,
            boolean regionFromCustomer) {}

    private record PreparedSalesPayment(
            String sourceReceiptNo, String sourceOrderNo, SalesPaymentRecordCommand command) {}

    private record PreparedFundDocument(
            String sourceDocumentNo, String sourceOrderNo, FundDocumentCommand command) {}

    private record SourceAttachmentRef(String sourceUrl, String originalName) {
        String displayValue() {
            return firstNonBlank(originalName, sourceUrl);
        }
    }

    private record PreparedSalesShipment(
            String sourceShipmentNo,
            String sourceOrderNo,
            SalesOrderDetailView salesOrder,
            SalesShipmentCommand command) {
        PreparedSalesShipment withStockOut(ProjectedStockOut stockOut) {
            return new PreparedSalesShipment(
                    sourceShipmentNo,
                    sourceOrderNo,
                    salesOrder,
                    DhbOrderSyncService.withStockOut(command, stockOut));
        }
    }

    private record PreparedStockOut(
            String sourceShipmentNo,
            String stockOutTypeCode,
            ExternalStockOutProjectionCommand command) {}

    private record PreparedTransferStockOut(
            String sourceShipmentNo,
            String transferSourceDocumentNo,
            ExternalTransferStockOutProjectionCommand command) {}

    private record PreparedTransferStockIn(
            String sourceStockInNo,
            String transferSourceDocumentNo,
            ExternalTransferStockInProjectionCommand command) {}

    private record PreparedTransferOrder(
            String sourceTransferNo,
            Long sourceWarehouseId,
            Long targetWarehouseId,
            Instant sourceCreatedAt,
            String outboundOperatorStaffCode,
            String outboundOperatorStaffName,
            String inboundOperatorStaffCode,
            String inboundOperatorStaffName,
            List<ExternalTransferOrderProjectionLineCommand> lines,
            ExternalTransferOrderProjectionCommand command) {
        private PreparedTransferOrder {
            lines = lines == null ? List.of() : List.copyOf(lines);
        }
    }

    private record TransferInboundMatch(
            String sourceReceiptNo,
            Long targetWarehouseId,
            String targetWarehouseNo,
            Instant inboundTime,
            Instant stockOutTime,
            String operatorStaffCode,
            String operatorStaffName,
            UUID manualResolutionId) {
        private TransferInboundMatch withManualResolutionId(UUID value) {
            return new TransferInboundMatch(
                    sourceReceiptNo,
                    targetWarehouseId,
                    targetWarehouseNo,
                    inboundTime,
                    stockOutTime,
                    operatorStaffCode,
                    operatorStaffName,
                    value);
        }
    }

    private record PreparedGenericStockOut(
            String sourceShipmentNo,
            String stockOutTypeCode,
            ExternalGenericStockOutProjectionCommand command) {}

    private record ProjectedStockOut(
            Long stockOutOrderId, String stockOutNo, String stockOutTypeCode, boolean duplicate) {}

    private record ProjectedTransferStockOut(
            Long transferOrderId,
            String transferNo,
            Long stockOutOrderId,
            String stockOutNo,
            boolean duplicate) {}

    private record ProjectedTransferStockIn(
            Long stockInOrderId, String stockInNo, boolean duplicate) {}

    private record ProjectedTransferOrder(
            Long transferOrderId, String transferNo, boolean duplicate) {}

    private record InventoryStockOutLine(
            Long productId,
            Long productVariantId,
            String productCodeSnapshot,
            String skuCodeSnapshot,
            String productNameSnapshot,
            String unitCode,
            BigDecimal quantity,
            String remark) {}

    private record EmployeeProjection(String employeeCode, String employeeName) {}

    private record TransferLineSignature(List<String> lines) {
        TransferLineSignature {
            lines = lines == null ? List.of() : List.copyOf(lines);
        }

        boolean empty() {
            return lines.isEmpty();
        }
    }

    private static final class InventoryStockOutLineAccumulator {
        private final Long productId;
        private final Long productVariantId;
        private final String productCodeSnapshot;
        private final String skuCodeSnapshot;
        private final String productNameSnapshot;
        private final String unitCode;
        private BigDecimal quantity;
        private String remark;

        private InventoryStockOutLineAccumulator(InventoryStockOutLine line) {
            this.productId = line.productId();
            this.productVariantId = line.productVariantId();
            this.productCodeSnapshot = line.productCodeSnapshot();
            this.skuCodeSnapshot = line.skuCodeSnapshot();
            this.productNameSnapshot = line.productNameSnapshot();
            this.unitCode = line.unitCode();
            this.quantity = line.quantity();
            this.remark = line.remark();
        }

        static InventoryStockOutLineAccumulator from(InventoryStockOutLine line) {
            return new InventoryStockOutLineAccumulator(line);
        }

        InventoryStockOutLineAccumulator merge(InventoryStockOutLine line) {
            quantity = quantity.add(line.quantity());
            remark = mergedRemark(remark, line.remark());
            return this;
        }

        InventoryStockOutLine toLine() {
            return new InventoryStockOutLine(
                    productId,
                    productVariantId,
                    productCodeSnapshot,
                    skuCodeSnapshot,
                    productNameSnapshot,
                    unitCode,
                    quantity,
                    remark);
        }

        private static String mergedRemark(String left, String right) {
            if (blank(left)) return right;
            if (blank(right) || left.contains(right.strip())) return left;
            return left + "；" + right.strip();
        }
    }

    private static final class SalesOrderLineAccumulator {
        private final Long productId;
        private final String sourceLineId;
        private final Long productVariantId;
        private final String productCodeSnapshot;
        private final String skuCodeSnapshot;
        private final String productNameSnapshot;
        private final String specificationSnapshot;
        private final String unitCode;
        private BigDecimal quantity;
        private BigDecimal originalAmount;
        private BigDecimal discountAmount;
        private String remark;

        private SalesOrderLineAccumulator(SalesOrderLineCommand line) {
            this.productId = line.productId();
            this.sourceLineId = line.sourceLineId();
            this.productVariantId = line.productVariantId();
            this.productCodeSnapshot = line.productCodeSnapshot();
            this.skuCodeSnapshot = line.skuCodeSnapshot();
            this.productNameSnapshot = line.productNameSnapshot();
            this.specificationSnapshot = line.specificationSnapshot();
            this.unitCode = line.unitCode();
            this.quantity = line.quantity();
            this.originalAmount = line.quantity().multiply(line.unitPrice());
            this.discountAmount = zeroIfNull(line.discountAmount());
            this.remark = line.remark();
        }

        static SalesOrderLineAccumulator from(SalesOrderLineCommand line) {
            return new SalesOrderLineAccumulator(line);
        }

        SalesOrderLineAccumulator merge(SalesOrderLineCommand line) {
            quantity = quantity.add(line.quantity());
            originalAmount = originalAmount.add(line.quantity().multiply(line.unitPrice()));
            discountAmount = discountAmount.add(zeroIfNull(line.discountAmount()));
            remark = mergedRemark(remark, line.remark());
            return this;
        }

        SalesOrderLineCommand toCommand() {
            BigDecimal unitPrice =
                    quantity.compareTo(BigDecimal.ZERO) > 0
                            ? originalAmount.divide(quantity, 6, RoundingMode.HALF_UP)
                            : BigDecimal.ZERO;
            return new SalesOrderLineCommand(
                    productId,
                    productVariantId,
                    productCodeSnapshot,
                    skuCodeSnapshot,
                    productNameSnapshot,
                    specificationSnapshot,
                    unitCode,
                    quantity,
                    unitPrice,
                    null,
                    discountAmount,
                    remark,
                    sourceLineId);
        }

        private static String mergedRemark(String left, String right) {
            if (blank(left)) return right;
            if (blank(right) || left.contains(right.strip())) return left;
            return left + "；" + right.strip();
        }
    }

    private static final class SalesShipmentLineAccumulator {
        private final Long salesOrderLineId;
        private final Long productId;
        private final Long productVariantId;
        private final String productCodeSnapshot;
        private final String skuCodeSnapshot;
        private final String productNameSnapshot;
        private final String specificationSnapshot;
        private final String unitCode;
        private BigDecimal shippedQuantity;
        private String remark;

        private SalesShipmentLineAccumulator(SalesShipmentLineCommand line) {
            this.salesOrderLineId = line.salesOrderLineId();
            this.productId = line.productId();
            this.productVariantId = line.productVariantId();
            this.productCodeSnapshot = line.productCodeSnapshot();
            this.skuCodeSnapshot = line.skuCodeSnapshot();
            this.productNameSnapshot = line.productNameSnapshot();
            this.specificationSnapshot = line.specificationSnapshot();
            this.unitCode = line.unitCode();
            this.shippedQuantity = line.shippedQuantity();
            this.remark = line.remark();
        }

        static SalesShipmentLineAccumulator from(SalesShipmentLineCommand line) {
            return new SalesShipmentLineAccumulator(line);
        }

        SalesShipmentLineAccumulator merge(SalesShipmentLineCommand line) {
            shippedQuantity = shippedQuantity.add(line.shippedQuantity());
            remark = mergedRemark(remark, line.remark());
            return this;
        }

        SalesShipmentLineCommand toCommand() {
            return new SalesShipmentLineCommand(
                    salesOrderLineId,
                    productId,
                    productVariantId,
                    productCodeSnapshot,
                    skuCodeSnapshot,
                    productNameSnapshot,
                    specificationSnapshot,
                    unitCode,
                    shippedQuantity,
                    remark);
        }

        private static String mergedRemark(String left, String right) {
            if (blank(left)) return right;
            if (blank(right) || left.contains(right.strip())) return left;
            return left + "；" + right.strip();
        }
    }

    /** 投影结果；{@code REVIEW} 表示登记来源后等待门店人工核对，不计入阻塞型 rejected。 */
    enum ProjectionOutcome {
        CREATED,
        CHANGED,
        ACCEPTED,
        DUPLICATE,
        REVIEW,
        LOGISTICS_PRESERVED,
        MANUAL_RECEIPT_REVIEW,
        WAIT_RECEIPT,
        REJECTED
    }

    private record MappingLookupKey(
            UUID tenantId, UUID connectorId, String sourceObjectType, String sourceObjectId) {}

    private static final class SourceOrderDependency {
        private RuntimeException failure;
    }

    private record ReplayTarget(String sourceObjectType, String sourceId) {}

    static final class Counts {
        long fetched;
        long accepted;
        long created;
        long changed;
        long repaired;
        long duplicate;
        long review;
        long rejected;
        long logisticsPreserved;

        void add(ProjectionOutcome outcome) {
            switch (outcome) {
                case CREATED -> {
                    created++;
                    accepted++;
                }
                case CHANGED, ACCEPTED -> {
                    changed++;
                    accepted++;
                }
                case DUPLICATE -> duplicate++;
                case REVIEW, MANUAL_RECEIPT_REVIEW, WAIT_RECEIPT -> review++;
                case LOGISTICS_PRESERVED -> {
                    logisticsPreserved++;
                    rejected++;
                }
                case REJECTED -> rejected++;
            }
        }

        void addAll(List<ProjectionOutcome> outcomes) {
            for (ProjectionOutcome outcome : outcomes) {
                add(outcome);
            }
        }

        String status() {
            return rejected == 0 ? "SUCCEEDED" : "PARTIAL";
        }
    }

    private static final class ProjectionRejected extends RuntimeException {
        private final String code;
        private final String checkType;
        private final Map<String, Object> expected;
        private final Map<String, Object> actual;

        ProjectionRejected(
                String code,
                String message,
                String checkType,
                Map<String, Object> expected,
                Map<String, Object> actual) {
            super(message);
            this.code = code;
            this.checkType = checkType;
            this.expected = expected == null ? Map.of() : Map.copyOf(expected);
            this.actual = actual == null ? Map.of() : Map.copyOf(actual);
        }

        String code() {
            return code;
        }

        String checkType() {
            return checkType;
        }

        Map<String, Object> expected() {
            return expected;
        }

        Map<String, Object> actual() {
            return actual;
        }
    }

    private Audit syncDictionaryValues(
            CallerIdentity caller,
            String sourceType,
            java.util.Collection<BusinessDictionaryBatchClient.Observation> observations) {
        return dictionaryMappings == null
                ? dictionaryClient.sync(caller, sourceType, observations)
                : dictionaryMappings.sync(caller, sourceType, observations);
    }
}
