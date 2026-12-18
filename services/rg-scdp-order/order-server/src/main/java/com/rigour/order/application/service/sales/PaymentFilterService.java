package com.rigour.order.application.service.sales;

import com.rigour.order.api.v1.PaymentFilterApi.*;
import com.rigour.order.application.port.out.*;
import com.rigour.shared.context.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class PaymentFilterService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PaymentFilterService.class);
    private final PaymentFilterStore store;
    private final CrmCustomerAreaDisplayClient crm;
    private final HrEmployeeDisplayClient hr;
    private final PaymentFilterCatalogClient catalog;
    public PaymentFilterService(PaymentFilterStore store, CrmCustomerAreaDisplayClient crm,
                                HrEmployeeDisplayClient hr, PaymentFilterCatalogClient catalog) {
        this.store = store; this.crm = crm; this.hr = hr; this.catalog = catalog;
    }
    public Options options(RegisterPage page) {
        var actor = AuthorizationContext.requireCurrent();
        if (actor.tenantId() == null) throw new AuthorizationDeniedException("tenant-caller");
        AuthorizationContext.requirePermission(page.permission());
        var visible = store.visible(actor.tenantId().toString(), page);
        var names = new HashMap<String,String>();
        if (!visible.areas().isEmpty())
            crm.resolve(serviceCaller(actor, "crm:customer:read"), visible.areas())
                    .forEach(a -> names.put(a.areaCode(),a.areaName()));
        var areas = visible.areas().stream().sorted().map(code -> new Choice(code,names.getOrDefault(code,code))).toList();
        var departments = new ArrayList<Department>();
        var included = new LinkedHashSet<>(visible.departments().keySet());
        if (!included.isEmpty()) {
            var directory = new HashMap<Long,HrEmployeeDisplayClient.DepartmentDisplay>();
            hr.departments(serviceCaller(actor,"hr:employee:read")).forEach(d -> directory.put(d.id(),d));
            // 只补可见部门彼此之间的层级，不展示无关组织分支。
            for (var id:visible.departments().keySet()) {
                var intermediate=new LinkedHashSet<Long>();
                var row=directory.get(id);
                while (row!=null && row.parentId()!=null && intermediate.add(row.parentId())) {
                    if (included.contains(row.parentId())) {
                        included.addAll(intermediate);
                        break;
                    }
                    row=directory.get(row.parentId());
                }
            }
            for (var id:included) {
                var row=directory.get(id);
                departments.add(new Department(id,row==null?null:row.parentId(),
                        row==null?Objects.toString(visible.departments().get(id),id.toString()):row.name(),0));
            }
        }
        var labels = historicalLabels(actor, visible);
        var employees = enrich(visible.employees(), labels);
        var collectors = enrich(visible.paymentEmployees(), labels);
        if (visible.products().isEmpty())
            return new Options(areas,departments,employees,visible.creators(),List.of(),List.of(),collectors);
        var ids = visible.products().stream().map(Product::id).toList();
        var metadata=catalog.catalog(serviceCaller(actor,"erp:product:read"),ids);
        var managed = new HashMap<String,Product>();
        metadata.products().forEach(p -> managed.put(p.id(),p));
        var products = visible.products().stream().map(p -> {
            var m=managed.get(p.id());
            return m==null?p:new Product(p.id(),p.productCode(),p.productName(),m.categoryId(),p.variants(),
                    m.mainImageUrl(),m.unitCode(),m.middleUnitCode(),m.baseToMiddleRate(),
                    m.bigUnitCode(),m.baseToBigRate(),m.statisticsUnitLevel());
        }).toList();
        Set<String> categoryIds=new HashSet<>();
        var parents=new HashMap<String,String>();
        metadata.categories().forEach(c -> parents.put(c.id(),c.parentId()));
        for (var product:products)
            for (String id=product.categoryId();id!=null && categoryIds.add(id);id=parents.get(id)) {}
        return new Options(areas,departments,employees,visible.creators(),
                metadata.categories().stream().filter(c -> categoryIds.contains(c.id())).toList(),products,collectors);
    }
    private Map<String,HrEmployeeDisplayClient.EmployeeLabel> historicalLabels(
            CallerIdentity actor, PaymentFilterStore.Visible visible) {
        var codes = new LinkedHashSet<String>();
        visible.employees().forEach(p -> codes.add(p.employeeCode()));
        visible.paymentEmployees().forEach(p -> codes.add(p.employeeCode()));
        if (codes.isEmpty()) return Map.of();
        var labels = new HashMap<String,HrEmployeeDisplayClient.EmployeeLabel>();
        try {
            for (var label : hr.historicalLabels(serviceCaller(actor, "hr:employee:identity-read"), codes))
                labels.put(label.employeeCode(), label);
        } catch (IllegalStateException unavailable) {
            log.warn("员工状态查询暂不可用，筛选沿用授权单据快照 ({})", unavailable.getClass().getSimpleName());
        }
        return labels;
    }

    private static List<Person> enrich(List<Person> people, Map<String,HrEmployeeDisplayClient.EmployeeLabel> labels) {
        return people.stream().map(person -> {
            var label = labels.get(person.employeeCode());
            if (label == null) return person;
            var name = label.employeeName();
            if (name == null || name.isBlank()) name = person.employeeName();
            var aliases = new LinkedHashSet<>(person.historicalNames());
            aliases.add(person.employeeName());
            aliases.remove(person.employeeCode());
            aliases.remove(name);
            return new Person(person.employeeCode(), name, person.regionCode(),
                    label.employmentStatus(), List.copyOf(aliases));
        }).toList();
    }

    static CallerIdentity serviceCaller(CallerIdentity actor, String permission) {
        return new CallerIdentity("SERVICE", UUID.nameUUIDFromBytes(
                "service:rigour-order-center-service".getBytes(StandardCharsets.UTF_8)), actor.tenantId(),
                null, null, UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of(permission));
    }
}
