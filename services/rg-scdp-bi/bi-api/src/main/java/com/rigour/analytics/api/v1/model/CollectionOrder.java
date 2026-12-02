package com.rigour.analytics.api.v1.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

public record CollectionOrder(String orderId, String orderNo, String customerName, LocalDate orderDay,
        String ownerName, String regionName, String riskLevel, BigDecimal openingAmount, BigDecimal netAmount,
        Instant lastReceiptEnteredAt, int activityCount) {}
