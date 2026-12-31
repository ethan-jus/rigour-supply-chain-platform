package com.rigour.shared.core.time;

import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

/** 移动工作台跨服务的历史日期契约。不用于计划排期、业务写入或后台报表。 */
public record WorkbenchHistory(LocalDate today) {
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    public static final LocalDate FIRST_DAY = LocalDate.of(2026, 1, 1);
    public static final Instant START = FIRST_DAY.atStartOfDay(ZONE).toInstant();

    public static WorkbenchHistory at(Clock clock) {
        return new WorkbenchHistory(LocalDate.now(clock.withZone(ZONE)));
    }

    public Instant untilExclusive() {
        return today.plusDays(1).atStartOfDay(ZONE).toInstant();
    }

    public void requireRange(LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to) || from.isBefore(FIRST_DAY) || to.isAfter(today)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "查询日期须在2026年1月1日至今天之间，开始日期不能晚于结束日期", List.of());
        }
    }
}
