package com.rigour.analytics.application.port.out;

import java.util.UUID;

public interface RegionalOrganization {
    void refreshOrganization(UUID tenant);
}
