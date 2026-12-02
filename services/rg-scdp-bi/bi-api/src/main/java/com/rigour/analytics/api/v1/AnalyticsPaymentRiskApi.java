package com.rigour.analytics.api.v1;

import com.rigour.analytics.api.v1.model.PaymentRiskView;
import com.rigour.shared.core.api.ApiResponse;
import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

public interface AnalyticsPaymentRiskApi {
    @GetMapping("/api/v1/analytics/supply/dashboard/payment-risk/collections")
    ApiResponse<List<com.rigour.analytics.api.v1.model.CollectionOrder>> collections(
            @RequestParam java.time.LocalDate recognizedOn, @RequestParam java.time.LocalDate through,
            @RequestParam java.time.LocalDate orderFrom, @RequestParam java.time.LocalDate orderTo,
            @RequestParam(required = false) String regionCode, @RequestParam(required = false) String ownerStaffCode,
            @RequestParam(required = false) java.time.LocalDate receiptFrom);

    @GetMapping("/api/v1/analytics/supply/dashboard/payment-risk")
    ApiResponse<PaymentRiskView> paymentRisk(
            @RequestParam Instant from, @RequestParam Instant to,
            @RequestParam(required = false) String regionCode,
            @RequestParam(required = false) String ownerStaffCode,
            @RequestParam(required = false) List<Long> productCategoryIds,
            @RequestParam(required = false) String riskLevel);
}
