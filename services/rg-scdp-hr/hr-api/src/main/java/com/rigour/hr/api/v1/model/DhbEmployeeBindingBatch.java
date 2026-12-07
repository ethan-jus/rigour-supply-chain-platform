package com.rigour.hr.api.v1.model;

import java.util.List;
import java.util.UUID;

/** 完整来源目录只用于核对账号身份，不创建或修改 HR 员工主档。 */
public record DhbEmployeeBindingBatch(UUID connectorId, List<Identity> staff) {
    public record Identity(String sourceId, String accountName, String name, String mobile,
                           String department, String payloadJson) {}
    public record Outcome(String sourceId, String employeeCode, String status, String reason) {}
}
