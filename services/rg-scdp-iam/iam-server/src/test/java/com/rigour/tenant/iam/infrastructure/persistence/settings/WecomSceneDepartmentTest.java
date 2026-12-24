package com.rigour.tenant.iam.infrastructure.persistence.settings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import com.rigour.tenant.iam.application.port.out.AppReferenceClient;
import com.rigour.tenant.iam.application.port.out.AppReferenceClient.Reference;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WecomSceneDepartmentTest {
    private final UUID tenant = UUID.randomUUID(), role = UUID.randomUUID();
    private final AppReferenceClient refs = mock(AppReferenceClient.class);
    private final JdbcAppAuthorizationStore store = new JdbcAppAuthorizationStore(null, null, null, null, refs);

    @Test void readAndRetryExpandOnlyActiveDescendantsLikeTheInbox() {
        when(refs.references(tenant, "DEPARTMENT")).thenReturn(List.of(
                new Reference("3", "西安", "2", "ACTIVE", 1),
                new Reference("2", "区域", "1", "ACTIVE", 1),
                new Reference("4", "杭州", "1", "ACTIVE", 1),
                new Reference("5", "停用", "1", "INACTIVE", 1),
                new Reference("6", "无关部门", null, "ACTIVE", 1),
                new Reference("7", "隔离部门", "5", "ACTIVE", 1)));
        for (var action : List.of("integration:wecom-scene:read", "integration:wecom-scene:retry",
                "integration:wecom-events:read", "integration:wecom-scope:read")) {
            var clause = store.departmentClause(tenant, role, "EMPLOYEE", action, List.of("1"), true);
            assertThat(clause.departments().references()).containsExactlyInAnyOrder("1", "2", "3", "4");
            assertThat(clause.includeDescendants()).isFalse();
            assertThat(clause.roleId()).isEqualTo(role);
        }
    }

    @Test void directGrantDoesNotExpandAndOtherDomainsKeepTheirOwnRecursiveRules() {
        var direct = store.departmentClause(tenant, role, "EMPLOYEE", "integration:wecom-scene:read", List.of("1"), false);
        var other = store.departmentClause(tenant, role, "EMPLOYEE", "sales:fieldwork:read", List.of("1"), true);
        assertThat(direct.departments().references()).containsExactly("1");
        assertThat(direct.includeDescendants()).isFalse();
        assertThat(other.includeDescendants()).isTrue();
        verifyNoInteractions(refs);
    }
}
