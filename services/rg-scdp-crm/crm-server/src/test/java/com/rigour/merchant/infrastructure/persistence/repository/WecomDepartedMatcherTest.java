package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory.*;
import static org.assertj.core.api.Assertions.*;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;

class WecomDepartedMatcherTest {
    private static long epoch(String ymd) {
        return LocalDate.parse(ymd).atStartOfDay(ZoneId.of("Asia/Shanghai")).toEpochSecond();
    }

    @Test
    void matchesHistoricalRosterFirstAndFallsBackToHrDepartedPinyinWithDateProximity() {
        var pending = List.of(
                new Handover("ext1", "LiangHuiMing", epoch("2026-12-03")),
                new Handover("ext2", "ZhaiJiaHui", epoch("2026-12-04")),
                new Handover("ext3", "LuoCheng_1", epoch("2026-12-26")),
                new Handover("ext4", "FormerSeller", epoch("2026-12-28")));
        var prevAccounts = new Account[]{
                new Account("FormerSeller", "老销售", "99", "EMP99", "19", "广州市", true, true)
        };
        var departed = List.of(
                new DepartedStaff("EMP1", "梁慧明", "41", "东莞市", "2026-11-28"),
                new DepartedStaff("EMP2", "翟佳辉", "34", "无锡市", "2026-11-29"),
                new DepartedStaff("EMP3", "罗成", "28", "宁波市", "2026-12-25"),
                new DepartedStaff("EMP4", "罗城", "12", "西安市", "2025-01-01"));

        var resolved = WecomDepartedMatcher.resolveAll(pending, prevAccounts, departed);
        assertThat(resolved.get("FormerSeller")).satisfies(r -> {
            assertThat(r.name()).isEqualTo("老销售");
            assertThat(r.departmentName()).isEqualTo("广州市");
        });
        assertThat(resolved.get("LiangHuiMing")).satisfies(r -> {
            assertThat(r.name()).isEqualTo("梁慧明");
            assertThat(r.departmentName()).isEqualTo("东莞市");
        });
        assertThat(resolved.get("ZhaiJiaHui")).satisfies(r -> {
            assertThat(r.name()).isEqualTo("翟佳辉");
            assertThat(r.departmentName()).isEqualTo("无锡市");
        });
        assertThat(resolved.get("LuoCheng_1")).satisfies(r -> {
            assertThat(r.name()).isEqualTo("罗成");
            assertThat(r.departmentName()).isEqualTo("宁波市");
        });
    }
}
