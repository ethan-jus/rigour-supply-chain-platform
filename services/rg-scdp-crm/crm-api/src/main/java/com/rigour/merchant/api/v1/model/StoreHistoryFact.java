package com.rigour.merchant.api.v1.model;

import java.time.Instant;

/** Sales-owned detail for a CRM-authorized store visit. */
public record StoreHistoryFact(String visitId, String captureRef, String employeeId, String employeeName,
        Instant arrived, Instant submitted, String result, String captureStatus, Long storeVisits, Long employeeVisits) {}
