package com.rigour.sales.temporarycheckin;

import com.rigour.shared.core.math.GpsCoordinates;
import java.math.BigDecimal;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "rigour.sales.temporary-checkin", name = "enabled", havingValue = "true")
class Wgs84Gcj02Converter {

    Coordinates convert(BigDecimal longitude, BigDecimal latitude) {
        var point = GpsCoordinates.toGcj02(longitude, latitude);
        return new Coordinates(point.longitude(), point.latitude());
    }

    record Coordinates(BigDecimal longitude, BigDecimal latitude) { }
}
