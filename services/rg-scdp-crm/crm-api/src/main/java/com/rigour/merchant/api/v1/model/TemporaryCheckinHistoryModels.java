package com.rigour.merchant.api.v1.model;

import java.time.Instant;
import java.util.List;

public final class TemporaryCheckinHistoryModels {
    private TemporaryCheckinHistoryModels() {}
    public record Attachment(String id, String type) {}
    public record Entry(String id, String salespersonId, String salespersonName, String employeeCode,
                        Instant submittedAt, Instant locatedAt, String result, List<Attachment> attachments) {}
    public record MediaSource(String employeeCode, String type, String objectKey) {}
}
