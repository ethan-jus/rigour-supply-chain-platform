package com.rigour.analytics.api.controller;

import com.rigour.analytics.api.v1.AnalyticsPaymentRiskApi;
import com.rigour.analytics.api.v1.model.PaymentRiskView;
import com.rigour.analytics.application.service.PaymentRiskService;
import com.rigour.shared.core.api.ApiResponse;
import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class AnalyticsPaymentRiskController implements AnalyticsPaymentRiskApi {
    private final PaymentRiskService service;

    private final com.rigour.analytics.application.service.CollectionResultsService collections;

    public AnalyticsPaymentRiskController(PaymentRiskService service,
            com.rigour.analytics.application.service.CollectionResultsService collections) {
        this.service = service;
        this.collections = collections;
    }

    @Override
    public ApiResponse<List<com.rigour.analytics.api.v1.model.CollectionOrder>> collections(
            java.time.LocalDate recognizedOn, java.time.LocalDate through, java.time.LocalDate orderFrom,
            java.time.LocalDate orderTo, String regionCode, String ownerStaffCode, java.time.LocalDate receiptFrom) {
        return ApiResponse.success(collections.query(recognizedOn, through, orderFrom, orderTo, regionCode, ownerStaffCode, receiptFrom));
    }

    @Override
    public ApiResponse<PaymentRiskView> paymentRisk(Instant from, Instant to, String regionCode,
            String ownerStaffCode, List<Long> productCategoryIds, String riskLevel) {
        return ApiResponse.success(service.query(from, to, regionCode, ownerStaffCode, productCategoryIds, riskLevel));
    }
}
