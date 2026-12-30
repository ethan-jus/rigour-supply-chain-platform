package com.rigour.merchant.api.v1.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** 仅用于展示已获权的门店参照物，不作为签到或拜访证据。 */
public final class PunchStoreReferences {
    private PunchStoreReferences() {}
    public static final int MAX_BATCH = 32;
    public static final int RADIUS_METERS = 50;
    public static final String PATH = "/internal/v1/crm/punch-store-references";

    public record Point(UUID punchId, BigDecimal longitude, BigDecimal latitude, BigDecimal accuracyMeters,
                        Instant receivedAt) {
        public boolean eligible() {
            return punchId != null && receivedAt != null && longitude != null && latitude != null
                    && longitude.abs().compareTo(BigDecimal.valueOf(180)) <= 0
                    && latitude.abs().compareTo(BigDecimal.valueOf(90)) <= 0
                    && (longitude.signum() != 0 || latitude.signum() != 0)
                    && accuracyMeters != null && accuracyMeters.signum() > 0
                    && accuracyMeters.compareTo(BigDecimal.valueOf(RADIUS_METERS)) <= 0;
        }
    }
    public record Match(UUID punchId, String storeName, String storeAddress, int distanceMeters) {}
}
