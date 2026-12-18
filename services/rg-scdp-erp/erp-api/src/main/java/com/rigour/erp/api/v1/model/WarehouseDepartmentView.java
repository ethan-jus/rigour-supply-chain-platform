package com.rigour.erp.api.v1.model;

public record WarehouseDepartmentView(Long id, String name, Long parentId) {
    public WarehouseDepartmentView(Long id, String name) { this(id, name, null); }
}
