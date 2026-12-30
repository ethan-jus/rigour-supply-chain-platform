package com.rigour.shared.core.math;

import static org.assertj.core.api.Assertions.*;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class GpsCoordinatesTest {
    @Test void preservesPreviousConversionAndSixDigitRounding() {
        var point = GpsCoordinates.toGcj02(new BigDecimal("116.397128"), new BigDecimal("39.916527"));
        assertThat(point.longitude()).isEqualTo(new BigDecimal("116.403372"));
        assertThat(point.latitude()).isEqualTo(new BigDecimal("39.917931"));
        var outside = GpsCoordinates.toGcj02(new BigDecimal("-122.4194005"), new BigDecimal("37.7749004"));
        assertThat(outside.longitude()).isEqualTo(new BigDecimal("-122.419401"));
        assertThat(outside.latitude()).isEqualTo(new BigDecimal("37.774900"));
    }

    @Test void rejectsMissingAndOutOfRangePointsBeforeRounding() {
        assertThatThrownBy(() -> GpsCoordinates.toGcj02(null, BigDecimal.ONE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GpsCoordinates.toGcj02(new BigDecimal("180.00000001"), BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GpsCoordinates.toGcj02(BigDecimal.ZERO, new BigDecimal("-90.00000001")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
