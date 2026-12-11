package com.rigour.tenant.iam.application.port.out;

import java.util.List;
import java.util.UUID;

public interface AppReferenceClient {
    record Reference(String key, String name, String parentKey, String status, long revision) {}

    List<Reference> references(UUID tenant, String dimension);

    static List<String> activeDepartmentsUnder(List<String> roots, List<Reference> catalog) {
        var result = new java.util.LinkedHashSet<>(roots);
        boolean changed;
        do {
            changed = false;
            for (var department : catalog) {
                if ("ACTIVE".equals(department.status()) && result.contains(department.parentKey()))
                    changed |= result.add(department.key());
            }
        } while (changed);
        return List.copyOf(result);
    }
}
