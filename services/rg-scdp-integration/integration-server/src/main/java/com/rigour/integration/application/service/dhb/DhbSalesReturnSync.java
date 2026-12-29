package com.rigour.integration.application.service.dhb;

import com.rigour.integration.api.v1.model.DhbSyncOrchestrationStepView;
import com.rigour.integration.application.port.out.DhbClient;
import com.rigour.integration.application.port.out.DhbClient.*;
import com.rigour.integration.application.port.out.DhbIntegrationStore;
import com.rigour.integration.application.port.out.OrderSalesOrderProjectionClient;
import com.rigour.order.api.v1.model.HistorySyncModels.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;

/** 列表和明细分开读取。读取明细可能改变 isApi 分组，先完整收齐两个分组的单号。 */
final class DhbSalesReturnSync {
    static final String SCOPE = "SALES_RETURN";
    private final DhbClient client;
    private final OrderSalesOrderProjectionClient orders;
    private final DhbIntegrationStore raw;

    DhbSalesReturnSync(DhbClient client, OrderSalesOrderProjectionClient orders, DhbIntegrationStore raw) {
        this.client = client;
        this.orders = orders;
        this.raw = raw;
    }

    DhbSyncOrchestrationStepView run(Connector connector, Instant from, Instant until, int maxPages,
                                     Consumer<String> progress) {
        var window = new TimeWindow(from, until);
        var docs = new LinkedHashMap<String, ReturnSummary>();
        for (boolean updated : List.of(false, true)) {
            for (String flag : List.of("F", "T")) {
                collect(connector, window, updated, flag, maxPages, docs);
            }
        }
        var actor = DhbOrderSyncService.orderServiceCaller(connector.tenantId());
        int done = 0, changed = 0;
        var pending = new ArrayList<String>();
        for (var row : docs.values()) {
            String no = row.returnNumber();
            if (progress != null && done % 10 == 0) progress.accept("销售退货 " + done + "/" + docs.size());
            try {
                var detail = client.getReturnContent(connector, no);
                if (detail == null || !no.equals(detail.returnNumber()) || detail.summary() == null)
                    throw new IllegalStateException("退货单号不符");
                raw.persistRawLanding(connector.tenantId(), connector.connectorId(), "RETURN_CONTENT",
                        no, row.updatedAt(), detail.attributes());
                var document = document(connector.connectorId(), row, detail);
                var result = orders.saveSalesReturn(actor, document);
                if ("APPLIED".equals(result.state())) changed++;
                else if (!"UNCHANGED".equals(result.state())) pending.add(no + " " + result.reason());
                done++;
            } catch (RuntimeException ex) {
                throw new IllegalStateException("销售退货 " + no + " 同步失败，保留进度等待重试：" + ex.getMessage(), ex);
            }
        }
        return new DhbSyncOrchestrationStepView("ORDER", SCOPE,
                pending.isEmpty() ? "SUCCEEDED" : "SUCCEEDED_WITH_WARNINGS",
                UUID.randomUUID(), done, changed, pending.size(), Map.of(),
                "销售退货 " + done + " 张，待核 " + pending.size() + " 张 " +
                        String.join("，", pending.stream().limit(8).toList()));
    }

    private void collect(Connector connector, TimeWindow window, boolean updated, String flag, int maxPages,
                         Map<String, ReturnSummary> docs) {
        Set<String> seen = new HashSet<>();
        long total = -1;
        for (int pageNo = 0; pageNo < maxPages; pageNo++) {
            var query = new ReturnQuery(new PageRequest(seen.size(), 100), null, flag,
                    updated ? null : window, updated ? window : null, null, null);
            var page = client.getReturns(connector, query);
            if (total == -1) total = page.total();
            if (total < 0 || total != page.total() || page.items().size() != Math.min(100, total - seen.size()))
                throw new IllegalStateException("退货分页总数变化或缺页");
            for (ReturnSummary r : page.items()) {
                String no = r.returnNumber();
                if (no == null || no.isBlank() || !seen.add(no) || r.updatedAt() == null)
                    throw new IllegalStateException("退货单号重复或缺少版本时间 " + no);
                docs.merge(no, r, (a,b) -> {
                    if (a.updatedAt().equals(b.updatedAt()) && (!Objects.equals(a.status(), b.status())
                            || !Objects.equals(a.settlementAmount(), b.settlementAmount())))
                        throw new IllegalStateException("同一版本的退货信息冲突 " + no);
                    return a.updatedAt().isAfter(b.updatedAt()) ? a : b;
                });
            }
            if (seen.size() == total) return;
        }
        throw new IllegalStateException("退货分页未读完，禁止推进游标");
    }

    static SalesReturn document(UUID connector, ReturnSummary row, ReturnDetail detail) {
        var head = detail.summary();
        Object expected = row.attributes().get("ReturnsDetailsCount");
        if (!row.returnNumber().equals(detail.returnNumber()) || !Objects.equals(row.status(), head.status())
                || head.settlementAmount() == null || row.settlementAmount() == null
                || head.settlementAmount().compareTo(row.settlementAmount()) != 0
                || head.updatedAt() != null && !head.updatedAt().equals(row.updatedAt())
                || row.returnedAt() == null || row.updatedAt() == null
                || expected != null && Integer.parseInt(expected.toString()) != detail.lines().size()
                || detail.lines().isEmpty() && !"cancelled".equals(row.status()))
            throw new IllegalStateException("退货列表与明细金额、状态、版本或行数不一致");
        var items = detail.lines().stream().map(line -> {
            var fields = line.attributes();
            String orderNo = Objects.toString(fields.get("OrdersNum"), "").strip();
            if (orderNo.isEmpty()) orderNo = head.orderNumber();
            else if (head.orderNumber() != null && !head.orderNumber().isBlank()
                    && !orderNo.equals(head.orderNumber()))
                throw new IllegalStateException("退货单头与商品行原订单号冲突");
            return new ReturnItem(orderNo, Objects.toString(fields.get("orders_list_id"), null),
                    line.productCode(), line.quantity(), line.unitPrice(),
                    line.confirmedQuantity(), line.confirmedPrice());
        }).toList();
        return new SalesReturn(connector, row.returnNumber(), row.status(), row.returnedAt(),
                row.updatedAt(), row.settlementAmount(), items);
    }
}
