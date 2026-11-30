package com.rigour.hr.application.service;

import com.rigour.hr.api.v1.model.PayrollPerformanceExportView.Category;
import com.rigour.hr.api.v1.model.PayrollPerformanceExportView.CityPerformance;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.math.BigDecimal.ZERO;
import static com.rigour.hr.application.service.HrPayrollPerformanceExportService.money;

/** Export attribution uses order evidence while retaining the original employee totals. */
final class PayrollPerformanceCityBreakdown {
    private static final List<String> CATEGORY_CODES = List.of("NOODLES", "ACCESSORIES", "CLOTH", "OTHER");
    private final Map<String, String> orderCities = new HashMap<>();
    private final Set<String> unverifiedOrders = new HashSet<>();
    private final Map<String, Map<String, Amounts>> cities = new LinkedHashMap<>();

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
        include(city);
        var amounts = cities.get(city).computeIfAbsent(category, ignored -> new Amounts());
        amounts.sales = amounts.sales.add(sales);
        amounts.collections = amounts.collections.add(collections);
        amounts.commission = amounts.commission.add(commission);
    }

    void include(String city) {
        cities.computeIfAbsent(city, ignored -> new HashMap<>());
    }

    List<CityPerformance> finish(BigDecimal collections, BigDecimal commission, Map<String, String> names) {
        // Some historical snapshots retained only a total or a manual adjustment.
        var amounts = cities.values().stream().flatMap(categories -> categories.values().stream()).toList();
        var unmatchedCollections = collections == null ? ZERO : money(collections).subtract(amounts.stream()
                .map(a -> a.collections).reduce(ZERO, BigDecimal::add));
        var unmatchedCommission = commission == null ? ZERO : money(commission).subtract(amounts.stream()
                .map(a -> a.commission).reduce(ZERO, BigDecimal::add));
        add(null, "OTHER", ZERO, unmatchedCollections, unmatchedCommission);
        if (cities.isEmpty() && (collections == null || commission == null)) cities.put(null, Map.of());
        return cities.entrySet().stream().map(entry -> {
            var categories = CATEGORY_CODES.stream().map(code -> {
                var category = entry.getValue().getOrDefault(code, new Amounts());
                return new Category(code, HrPayrollPerformanceExportService.categoryName(code),
                        money(category.sales), collections == null ? null : money(category.collections),
                        commission == null ? null : money(category.commission));
            }).toList();
            var code = entry.getKey();
            return new CityPerformance(code, code == null ? null : names.get(code), categories,
                    categories.stream().map(Category::salesAmount).reduce(ZERO, BigDecimal::add),
                    collections == null ? null : categories.stream().map(Category::collectionAmount).reduce(ZERO, BigDecimal::add),
                    commission == null ? null : categories.stream().map(Category::commission).reduce(ZERO, BigDecimal::add));
        }).toList();
    }

    private static final class Amounts {
        BigDecimal sales = ZERO;
        BigDecimal collections = ZERO;
        BigDecimal commission = ZERO;
    }
}
