package com.rigour.order.api.v1.model;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 城市薪酬按订单台账的业绩所属月份核算，每张已结清订单返回一次。
 *
 * @param sourceId 整单唯一来源，格式为 FULL:订单ID
 * @param orderNo 订单号
 * @param cityCode 订单归属城市编码，优先使用冻结快照
 * @param date 整单首次结清的上海业务日期
 * @param amount 调减后的整单应收金额（元），多人回款时仍取整单金额
 * @param qualityStatus 订单核算状态，只有 COMPLETE 可直接核算
 */
public record OrderCityCollectionSourceView(
        String sourceId,
        String orderNo,
        String cityCode,
        LocalDate date,
        BigDecimal amount,
        String qualityStatus) {}
