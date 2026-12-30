package com.rigour.shared.core.math;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 本地将 WGS84 采样转换为 GCJ-02，统一使用六位小数。范围框以外沿用原点。
 * 只转换坐标系，不推断地址、行政区、精度或到店状态。输入已是 GCJ-02 时不能重复转换。
 */
public final class GpsCoordinates {

    private GpsCoordinates() {}

    private static final double A = 6_378_245.0d;
    private static final double EE = 0.00669342162296594323d;

    public static Coordinates toGcj02(BigDecimal longitude, BigDecimal latitude) {
        if (longitude == null || latitude == null || longitude.abs().compareTo(BigDecimal.valueOf(180)) > 0
                || latitude.abs().compareTo(BigDecimal.valueOf(90)) > 0) {
            throw new IllegalArgumentException("经纬度无效");
        }
        double lng = longitude.doubleValue();
        double lat = latitude.doubleValue();
        if (outsideMainlandChina(lng, lat)) {
            return new Coordinates(scale(longitude), scale(latitude));
        }

        double deltaLat = transformLatitude(lng - 105.0d, lat - 35.0d);
        double deltaLng = transformLongitude(lng - 105.0d, lat - 35.0d);
        double radLat = lat / 180.0d * Math.PI;
        double magic = Math.sin(radLat);
        magic = 1.0d - EE * magic * magic;
        double sqrtMagic = Math.sqrt(magic);
        deltaLat = (deltaLat * 180.0d)
                / ((A * (1.0d - EE)) / (magic * sqrtMagic) * Math.PI);
        deltaLng = (deltaLng * 180.0d)
                / (A / sqrtMagic * Math.cos(radLat) * Math.PI);
        return new Coordinates(scale(BigDecimal.valueOf(lng + deltaLng)),
                scale(BigDecimal.valueOf(lat + deltaLat)));
    }

    private static boolean outsideMainlandChina(double longitude, double latitude) {
        return longitude < 72.004d || longitude > 137.8347d
                || latitude < 0.8293d || latitude > 55.8271d;
    }

    private static double transformLatitude(double x, double y) {
        double result = -100.0d + 2.0d * x + 3.0d * y + 0.2d * y * y
                + 0.1d * x * y + 0.2d * Math.sqrt(Math.abs(x));
        result += (20.0d * Math.sin(6.0d * x * Math.PI)
                + 20.0d * Math.sin(2.0d * x * Math.PI)) * 2.0d / 3.0d;
        result += (20.0d * Math.sin(y * Math.PI)
                + 40.0d * Math.sin(y / 3.0d * Math.PI)) * 2.0d / 3.0d;
        result += (160.0d * Math.sin(y / 12.0d * Math.PI)
                + 320.0d * Math.sin(y * Math.PI / 30.0d)) * 2.0d / 3.0d;
        return result;
    }

    private static double transformLongitude(double x, double y) {
        double result = 300.0d + x + 2.0d * y + 0.1d * x * x
                + 0.1d * x * y + 0.1d * Math.sqrt(Math.abs(x));
        result += (20.0d * Math.sin(6.0d * x * Math.PI)
                + 20.0d * Math.sin(2.0d * x * Math.PI)) * 2.0d / 3.0d;
        result += (20.0d * Math.sin(x * Math.PI)
                + 40.0d * Math.sin(x / 3.0d * Math.PI)) * 2.0d / 3.0d;
        result += (150.0d * Math.sin(x / 12.0d * Math.PI)
                + 300.0d * Math.sin(x / 30.0d * Math.PI)) * 2.0d / 3.0d;
        return result;
    }

    private static BigDecimal scale(BigDecimal value) {
        return value.setScale(6, RoundingMode.HALF_UP);
    }

    public record Coordinates(BigDecimal longitude, BigDecimal latitude) { }
}
