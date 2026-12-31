package com.rigour.order.application.service.sales;

import com.rigour.order.application.port.out.HrEmployeeDisplayClient;
import com.rigour.shared.context.AuthorizationContext;
import java.util.*;
import org.springframework.stereotype.Component;
import org.springframework.web.context.annotation.RequestScope;

/** 每次网页请求或后台导出独享一棵组织树，所有分页和权限条件复用。 */
@Component
public class RegisterDepartments {
    private final HrEmployeeDisplayClient hr;
    private final Tree requestTree;

    public RegisterDepartments(HrEmployeeDisplayClient hr, Tree requestTree) {
        this.hr = hr;
        this.requestTree = requestTree;
    }

    public List<String> expand(List<String> roots) {
        if (roots.isEmpty()) return List.of();
        var snapshot = RegisterPage.snapshot();
        // 导出线程没有 HTTP 请求，不能调用请求作用域的代理。
        var tree = snapshot == null ? requestTree : snapshot.departments;
        return tree.expand(hr, roots);
    }

    @Component
    @RequestScope
    public static class Tree {
        private Map<String, List<String>> children;

        public List<String> expand(HrEmployeeDisplayClient hr, List<String> roots) {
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
}
