package com.rigour.hr.application.service;

import com.rigour.hr.api.v1.model.PayrollPerformanceExportView.Category;
import com.rigour.hr.api.v1.model.PayrollPerformanceExportView.CityPerformance;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.math.BigDecimal.ZERO;

/** Export attribution uses order evidence while retaining the original employee totals. */
final class PayrollPerformanceCityBreakdown {
    private static final List<String> CATEGORY_CODES = List.of("NOODLES", "ACCESSORIES", "CLOTH", "OTHER");
    private final Map<String, String> orderCities = new HashMap<>();
    private final Set<String> unverifiedOrders = new HashSet<>();
    private final Map<String, Map<String, Amounts>> cities = new LinkedHashMap<>();
    private final Map<String, Amounts> totals = new HashMap<>();

    void observe(String orderId, String cityCode, String qualityStatus) {
        if (orderId == null) return;
        if (!"COMPLETE".equals(qualityStatus)) {
            unverifiedOrders.add(orderId);
        } else if (cityCode != null && !cityCode.isBlank()) {
            var prior = orderCities.putIfAbsent(orderId, cityCode);
            if (prior != null && !prior.equals(cityCode)) unverifiedOrders.add(orderId);
        }
    }

    String city(String orderId, String archivedOrderCity) {
        if (orderId == null || unverifiedOrders.contains(orderId)) return null;
        return orderCities.getOrDefault(orderId,
                archivedOrderCity == null || archivedOrderCity.isBlank() ? null : archivedOrderCity);
    }

    void add(String city, String category, BigDecimal sales, BigDecimal collections, BigDecimal commission) {
        if (sales.signum() == 0 && collections.signum() == 0 && commission.signum() == 0) return;
        var amounts = cities.computeIfAbsent(city, ignored -> new HashMap<>())
                .computeIfAbsent(category, ignored -> new Amounts());
        amounts.sales = amounts.sales.add(sales);
        amounts.collections = amounts.collections.add(collections);
        amounts.commission = amounts.commission.add(commission);
        var total = totals.computeIfAbsent(city, ignored -> new Amounts());
        total.commission = total.commission.add(commission);
    }

    void addOrderTotals(String city, BigDecimal sales, BigDecimal collections) {
        if (sales.signum() == 0 && collections.signum() == 0) return;
        cities.computeIfAbsent(city, ignored -> new HashMap<>());
        var total = totals.computeIfAbsent(city, ignored -> new Amounts());
        total.sales = total.sales.add(sales);
        total.collections = total.collections.add(collections);
    }

    List<CityPerformance> finish(BigDecimal collections, BigDecimal commission, Map<String, String> names) {
        // Some historical snapshots retained only a total or a manual adjustment.
        var unmatchedCollections = collections == null ? ZERO : collections.subtract(totals.values().stream()
                .map(a -> a.collections).reduce(ZERO, BigDecimal::add));
        var unmatchedCommission = commission == null ? ZERO : commission.subtract(totals.values().stream()
                .map(a -> a.commission).reduce(ZERO, BigDecimal::add));
        add(null, "OTHER", ZERO, unmatchedCollections, unmatchedCommission);
        addOrderTotals(null, ZERO, unmatchedCollections);
        if (cities.isEmpty() && (collections == null || commission == null)) cities.put(null, Map.of());
        var summary = new ArrayList<CityPerformance>();
        // Round cumulative amounts so the split reconciles even when source orders carry sub-cent values.
        var cumulative = new Amounts();
        for (var entry : cities.entrySet()) {
            var categories = CATEGORY_CODES.stream().map(code -> {
                var amounts = entry.getValue().getOrDefault(code, new Amounts());
                return new Category(code, HrPayrollPerformanceExportService.categoryName(code),
                        money(amounts.sales), collections == null ? null : money(amounts.collections),
                        commission == null ? null : money(amounts.commission));
            }).toList();
            var code = entry.getKey();
            var amounts = totals.getOrDefault(code, new Amounts());
            var salesAmount = roundedIncrement(cumulative.sales, amounts.sales);
            var collectionAmount = roundedIncrement(cumulative.collections, amounts.collections);
            var commissionAmount = roundedIncrement(cumulative.commission, amounts.commission);
            cumulative.sales = cumulative.sales.add(amounts.sales);
            cumulative.collections = cumulative.collections.add(amounts.collections);
            cumulative.commission = cumulative.commission.add(amounts.commission);
            summary.add(new CityPerformance(code, code == null ? null : names.get(code), categories,
                    salesAmount, collections == null ? null : collectionAmount,
                    commission == null ? null : commissionAmount));
        }
        return List.copyOf(summary);
    }

    private static BigDecimal roundedIncrement(BigDecimal prior, BigDecimal amount) {
        return money(prior.add(amount)).subtract(money(prior));
    }

    private static BigDecimal money(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP);
    }

    private static final class Amounts {
        BigDecimal sales = ZERO;
        BigDecimal collections = ZERO;
        BigDecimal commission = ZERO;
    }
}
