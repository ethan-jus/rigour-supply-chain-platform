package com.rigour.integration.application.port.out;

/** 高德附近门店上游失败；不携带第三方回执详情。 */
public final class AmapPoiException extends RuntimeException {
    private final String reason;
    // 仅供集成层记录固定格式的错误码，禁止保存上游回执、URL、Key 或查询参数。
    private final String providerCode;

    public AmapPoiException(String message) {
        this("AMAP_UNAVAILABLE",message);
    }

    public AmapPoiException(String reason,String message) {
        this(reason, message, null);
    }

    public AmapPoiException(String reason, String message, String code) {
        super(message);
        this.reason = reason;
        this.providerCode = code != null && code.matches("[0-9]{5}") ? code : null;
    }

    public String reason(){return reason;}
    public String providerCode(){return providerCode;}
}
