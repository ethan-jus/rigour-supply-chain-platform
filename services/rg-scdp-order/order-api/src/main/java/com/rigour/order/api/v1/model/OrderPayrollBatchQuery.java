package com.rigour.order.api.v1.model;

import java.time.LocalDate;
import java.util.List;

/** 按员工读取期间内的薪酬来源，历史订单仅用于读取工资快照引用的商品和城市。 */
public record OrderPayrollBatchQuery(
        List<String> employeeCodes, LocalDate from, LocalDate to, List<Long> historicalOrderIds) {}
