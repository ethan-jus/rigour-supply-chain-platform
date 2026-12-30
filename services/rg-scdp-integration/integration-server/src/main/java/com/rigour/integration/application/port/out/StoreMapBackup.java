package com.rigour.integration.application.port.out;

import com.rigour.merchant.api.v1.model.StoreModels.IntakeLocation;
import com.rigour.merchant.api.v1.model.StoreModels.Poi;
import java.math.BigDecimal;
import java.util.List;

/** 销售主动查店时的备选地图。天地图候选独立建档，不能充当高德身份或员工定位证明。 */
public interface StoreMapBackup {
    boolean enabled();
    List<Poi> search(String keyword, String areaCode, BigDecimal longitude, BigDecimal latitude, Integer radius);
    IntakeLocation reverse(BigDecimal longitude, BigDecimal latitude, String system);

    /** 失败原因只允许内部枚举，不传递外部报文或带密钥的请求地址。 */
    enum Failure { LIMIT, ACCESS, INVALID_RESPONSE, CONNECTION, UNAVAILABLE }
    final class Unavailable extends RuntimeException {
        public final Failure failure;
        public Unavailable(Failure failure) {
            super(failure.name());
            this.failure = failure;
        }
    }
}
