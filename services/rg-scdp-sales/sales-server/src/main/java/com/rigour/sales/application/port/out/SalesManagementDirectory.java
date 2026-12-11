package com.rigour.sales.application.port.out;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.tenant.iam.api.v1.model.SupplyAuthorizationView;
import com.rigour.hr.api.v1.model.HrEmployeeIdentityView;
import java.util.List;
import java.util.Map;
import java.util.Set;
/** IAM decides scope; HR resolves departments and display identity. No duplicate employee master. */
public interface SalesManagementDirectory {
    record Access(boolean all, Set<String> employeeCodes, Map<String, Boolean> departmentRoots) {
        public Access(boolean all, Set<String> employeeCodes) { this(all, employeeCodes, Map.of()); }
        public Access {
            employeeCodes = Set.copyOf(employeeCodes);
            departmentRoots = Map.copyOf(departmentRoots);
        }
        public Access intersect(Access other) {
            if (all) return other;
            if (other.all()) return this;
            var shared = new java.util.HashSet<>(employeeCodes);
            shared.retainAll(other.employeeCodes());
            return new Access(false, shared);
        }
        public boolean allows(String code) { return all || code != null && employeeCodes.contains(code); }
    }

    SupplyAuthorizationView authorization(CallerIdentity caller, String action);
    List<String> departmentMembers(CallerIdentity caller, List<String> departments, boolean descendants);
    List<HrEmployeeIdentityView> identities(CallerIdentity caller, List<String> codes);
}
