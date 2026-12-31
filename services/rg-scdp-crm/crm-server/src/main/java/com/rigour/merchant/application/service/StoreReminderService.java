package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.StoreReminders.*;

import com.rigour.merchant.application.port.out.StorePoolStore;
import com.rigour.merchant.application.port.out.StoreReminderStore;
import com.rigour.merchant.application.port.out.StoreReminderStore.*;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.RequestValidationException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class StoreReminderService {
    private static final String READ = "crm:pool:private-read";
    private static final String WRITE = "crm:store:visit-write";
    private static final Set<String> KINDS = Set.of(FIRST, OVERDUE, NO_ORDER, REVISIT, EXPIRING, HISTORY);
    private final StorePoolService pools;
    private final StorePoolStore policies;
    private final StoreReminderStore store;
    private final Clock clock;
    private final int noOrderDays;

    public StoreReminderService(StorePoolService pools, StorePoolStore policies, StoreReminderStore store,
            Clock clock, @Value("${crm.reminders.unconverted-days:3}") int noOrderDays) {
        if (noOrderDays < 1 || noOrderDays > 365) throw new IllegalArgumentException("未成交跟进间隔应为1至365天");
        this.pools = pools;
        this.policies = policies;
        this.store = store;
        this.clock = clock;
        this.noOrderDays = noOrderDays;
    }
    private Rules rules(StoreScope scope) {
        var policy = policies.currentPolicy(scope.access().tenantId());
        // Only the early warning uses the company's current lead time. This never changes a protection window.
        return new Rules(24, noOrderDays, 60, policy == null ? 0 : policy.dueSoonHours());
    }
    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MICROS); }

    private StoreScope scope(String action) {
        AuthorizationContext.requirePermission(action);
        var scope = PersonLinkService.readScopes(pools, List.of(action)).getFirst();
        var a = scope.access();
        if (a.grants().isEmpty() || a.employeeId() == null || a.employeeCode() == null)
            throw new AuthorizationDeniedException(action);
        return scope;
    }
    private void confirm(StoreScope first) {
        var current = scope(first.access().action());
        StoreDetailRead.samePrincipal(first, current);
        if (!first.access().equals(current.access()) || !first.departmentMembers().equals(current.departmentMembers()))
            throw new AuthorizationDeniedException(READ);
    }
    public Summary summary() {
        var read = scope(READ);
        var result = store.summary(read, rules(read), now());
        confirm(read);
        return result;
    }
    public Page page(String kind, String cursor, int size) {
        validate(kind != null && KINDS.contains(kind) && size >= 1 && size <= 50);
        var page = parseCursor(cursor, kind);
        var read = scope(READ);
        StoreScope writer = null;
        if (Set.of(NO_ORDER, REVISIT, EXPIRING).contains(kind) && read.access().permissions().contains(WRITE)
                && AuthorizationContext.hasPermission(WRITE)) {
            writer = scope(WRITE);
            StoreDetailRead.samePrincipal(read, writer);
        }
        var result = store.page(read, writer, rules(read), now(), kind, page, size);
        confirm(read);
        if (writer != null) confirm(writer);
        return result;
    }
    public Receipt recordContact(String storeId, RecordContact command) {
        id(storeId);
        validate(command != null);
        id(command.ownershipId());
        validate(command.kind() != null && Set.of(NO_ORDER, REVISIT, EXPIRING).contains(command.kind()));
        validate(command.requestId() != null && command.requestId().matches("[a-zA-Z0-9_-]{16,64}"));
        validate(command.channel() != null && Set.of("PHONE", "WECOM").contains(command.channel()));
        validate(command.baseAt() != null && command.note() != null && !command.note().isBlank()
                && command.note().length() <= 500 && command.note().codePoints().noneMatch(Character::isISOControl));
        var reader = scope(READ);
        var writer = scope(WRITE);
        StoreDetailRead.samePrincipal(reader, writer);
        return store.recordContact(reader, writer, rules(reader), this::now, storeId, command);
    }
    private static long id(String value) {
        validate(value != null && value.matches("[1-9][0-9]{0,18}"));
        try { return Long.parseLong(value); }
        catch (NumberFormatException e) { throw invalid(); }
    }
    private static Cursor parseCursor(String cursor, String kind) {
        if (cursor == null || cursor.isEmpty()) return null;
        validate(cursor.length() <= 80);
        String[] parts = cursor.split("-", -1);
        validate(parts.length == 4 && parts[0].equals(kind) && parts[1].matches("[0-9]{10,11}")
                && parts[2].matches("[0-9]{1,6}"));
        return new Cursor(Instant.ofEpochSecond(Long.parseLong(parts[1]), Long.parseLong(parts[2])*1000), id(parts[3]));
    }
    private static void validate(boolean ok) { if (!ok) throw invalid(); }
    private static RequestValidationException invalid() {
        return new RequestValidationException("请核对待办类型、跟进内容及分页参数");
    }
}
