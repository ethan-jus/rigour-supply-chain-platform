package com.rigour.analytics.application.service;

import com.rigour.analytics.application.port.out.RegionalDisplayStore;
import com.rigour.analytics.application.port.out.RegionalDisplayStore.Device;
import com.rigour.analytics.application.port.out.RegionalDisplayStore.Plan;
import com.rigour.analytics.application.service.RegionalCoverage.*;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.CallerIdentity;

import java.math.*;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class RegionalDisplayService {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final RegionalDisplayStore store;
    private final BiDataScopeService scopes;
    private final SupplyDashboardRefreshService refresh;
    private final Clock clock;
    private final RegionalCoverage coverage;

    public RegionalDisplayService(RegionalDisplayStore store, BiDataScopeService scopes,
            SupplyDashboardRefreshService refresh, Clock clock, RegionalCoverage coverage) {
        this.coverage=coverage;
        this.store = store;
        this.scopes = scopes;
        this.refresh = refresh;
        this.clock = clock;
    }

    private CallerIdentity manager() {
        scopes.requireGlobalGovernance();
        refresh.requireRefreshAuthority();
        return AuthorizationContext.requireCurrent();
    }

    public Report report(LocalDate from, LocalDate to) {
        scopes.requireGlobalGovernance();
        var today=LocalDate.now(clock.withZone(ZONE));
        if (to==null || to.isAfter(today) || to.getYear()<1001 || from!=null && (from.getYear()<1001 || from.isAfter(to)))
            throw new IllegalArgumentException("请选择有效的统计日期");
        String tenant = AuthorizationContext.requireCurrent().tenantId().toString();
        Instant end = to.plusDays(1).atStartOfDay(ZONE).toInstant();
        var report = coverage.report(tenant, from == null ? null : from.atStartOfDay(ZONE).toInstant(), end);
        if (!report.configured()) return report;
        LocalDate first = from != null ? from : Optional.ofNullable(store.firstEvent(tenant))
                .map(i -> i.atZone(ZONE).toLocalDate()).orElse(to);
        var totals = store.totals(tenant, first.atStartOfDay(ZONE).toInstant(), end,
                regions(report, RegionalCoverage.captions(report)));
        var quality = new Quality(store.syncedAt(tenant), totals.incomplete()[1], totals.incomplete()[3]);
        return new Report(report.plan(), report.directory(), true, report.counts(), quality,report.reconciliation());
    }

    private static List<Set<String>> regions(Report report, List<Caption> captions) {
        List<Set<String>> regions=new ArrayList<>();
        var departments=report.directory().tradingDepartments();
        for (var caption:captions) {
            var names=new HashSet<>(caption.cities());
            for (var dep:departments) {
                var parts=List.of(dep.replace("市","").replace("战区","").split("[/／]"));
                if (names.containsAll(parts)) names.add(dep);
            }
            regions.add(names);
        }
        return regions;
    }

    public boolean save(Plan plan) {
        var actor=manager();
        return coverage.save(actor.tenantId(),actor.userId().toString(),plan);
    }

    public List<Device> devices() {
        return store.devices(manager().tenantId().toString());
    }

    public boolean bind(String code, String name) {
        var actor = manager();
        if (!valid(code) || name == null || name.isBlank() || name.length() > 60) return false;
        return store.bind(actor.tenantId().toString(), actor.userId().toString(),
                code, name.strip(), clock.instant());
    }

    public boolean disable(String code) {
        var actor = manager();
        return valid(code) && store.disable(actor.tenantId().toString(),
                actor.userId().toString(), code, clock.instant());
    }

    private static boolean valid(String code) {
        return code != null && code.matches("[0-9A-F]{20}");
    }

    /**
     * 对外仅提供按脱敏刻度上限归一化后的相对柱高与取整区间上限/步长。
     * 不返回租户、原始明细、精确峰值、目标或明细链接。
     */
    public record Display(String state, String code, LocalDate from, LocalDate to,
            Instant syncedAt, Boolean partial, int[][] heights,
            BigDecimal[] axisMax, BigDecimal[] axisStep, int[][] leaders, List<Caption> captions, Instant observedAt, String peopleCoverage, String orderCoverage, Integer matchedSales, Integer totalSales) {
        public static Display status(String state) {
            return new Display(state, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        }
        public static Display pairing(String code) {
            return new Display("PAIRING", code, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        }
    }

    private record ScaledMetric(int[] heights, BigDecimal axisMax, BigDecimal axisStep) {}

    private static final BigDecimal WAN = BigDecimal.valueOf(10000);
    private static final double[] NICE_MULTIPLIERS = {1, 1.2, 1.5, 2, 2.5, 3, 4, 5, 6, 8, 10};

    public Display read(String code, String period, String from, String to) {
        var binding = store.resolve(code, clock.instant());
        if (binding == null) return Display.pairing(code);
        if (binding.revoked()) return Display.status("REVOKED");
        String tenant = binding.tenant();
        Instant synced = store.syncedAt(tenant);
        if (synced == null) return Display.status("WAITING");
        LocalDate today = LocalDate.now(clock.withZone(ZONE));
        LocalDate start;
        LocalDate end = today;
        try {
            start = switch (period) {
                case "month" -> today.withDayOfMonth(1);
                case "quarter" -> today.withDayOfMonth(1).minusMonths((today.getMonthValue()-1) % 3);
                case "year" -> today.withDayOfYear(1);
                case "all" -> Optional.ofNullable(store.firstEvent(tenant))
                        .map(i -> i.atZone(ZONE).toLocalDate()).orElse(today);
                case "custom" -> {
                    end = LocalDate.parse(to == null ? "" : to);
                    yield LocalDate.parse(from == null ? "" : from);
                }
                default -> null;
            };
        } catch (DateTimeException ex) {
            return Display.status("INVALID");
        }
        if (start == null || start.getYear() < 1001 || end.isBefore(start) || end.isAfter(today))
            return Display.status("INVALID");
        var report=coverage.report(tenant,"all".equals(period)?null:start.atStartOfDay(ZONE).toInstant(),
                end.plusDays(1).atStartOfDay(ZONE).toInstant());
        if (!report.configured()) return Display.status("CONFIGURE");
        var captions=RegionalCoverage.captions(report);
        if ("all".equals(period) && report.counts().firstAdded()!=null) {
            var first=report.counts().firstAdded().atZone(ZONE).toLocalDate();
            if (first.isBefore(start)) start=first;
        }
        var totals = store.totals(tenant, start.atStartOfDay(ZONE).toInstant(),
                end.plusDays(1).atStartOfDay(ZONE).toInstant(),regions(report,captions));
        var metrics = totals.metrics();
        var counts=report.counts();
        boolean complete=counts.national()!=null && counts.observedAt()!=null
                && counts.groups().keySet().containsAll(Set.of(0,1,2,3,4))
                && counts.expiresAt()!=null && counts.expiresAt()>clock.millis();
        int matched=counts.sales().size(), total=report.directory().members().size();
        String peopleCoverage=!complete ? "WAITING" : matched<total ? "PARTIAL" : "READY";
        totals.incomplete()[0]=!"READY".equals(peopleCoverage);
        if (complete)
            for (int i=0;i<5;i++) metrics[0][i]=BigDecimal.valueOf(counts.groups().get(i));
        String orderCoverage = !totals.incomplete()[1] ? "READY"
                : Arrays.stream(metrics[1]).anyMatch(v -> v.signum()>0) ? "PARTIAL" : "UNLINKED";
        int[][] leaders = new int[metrics.length][];
        int[][] heights = new int[metrics.length][];
        BigDecimal[] axisMax = new BigDecimal[metrics.length];
        BigDecimal[] axisStep = new BigDecimal[metrics.length];
        for (int i = 0; i < metrics.length; i++) {
            // 各周期仅按已归属五区的原始值排名，保留并列。无有效销售覆盖时不评企微。
            leaders[i] = i == 0 && (!complete || matched == 0)
                    ? new int[0] : leaders(metrics[i]);
            var scaled = scaleMetric(metrics[i], i >= 2, totals.sparse()[i]);
            heights[i] = scaled.heights();
            axisMax[i] = scaled.axisMax();
            axisStep[i] = scaled.axisStep();
        }
        return new Display("READY", null, start, end, synced, totals.partial(),
                heights, axisMax, axisStep, leaders, captions, complete ? Instant.ofEpochMilli(counts.observedAt()) : null, peopleCoverage, orderCoverage, matched, total);
    }

    private static int[] leaders(BigDecimal[] row) {
        BigDecimal max = Arrays.stream(row).filter(Objects::nonNull)
                .max(BigDecimal::compareTo).orElse(BigDecimal.ZERO);
        if (max.signum() <= 0) return new int[0];
        return java.util.stream.IntStream.range(0, row.length)
                .filter(i -> row[i] != null && row[i].compareTo(max) == 0).toArray();
    }

    private static ScaledMetric scaleMetric(BigDecimal[] rawRow, boolean moneyInYuan, boolean sparse) {
        BigDecimal[] displayRow = new BigDecimal[rawRow.length];
        for (int i = 0; i < rawRow.length; i++) {
            BigDecimal v = rawRow[i] == null ? BigDecimal.ZERO : rawRow[i];
            displayRow[i] = moneyInYuan ? v.divide(WAN, 6, RoundingMode.HALF_UP) : v;
        }
        var maxAbs = Arrays.stream(displayRow).map(BigDecimal::abs)
                .max(BigDecimal::compareTo).orElse(BigDecimal.ZERO);
        if (maxAbs.signum() == 0) {
            return new ScaledMetric(new int[rawRow.length], BigDecimal.ZERO, BigDecimal.ZERO);
        }
        // 小样本只返回相对柱高，不提供能反推单笔金额或个位数门店的刻度。
        boolean relative = sparse || maxAbs.compareTo(moneyInYuan ? BigDecimal.ONE : BigDecimal.valueOf(100)) < 0;
        var axis = relative ? new BigDecimal[]{maxAbs, BigDecimal.ZERO} : computeNiceAxis(maxAbs, !moneyInYuan);
        int[] heights = Arrays.stream(displayRow).mapToInt(value -> {
            if (value.signum() == 0) return 0;
            int height = value.movePointRight(2)
                    .divide(axis[0], 0, RoundingMode.HALF_UP)
                    .intValueExact();
            if (height == 0) return value.signum();
            return Math.max(-100, Math.min(100, height));
        }).toArray();
        return new ScaledMetric(heights, relative ? BigDecimal.ZERO : axis[0], axis[1]);
    }

    /**
     * 按当前维度最大绝对值计算 3~4 档整洁脱敏区间上限与步长（门店类强制正整数步长）。
     * 返回 [axisMax, axisStep]。
     */
    static BigDecimal[] computeNiceAxis(BigDecimal maxAbs, boolean integerStep) {
        double rawMax = maxAbs.doubleValue();
        double safeMax = Math.max(rawMax, 1e-6);

        if (integerStep && rawMax <= 4.0) {
            BigDecimal max = BigDecimal.valueOf(Math.max(3L, (long) Math.ceil(rawMax)));
            return new BigDecimal[]{max, BigDecimal.ONE};
        }

        BigDecimal bestMax = null;
        BigDecimal bestStep = null;
        double bestScore = Double.MAX_VALUE;

        for (int div : new int[]{4, 3}) {
            double rough = (safeMax * 1.05) / div;
            int exp = (int) Math.floor(Math.log10(rough));
            BigDecimal mag = BigDecimal.ONE.scaleByPowerOfTen(exp);
            for (double m : NICE_MULTIPLIERS) {
                BigDecimal step = cleanDecimal(BigDecimal.valueOf(m).multiply(mag));
                if (step.signum() <= 0) continue;
                if (integerStep && (step.compareTo(BigDecimal.ONE) < 0 || step.scale() > 0)) continue;

                BigDecimal ticksDec = maxAbs.divide(step, 0, RoundingMode.CEILING);
                int ticks = ticksDec.intValue();
                if (ticks < 3) ticks = 3;
                if (ticks > 4) continue;

                BigDecimal candidateMax = cleanDecimal(step.multiply(BigDecimal.valueOf(ticks)));
                if (candidateMax.compareTo(maxAbs) < 0) continue;

                double fill = rawMax / candidateMax.doubleValue();
                // 优先使最高柱落于 88% 附近，兼顾更整洁的常用步长
                double preferClean = (m == 1 || m == 2 || m == 2.5 || m == 5 || m == 10) ? 0.0 : 0.035;
                double score = Math.abs(fill - 0.88) + preferClean;
                if (score < bestScore) {
                    bestScore = score;
                    bestMax = candidateMax;
                    bestStep = step;
                }
            }
        }

        if (bestMax == null) {
            BigDecimal step = integerStep
                    ? maxAbs.divide(BigDecimal.valueOf(3), 0, RoundingMode.CEILING).max(BigDecimal.ONE)
                    : cleanDecimal(maxAbs.divide(BigDecimal.valueOf(3), 4, RoundingMode.CEILING));
            bestStep = step;
            bestMax = cleanDecimal(step.multiply(BigDecimal.valueOf(3)));
        }
        return new BigDecimal[]{bestMax, bestStep};
    }

    private static BigDecimal cleanDecimal(BigDecimal value) {
        BigDecimal rounded = value.round(new MathContext(8, RoundingMode.HALF_UP));
        BigDecimal stripped = rounded.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            return stripped.setScale(0, RoundingMode.UNNECESSARY);
        }
        return stripped;
    }
}
