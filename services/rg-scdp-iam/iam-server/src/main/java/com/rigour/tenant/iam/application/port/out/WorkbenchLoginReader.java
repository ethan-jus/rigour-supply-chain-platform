package com.rigour.tenant.iam.application.port.out;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public interface WorkbenchLoginReader {
    record Login(Instant occurredAt, String deviceNumber) {}

    List<Login> read(UUID tenant, String employeeCode, LocalDate date);
}
