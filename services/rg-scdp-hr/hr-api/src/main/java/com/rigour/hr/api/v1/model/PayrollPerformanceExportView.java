package com.rigour.hr.api.v1.model;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** 销售额归原销售，个人回款归整单结清时最后一位有效回款人，均按业绩所属月份汇总。已锁定工资的回款和提成沿用快照。 */
public record PayrollPerformanceExportView(
        String payrollId, int payrollRevision, String month, String employeeCode, String employeeName, String cityName,
        List<Category> categories, List<ClothSales> clothSales,
        BigDecimal salesAmount, BigDecimal collectionAmount, BigDecimal refundAmount,
        BigDecimal collectionTarget, BigDecimal salesTarget, BigDecimal commission,
        List<String> issues,
        String cityCode, String role, LocalDate entryDate, LocalDate leaveDate,
        Summary summary, List<Metric> metrics, String collectionTargetBasis,
        List<CityPerformance> cityBreakdown, List<CommissionCity> commissionCities) {
    public record Category(String code, String name, BigDecimal salesAmount,
                           BigDecimal collectionAmount, BigDecimal commission) {}
    public record CityPerformance(String cityCode, String cityName, List<Category> categories,
                                  BigDecimal salesAmount, BigDecimal collectionAmount, BigDecimal commission) {}
    public record CommissionCity(String sourceLineId, String cityCode, String cityName) {}
    /** 销售金额与回款对应的数量按业绩所属月份统计，数量保留订单原单位，不跨单位相加。 */
    public record ClothSales(String code, String name, BigDecimal salesAmount, List<UnitQuantity> quantities) {}
    public record UnitQuantity(String unitCode, BigDecimal quantity) {}
    public record Summary(BigDecimal expectedDays, BigDecimal actualDays,
                          Integer expectedCheckins, Integer actualCheckins,
                          Integer expectedVisits, Integer actualVisits, BigDecimal processDeduction,
                          BigDecimal collectionDeduction) {}
    public record Metric(String code, String name, BigDecimal actual, BigDecimal target,
                         BigDecimal weight, String evidence) {}
}
