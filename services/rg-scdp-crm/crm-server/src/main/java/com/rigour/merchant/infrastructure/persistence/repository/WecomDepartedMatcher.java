package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory.*;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * 将离职成员企微 userid（如 LiangHuiMing、LuoCheng_1）归属回 HR 离职员工姓名与原所属部门。
 * 优先级：1) 历史企微在岗名册精确记录；2) HR 离职档案全拼（含多音字）+ 离职日期相近匹配。
 */
final class WecomDepartedMatcher {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Map<Character, List<String>> PINYIN = loadPinyin();

    private WecomDepartedMatcher() {}

    record ResolvedOwner(String employeeCode, String name, String departmentId, String departmentName) {}

    private static Map<Character, List<String>> loadPinyin() {
        var map = new HashMap<Character, List<String>>(8192);
        try (var stream = WecomDepartedMatcher.class.getResourceAsStream("/wecom/pinyin.tsv")) {
            if (stream == null) return Map.of();
            try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    int tab = line.indexOf('\t');
                    if (tab != 1) continue;
                    char ch = line.charAt(0);
                    String[] parts = line.substring(2).split(",");
                    var list = new ArrayList<String>(parts.length);
                    for (String p : parts) if (!p.isBlank()) list.add(p.trim().toLowerCase(Locale.ROOT));
                    if (!list.isEmpty()) map.put(ch, List.copyOf(list));
                }
            }
        } catch (Exception ignored) {
            return Map.of();
        }
        return Map.copyOf(map);
    }

    static String normalizeUid(String uid) {
        if (uid == null) return "";
        String cleaned = uid.strip().replaceAll("[_\\-\\d]+$", "");
        return cleaned.replaceAll("[^A-Za-z]", "").toLowerCase(Locale.ROOT);
    }

    static Set<String> pinyinCombinations(String name) {
        if (name == null || name.isBlank()) return Set.of();
        List<String> combos = List.of("");
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isWhitespace(c)) continue;
            List<String> readings = PINYIN.get(c);
            if (readings == null || readings.isEmpty()) return Set.of();
            var next = new ArrayList<String>(Math.min(32, combos.size() * readings.size()));
            for (String prefix : combos) {
                for (String r : readings) {
                    if (next.size() < 32) next.add(prefix + r);
                }
            }
            combos = next;
        }
        return new HashSet<>(combos);
    }

    static Map<String, ResolvedOwner> resolveAll(
            Collection<Handover> pending,
            Account[] previousAccounts,
            List<DepartedStaff> departedStaff) {
        if (pending == null || pending.isEmpty()) return Map.of();
        var prevByUid = new HashMap<String, Account>();
        if (previousAccounts != null) {
            for (var a : previousAccounts) {
                if (a != null && a.uid() != null && a.employee() != null) {
                    prevByUid.putIfAbsent(a.uid().toLowerCase(Locale.ROOT), a);
                }
            }
        }
        var byPinyin = new HashMap<String, List<DepartedStaff>>();
        if (departedStaff != null) {
            for (var staff : departedStaff) {
                if (staff == null || staff.name() == null || staff.name().isBlank()) continue;
                for (String py : pinyinCombinations(staff.name())) {
                    byPinyin.computeIfAbsent(py, k -> new ArrayList<>()).add(staff);
                }
            }
        }
        var earliestLeftByUid = new HashMap<String, Long>();
        for (var h : pending) {
            earliestLeftByUid.merge(h.uid(), h.leftAt(), Math::min);
        }
        var resolved = new HashMap<String, ResolvedOwner>();
        for (var entry : earliestLeftByUid.entrySet()) {
            String uid = entry.getKey();
            long dimissionEpoch = entry.getValue();
            var prev = prevByUid.get(uid.toLowerCase(Locale.ROOT));
            if (prev != null) {
                resolved.put(uid, new ResolvedOwner(prev.code(), prev.name(), prev.department(), prev.team()));
                continue;
            }
            String key = normalizeUid(uid);
            var candidates = byPinyin.get(key);
            if (candidates == null || candidates.isEmpty()) continue;
            LocalDate dimissionDate = Instant.ofEpochSecond(dimissionEpoch).atZone(SHANGHAI).toLocalDate();
            DepartedStaff best = pickClosest(candidates, dimissionDate);
            if (best != null) {
                resolved.put(uid, new ResolvedOwner(best.code(), best.name(), best.department(), best.team()));
            }
        }
        return resolved;
    }

    private static DepartedStaff pickClosest(List<DepartedStaff> candidates, LocalDate dimissionDate) {
        if (candidates.size() == 1) {
            var only = candidates.getFirst();
            long diff = dayDiff(only.leaveDate(), dimissionDate);
            return diff <= 180 ? only : null;
        }
        DepartedStaff best = null;
        long bestDiff = Long.MAX_VALUE;
        int ties = 0;
        for (var c : candidates) {
            long diff = dayDiff(c.leaveDate(), dimissionDate);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = c;
                ties = 1;
            } else if (diff == bestDiff) {
                ties++;
            }
        }
        return best != null && bestDiff <= 45 && ties == 1 ? best : null;
    }

    private static long dayDiff(String leaveDate, LocalDate target) {
        if (leaveDate == null || leaveDate.isBlank()) return 90;
        try {
            return Math.abs(ChronoUnit.DAYS.between(LocalDate.parse(leaveDate.strip()), target));
        } catch (Exception ignored) {
            return 90;
        }
    }
}
