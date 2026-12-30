package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.WecomCustomer.READ;
import static com.rigour.merchant.api.v1.model.WecomCustomer.TRANSFER;
import static com.rigour.merchant.api.v1.model.WecomTransfer.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.rigour.integration.api.v1.model.WecomPrivateDomain.*;
import com.rigour.merchant.infrastructure.integration.WecomPrivateClient;
import com.rigour.merchant.infrastructure.persistence.repository.DirectoryImport;
import com.rigour.merchant.infrastructure.persistence.repository.JdbcWecomTransferStore;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.context.CallerIdentity;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;

class WecomTransferServiceTest {
    private static StoreScope fullScope(String tenant, String user, String action, Set<String> perms) {
        var view = new StoreAccessView(
                tenant, user, action, 1, "1", "EMP1", "管理员甲", "8",
                perms,
                List.of(new StoreAccessView.Grant("ALL", List.of(), true, true, List.of())),
                false, List.of());
        return new StoreScope(view, new AdminDivisionCatalog("V", "test", "test", List.of()), Map.of());
    }

    @Test
    void enforcesTransferPermissionAndRunsBatchRoundRobinTransferAndSync() throws Exception {
        String url = System.getenv("CRM_TRANSFER_TEST_JDBC_URL");
        try (var mysql = new MySQLContainer<>("mysql:8.4")) {
            if (url == null) mysql.start();
            var ds = url == null
                    ? new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                    : new DriverManagerDataSource(url, "root", "");
            Flyway.configure().dataSource(ds).locations("classpath:db/migration", "classpath:db/bootstrap").load().migrate();
            var db = new JdbcTemplate(ds);
            var tenantUuid = UUID.randomUUID();
            String tenant = tenantUuid.toString();
            String secret = Base64.getEncoder().encodeToString(new byte[32]);
            long now = Instant.now().getEpochSecond() - 60;

            // 通过 DirectoryImport 写入 2 名在岗销售 + 1 名离职员工的 3 个待分配客户（其中 ext_shared 已有在岗销售）
            var imp = new DirectoryImport(db, new TransactionTemplate(new DataSourceTransactionManager(ds)), tenant, "corp", secret, ".");
            var batchJson = String.format("""
                    {
                      "tenant": "%s",
                      "company": "corp",
                      "observed": %d,
                      "accounts": [
                        {"uid":"SaleA","name":"销售甲","employee":"1","code":"E1","department":"8","team":"广州市","enabled":true,"primary":true},
                        {"uid":"SaleB","name":"销售乙","employee":"2","code":"E2","department":"8","team":"广州市","enabled":true,"primary":true}
                      ],
                      "follows": [
                        {"uid":"SaleA","external":"ext_shared","added":%d,"nickname":"共有客户","tags":[],"channel":1}
                      ],
                      "pending": [
                        {"external":"ext_shared","uid":"LiangHuiMing","leftAt":%d},
                        {"external":"ext_p1","uid":"LiangHuiMing","leftAt":%d},
                        {"external":"ext_p2","uid":"LiangHuiMing","leftAt":%d}
                      ],
                      "departedStaff": [
                        {"code":"EMP_L","name":"梁慧明","department":"41","team":"东莞市","leaveDate":"2026-12-01"}
                      ]
                    }
                    """, tenant, now, now - 500, now - 300, now - 300, now - 300);
            var mapper = new tools.jackson.databind.ObjectMapper();
            var batchClass = Class.forName("com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory$Batch");
            var acceptMethod = DirectoryImport.class.getDeclaredMethod("accept", batchClass);
            acceptMethod.setAccessible(true);
            acceptMethod.invoke(imp, mapper.readValue(batchJson, batchClass));

            var pools = mock(StorePoolService.class);
            var store = new JdbcWecomTransferStore(db);
            var gateway = mock(WecomPrivateClient.class);
            var clock = mock(Clock.class);
            when(clock.millis()).thenReturn(now * 1000L);
            var service = new WecomTransferService(pools, store, gateway, clock);

            UUID userId = UUID.randomUUID();
            var noPermActor = new CallerIdentity("TENANT", userId, tenantUuid, userId, null, userId, 0, 0, 0, Set.of(), Set.of(READ));
            var adminPerms = Set.of(READ, TRANSFER, "crm:store:library-read");
            var adminActor = new CallerIdentity("TENANT", userId, tenantUuid, userId, null, userId, 0, 0, 0, Set.of(), adminPerms);
            when(pools.scope(TRANSFER)).thenReturn(fullScope(tenant, userId.toString(), TRANSFER, adminPerms));

            try (var auth = mockStatic(AuthorizationContext.class)) {
                // 1) 无 crm:wecom-customer:transfer 权限时全部拒绝
                auth.when(AuthorizationContext::requireCurrent).thenReturn(noPermActor);
                auth.when(() -> AuthorizationContext.hasPermission(READ)).thenReturn(true);
                auth.when(() -> AuthorizationContext.hasPermission(TRANSFER)).thenReturn(false);
                assertThatThrownBy(service::context).isInstanceOf(AuthorizationDeniedException.class);
                assertThatThrownBy(() -> service.transfer(new TransferCommand("BY_DEPARTED", null, "LiangHuiMing", List.of("SaleA"), true)))
                        .isInstanceOf(AuthorizationDeniedException.class);

                // 2) 授权管理员读取离职上下文（应还原 梁慧明 / 东莞市，total=3, pure=2）
                auth.when(AuthorizationContext::requireCurrent).thenReturn(adminActor);
                auth.when(() -> AuthorizationContext.hasPermission(TRANSFER)).thenReturn(true);
                var ctx = service.context();
                assertThat(ctx.departedOwners()).hasSize(1);
                var departed = ctx.departedOwners().getFirst();
                assertThat(departed.handoverUserid()).isEqualTo("LiangHuiMing");
                assertThat(departed.handoverName()).isEqualTo("梁慧明");
                assertThat(departed.departmentName()).isEqualTo("东莞市");
                assertThat(departed.totalCount()).isEqualTo(3);
                assertThat(departed.pureCount()).isEqualTo(2);
                assertThat(ctx.takeoverAccounts()).hasSize(2);

                // 3) 按离职员工均分给 SaleA + SaleB，且跳过已有在岗销售跟进（ext_shared）
                when(gateway.transferCustomer(eq(tenant), any())).thenAnswer(inv -> {
                    TransferCustomerRequest req = inv.getArgument(1);
                    var items = req.externalUserids().stream()
                            .map(ext -> new TransferCustomerItem(ext, 0, "已提交企微待接替"))
                            .toList();
                    return new TransferCustomerResponse(0, "ok", items);
                });
                var created = service.transfer(new TransferCommand(
                        "BY_DEPARTED", null, "LiangHuiMing", List.of("SaleA", "SaleB"), true));
                assertThat(created.totalCount()).isEqualTo(2);
                assertThat(created.acceptedCount()).isEqualTo(2);
                assertThat(created.failedCount()).isZero();
                assertThat(created.items()).extracting(TransferItemView::takeoverUserid)
                        .containsExactlyInAnyOrder("SaleA", "SaleB");
                assertThat(created.items()).extracting(TransferItemView::handoverName)
                        .containsOnly("梁慧明");

                // 4) 刷新企微接替状态（一个已接替，一个客户拒绝）
                String extForA = db.queryForObject(
                        "SELECT external_userid FROM crm_wecom_transfer_item WHERE batch_id=? AND takeover_userid='SaleA'",
                        String.class, Long.parseLong(created.id()));
                String extForB = db.queryForObject(
                        "SELECT external_userid FROM crm_wecom_transfer_item WHERE batch_id=? AND takeover_userid='SaleB'",
                        String.class, Long.parseLong(created.id()));
                when(gateway.queryTransferResult(eq(tenant), any())).thenAnswer(inv -> {
                    TransferResultRequest req = inv.getArgument(1);
                    if ("SaleA".equals(req.takeoverUserid())) {
                        return new TransferResultResponse(0, "ok",
                                List.of(new TransferResultItem(extForA, 1, now * 1000L)), null);
                    }
                    return new TransferResultResponse(0, "ok",
                            List.of(new TransferResultItem(extForB, 3, null)), null);
                });
                var synced = service.syncBatch(created.id());
                assertThat(synced.completedCount()).isEqualTo(1);
                assertThat(synced.rejectedCount()).isEqualTo(1);
                assertThat(synced.waitingCount()).isZero();
                assertThat(service.listBatches(10)).hasSize(1);
            }
        }
    }
}
