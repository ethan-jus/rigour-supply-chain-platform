package com.rigour.sales.application.port.out;

import java.util.UUID;

public interface PunchDeviceRegistry {
    void confirm(UUID tenant, UUID profile, UUID punchId, UUID actor, String reason, String previousNumber);
}
