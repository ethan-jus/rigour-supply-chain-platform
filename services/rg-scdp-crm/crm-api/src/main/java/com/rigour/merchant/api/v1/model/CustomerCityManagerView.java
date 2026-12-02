package com.rigour.merchant.api.v1.model;

/** 门店经营城市对应的在职部门负责人，专用于来源未设置业务员时的默认归属。 */
public record CustomerCityManagerView(String tenantId, long customerId, String employeeCode,
        String employeeName, Long departmentId, String cityName, String reason) {}
