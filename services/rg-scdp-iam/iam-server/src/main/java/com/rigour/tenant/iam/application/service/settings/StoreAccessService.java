package com.rigour.tenant.iam.application.service.settings;

import com.rigour.shared.context.*;
import com.rigour.tenant.iam.application.model.settings.StoreAccessSnapshot;
import com.rigour.tenant.iam.application.port.out.*;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class StoreAccessService {
    private final AppAuthorizationService authorization;
    private final AppEmployeeClient employees;
    private final StoreTerritoryStore territories;
    private final AppReferenceClient references;
    public StoreAccessService(AppAuthorizationService authorization, AppEmployeeClient employees, StoreTerritoryStore territories, AppReferenceClient references) {
        this.authorization = authorization; this.employees = employees; this.territories = territories; this.references = references;
    }

    public StoreAccessSnapshot access(CallerIdentity caller, String action) {
        if (action == null || (action.startsWith("crm:store:source") && !"crm:store:source-read".equals(action))
                || (!Set.of("crm:person:read","crm:wecom-customer:read","crm:wecom-customer:transfer","crm:wecom-customer:broadcast","crm:wecom-customer:group","crm:store:source-read").contains(action) && !action.matches("crm:match:(read|person-confirm|case-read|case-decide|batch-preview|batch-decide|case-export|correct-preview|correct|correct-replay)") && !action.matches("crm:(store|pool|lead|coverage):[a-z-]+")))
            throw new AuthorizationDeniedException("store-action");
        var decision=authorization.authorization(caller,action);
        if (decision==null || !action.equals(decision.action()) || !decision.permissions().contains(action)) throw new AuthorizationDeniedException("store-action");
        var result=project(decision,action);
        if ("crm:store:source-read".equals(action) && result.grants().isEmpty())
            throw new AuthorizationDeniedException(action);
        return result;
    }

    public record SeatQuery(UUID tenant,String employee,String owner,String version,List<String> area,boolean mine){}
    public String reviewSeat(SeatQuery q){
        var actions=List.of("crm:match:case-read","crm:match:case-decide","crm:match:person-confirm",
                "crm:store:wecom-identity","crm:store:wecom-status",
                q.mine()?"crm:pool:private-read":"crm:store:library-read",q.mine()?"crm:store:visit-write":"crm:store:manage");
        if(q.mine() && !q.employee().equals(q.owner()))return "";
        var facts=authorization.reviewSeat(q.tenant(),q.employee(),actions);
        if(facts.size()!=actions.size())return "";
        var owner=employees.employee(q.tenant(),q.owner());
        if(owner==null || !owner.usable())return "";
        String id=null;
        for(int i=0;i<actions.size();i++){
            var fact=facts.get(i);
            if(!fact.functionAllowed() || !"ACTIVE".equals(fact.mode()) || !q.employee().equals(fact.employeeCode())
                    || !actions.get(i).equals(fact.action()) || !q.tenant().equals(fact.tenantId()))return "";
            var scope=project(fact,fact.action());
            if(scope.employeeId()==null || id!=null && !id.equals(scope.employeeId()))return "";
            id=scope.employeeId();
            boolean self=id.equals(Long.toString(owner.id()));
            if(scope.personalLimitEnabled() && scope.personalAreas().stream().noneMatch(a->
                    a.version().equals(q.version()) && q.area().contains(a.code())))return "";
            if(scope.grants().stream().noneMatch(g->(g.national() || g.areas().stream().anyMatch(a->
                    a.version().equals(q.version()) && q.area().contains(a.code()))) && switch(g.ownerScope()){
                case "SELF" -> self;
                case "ALL" -> self || g.national();
                case "DEPARTMENT" -> g.departmentIds().contains(String.valueOf(owner.departmentId()))
                        || g.descendants() && owner.departmentAncestorIds().stream().anyMatch(d->g.departmentIds().contains(d.toString()));
                default -> false;
            }))return "";
        }
        return id;
    }

    private StoreAccessSnapshot project(com.rigour.tenant.iam.application.model.settings.AppAuthorizationSnapshot p,String action){
        if (!p.functionAllowed() || !"ACTIVE".equals(p.mode())) throw new AuthorizationDeniedException(action);
        var employee = p.employeeCode() == null ? null : employees.employee(p.tenantId(), p.employeeCode());
        String tenant = p.tenantId().toString();
        List<StoreAccessSnapshot.Grant> grants = new ArrayList<>();
        List<AppReferenceClient.Reference> departmentCatalog = null;
        for (var c : p.clauses()) {
            if (!"CUSTOMER".equals(c.objectType())) continue;
            boolean national = "ALL".equals(c.scopeMode()) && "ALL".equals(c.departments().mode());
            List<String> departmentIds = "SPECIFIED".equals(c.departments().mode()) ? c.departments().references() : List.of();
            if ("SELF".equals(c.scopeMode())) {
                if (employee == null || !employee.usable() || employee.departmentId() == null) continue;
                departmentIds = List.of(employee.departmentId().toString());
            }
            if (!Set.of("ALL", "SELF", "DEPARTMENT").contains(c.scopeMode())) continue;
            List<String> areaDepartments = departmentIds;
            if (!national && c.includeDescendants() && !"SELF".equals(c.scopeMode()) && !departmentIds.isEmpty()) {
                if (departmentCatalog == null) departmentCatalog = references.references(p.tenantId(), "DEPARTMENT");
                areaDepartments = AppReferenceClient.activeDepartmentsUnder(departmentIds, departmentCatalog);
            }
            var areas = national ? List.<StoreAccessSnapshot.Area>of() : territories.departments(tenant, areaDepartments);
            // Review records store their submission department, including after an employee transfers.
            boolean review = "crm:lead:review".equals(action) && "DEPARTMENT".equals(c.scopeMode());
            grants.add(new StoreAccessSnapshot.Grant(c.scopeMode(), review ? areaDepartments : departmentIds,
                    !review && c.includeDescendants(), national, areas));
        }
        var ceiling = territories.personal(tenant, p.userId().toString());
        return new StoreAccessSnapshot(tenant, p.userId().toString(), action, p.applicationVersion(),
                employee != null && employee.usable() ? Long.toString(employee.id()) : null,
                p.employeeCode(), employee == null ? null : employee.employeeName(),
                employee == null || employee.departmentId() == null ? null : employee.departmentId().toString(),
                p.permissions(), grants, ceiling.enabled(), ceiling.areas());
    }
}
