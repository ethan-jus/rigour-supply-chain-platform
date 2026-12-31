package com.rigour.shared.core.time;

import static org.assertj.core.api.Assertions.*;

import com.rigour.shared.core.exception.BusinessException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

class WorkbenchHistoryTest {
    private WorkbenchHistory history(String instant) {
        return WorkbenchHistory.at(Clock.fixed(Instant.parse(instant), ZoneId.of("America/Los_Angeles")));
    }

    @Test void respectsBeijingMidnightIndependentlyOfTheJvmAndClockTimeZones() {
        var first = LocalDate.of(2026,1,1);
        assertThat(WorkbenchHistory.START).isEqualTo(Instant.parse("2025-12-31T16:00:00Z"));
        var history = history("2025-12-31T16:00:00Z");
        assertThat(history.today()).isEqualTo(first);
        history.requireRange(first, first);
        assertThatThrownBy(() -> history.requireRange(first.minusDays(1),first)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> history.requireRange(first,first.plusDays(1))).isInstanceOf(BusinessException.class);
        assertThat(history("2026-12-31T15:59:59.999Z").untilExclusive()).isEqualTo(Instant.parse("2026-12-31T16:00:00Z"));
        assertThat(history("2026-12-31T16:00:00Z").today()).isEqualTo(LocalDate.of(2027,1,1));
    }
}
