package com.rigour.order.application.service.sales;

import com.rigour.order.application.port.out.HrEmployeeDisplayClient;
import com.rigour.shared.context.AuthorizationContext;
import java.util.*;
import org.springframework.stereotype.Component;
import org.springframework.web.context.annotation.RequestScope;

/** 回款和历史任职只存部门 ID。同一请求所有分页、合计共用一次组织树，禁止跨用户缓存。 */
@Component
@RequestScope
public class RegisterDepartments {
    private final HrEmployeeDisplayClient hr;
    private Map<String, List<String>> children;

    public RegisterDepartments(HrEmployeeDisplayClient hr) { this.hr = hr; }

    public List<String> expand(List<String> roots) {
        if (roots.isEmpty()) return List.of();
        if (children == null) {
            var caller = PaymentFilterService.serviceCaller(AuthorizationContext.requireCurrent(), "hr:employee:read");
            var index = new HashMap<String, List<String>>();
            for (var row : hr.departments(caller)) {
                if (row.parentId() != null && "ACTIVE".equals(row.status()))
                    index.computeIfAbsent(row.parentId().toString(), k -> new ArrayList<>()).add(row.id().toString());
            }
            children = index;
        }
        var ids = new LinkedHashSet<String>();
        var queue = new ArrayDeque<>(roots);
        while (!queue.isEmpty()) {
            var id = queue.removeFirst();
            if (ids.add(id)) queue.addAll(children.getOrDefault(id, List.of()));
        }
        return List.copyOf(ids);
    }
}
