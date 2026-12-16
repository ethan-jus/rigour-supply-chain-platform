package com.rigour.analytics.infrastructure.persistence.mapper;

import com.rigour.analytics.infrastructure.persistence.scope.BiSourceDatasets;

import java.util.*;
import java.util.stream.Collectors;

/** 固定数据集白名单决定标识符；每个列值经 MyBatis 参数绑定，不接收外部 SQL。 */
public final class BiSourceSnapshotSql {
    private static BiSourceDatasets.Dataset dataset(Map<String, Object> parameters) {
        return BiSourceDatasets.ALL.stream()
                .filter(d -> d.code().equals(parameters.get("dataset")))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未知 BI 源数据集"));
    }

    // 上游按主键严格递增。按页清除缺失的键，最后一页同时覆盖尾部和空集。
    public static String removeMissing(Map<String, Object> parameters) {
        var d = dataset(parameters);
        String tenant = d.binaryTenant() ? "UUID_TO_BIN(#{tenant})" : "#{tenant}";
        String sql = "DELETE FROM " + d.table() + " WHERE tenant_id=" + tenant;
        if (parameters.get("previous") != null) sql += " AND id &gt; #{previous}";
        if (parameters.get("last") != null) sql += " AND id &lt;= #{last}";
        if (!((List<?>) parameters.get("rows")).isEmpty()) {
            sql += " AND id NOT IN <foreach collection='rows' item='row' open='(' separator=',' close=')'>"
                    + "#{row.id}</foreach>";
        }
        return "<script>" + sql + "</script>";
    }

    public static String insert(Map<String, Object> parameters) {
        var d = dataset(parameters);
        var rows = (List<?>) parameters.get("rows");
        if (rows == null || rows.isEmpty()) throw new IllegalArgumentException("源投影批次不能为空");
        String columns =
                d.columns().stream()
                        .map(BiSourceDatasets.Column::name)
                        .collect(Collectors.joining(","));
        String values =
                d.columns().stream()
                        .map(c -> "#{row." + c.name() + "}")
                        .collect(Collectors.joining(","));
        String updates = d.columns().stream()
                .map(BiSourceDatasets.Column::name)
                .filter(name -> !name.equals("tenant_id") && !name.equals("id"))
                .map(name -> name + "=VALUES(" + name + ")")
                .collect(Collectors.joining(","));
        return "<script>INSERT INTO "
                + d.table()
                + " ("
                + columns
                + ") VALUES "
                + "<foreach collection='rows' item='row' separator=','>("
                + values
                + ")</foreach> ON DUPLICATE KEY UPDATE " + updates + "</script>";
    }
}
