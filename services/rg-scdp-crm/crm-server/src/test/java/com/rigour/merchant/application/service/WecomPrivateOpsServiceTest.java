package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.WecomBroadcast.*;
import static com.rigour.merchant.api.v1.model.WecomCustomer.*;
import static com.rigour.merchant.api.v1.model.WecomGroupInvite.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.rigour.integration.api.v1.model.WecomPrivateDomain.*;
import com.rigour.merchant.application.port.out.WecomCustomerStore;
import com.rigour.merchant.infrastructure.integration.WecomPrivateClient;
import com.rigour.merchant.infrastructure.persistence.repository.*;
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

class WecomPrivateOpsServiceTest {
    private static StoreScope fullScope(
            String tenant, String user, String action, String empId, String empCode, String empName, Set<String> perms) {
        var view = new StoreAccessView(
                tenant, user, action, 1, empId, empCode, empName, "8",
                perms,
                List.of(new StoreAccessView.Grant("ALL", List.of(), true, true, List.of())),
                false, List.of());
        return new StoreScope(view, new AdminDivisionCatalog("V", "test", "test", List.of()), Map.of());
    }

    private static StoreScope selfScope(
            String tenant, String user, String action, String empId, String empCode, String empName, Set<String> perms) {
        var view = new StoreAccessView(
                tenant, user, action, 1, empId, empCode, empName, "8",
                perms,
                List.of(new StoreAccessView.Grant("SELF", List.of(), true, true, List.of())),
                false, List.of());
        return new StoreScope(view, new AdminDivisionCatalog("V", "test", "test", List.of()), Map.of());
    }

    @Test
    void verifiesBroadcastDeletionDetectionHistoricalUnassignedAndGroupLaunchFlow() throws Exception {
        String url = System.getenv("CRM_PRIVATE_OPS_TEST_JDBC_URL");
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

            var imp = new DirectoryImport(db, new TransactionTemplate(new DataSourceTransactionManager(ds)), tenant, "corp", secret, ".");
            var mapper = new tools.jackson.databind.ObjectMapper();
            var batchClass = Class.forName("com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory$Batch");
            var acceptMethod = DirectoryImport.class.getDeclaredMethod("accept", batchClass);
            acceptMethod.setAccessible(true);

            // 第 1 次同步：10 名在岗销售 + 1 名即将离职员工，满足 DirectoryImport 90% 防缩水保护阈值
            var extraAccounts = new StringBuilder();
            var extraFollows = new StringBuilder();
            for (int k = 4; k <= 11; k++) {
                extraAccounts.append(String.format(
                        ",{\"uid\":\"Sale%d\",\"name\":\"销售%d\",\"employee\":\"%d\",\"code\":\"E%d\",\"department\":\"8\",\"team\":\"广州市\",\"enabled\":true,\"primary\":true}",
                        k, k, k, k));
                extraFollows.append(String.format(
                        ",{\"uid\":\"Sale%d\",\"external\":\"ext_pad_%d\",\"added\":%d,\"nickname\":\"稳态客户%d\",\"tags\":[],\"channel\":1}",
                        k, k, now - 400 - k, k));
            }
            var batch1 = String.format("""
                    {
                      "tenant": "%s",
                      "company": "corp",
                      "observed": %d,
                      "accounts": [
                        {"uid":"SaleA","name":"销售甲","employee":"1","code":"E1","department":"8","team":"广州市","enabled":true,"primary":true},
                        {"uid":"SaleB","name":"销售乙","employee":"2","code":"E2","department":"8","team":"广州市","enabled":true,"primary":true},
                        {"uid":"OtherStaff","name":"张丽娜","enabled":true},
                        {"uid":"SaleDepart","name":"离职丙","employee":"3","code":"E3","department":"9","team":"深圳市","enabled":true,"primary":true}%s
                      ],
                      "follows": [
                        {"uid":"SaleA","external":"ext_c1","added":%d,"nickname":"旺旺台球厅","avatar":"https://wx.qlogo.cn/img/1","remark":"重点大客户","tags":["A类门店"],"channel":1},
                        {"uid":"SaleA","external":"ext_c2","added":%d,"nickname":"顺发俱乐部","avatar":"https://wx.qlogo.cn/img/2","remark":"月底活动意向","tags":["潜在客户"],"channel":2},
                        {"uid":"SaleB","external":"ext_c3","added":%d,"nickname":"星辰台球","avatar":"https://wx.qlogo.cn/img/3","remark":"已合作","tags":["老客户"],"channel":1},
                        {"uid":"OtherStaff","external":"ext_other","added":%d,"nickname":"田海明","tags":[],"channel":1},
                        {"uid":"SaleDepart","external":"ext_depart","added":%d,"nickname":"张老板门店","avatar":"https://wx.qlogo.cn/img/4","remark":"离职前留存备注","tags":["高意向"],"channel":3}%s
                      ],
                      "pending": []
                    }
                    """, tenant, now - 10, extraAccounts, now - 600, now - 550, now - 500, now - 480, now - 450, extraFollows);
            acceptMethod.invoke(imp, mapper.readValue(batch1, batchClass));

            // 第 2 次同步：SaleDepart 离职进入 pending（且 ext_depart 仍保留原昵称头像与历史备注）
            var batch2 = String.format("""
                    {
                      "tenant": "%s",
                      "company": "corp",
                      "observed": %d,
                      "accounts": [
                        {"uid":"SaleA","name":"销售甲","employee":"1","code":"E1","department":"8","team":"广州市","enabled":true,"primary":true},
                        {"uid":"SaleB","name":"销售乙","employee":"2","code":"E2","department":"8","team":"广州市","enabled":true,"primary":true},
                        {"uid":"OtherStaff","name":"张丽娜","enabled":true}%s
                      ],
                      "follows": [
                        {"uid":"SaleA","external":"ext_c1","added":%d,"nickname":"旺旺台球厅","avatar":"https://wx.qlogo.cn/img/1","remark":"重点大客户","tags":["A类门店"],"channel":1},
                        {"uid":"SaleA","external":"ext_c2","added":%d,"nickname":"顺发俱乐部","avatar":"https://wx.qlogo.cn/img/2","remark":"月底活动意向","tags":["潜在客户"],"channel":2},
                        {"uid":"SaleB","external":"ext_c3","added":%d,"nickname":"星辰台球","avatar":"https://wx.qlogo.cn/img/3","remark":"已合作","tags":["老客户"],"channel":1},
                        {"uid":"OtherStaff","external":"ext_other","added":%d,"nickname":"田海明","tags":[],"channel":1}%s
                      ],
                      "pending": [
                        {"external":"ext_depart","uid":"SaleDepart","leftAt":%d}
                      ],
                      "departedStaff": [
                        {"code":"E3","name":"离职丙","department":"9","team":"深圳市","leaveDate":"2026-12-28"}
                      ]
                    }
                    """, tenant, now, extraAccounts, now - 600, now - 550, now - 500, now - 480, extraFollows, now - 100);
            acceptMethod.invoke(imp, mapper.readValue(batch2, batchClass));

            var reader = new DirectoryCustomers(db, secret);
            var adminPerms = Set.of(READ, TRANSFER, BROADCAST, GROUP, "crm:store:library-read",
                    "crm:store:wecom-status", "crm:store:wecom-identity", "crm:store:wecom-notes");
            UUID adminUserId = UUID.randomUUID();
            UUID salesUserId = UUID.randomUUID();
            UUID strangerUserId = UUID.randomUUID();
            var adminScope = fullScope(tenant, adminUserId.toString(), BROADCAST, "2", "E2", "销售乙", adminPerms);
            var adminReadAccess = new WecomCustomerStore.Access(
                    adminScope, adminScope, Map.of("status", adminScope, "identity", adminScope, "notes", adminScope));

            // 1) 验证待分配客户保留真实昵称头像与离职前历史备注/标签
            var unassignedPage = reader.read(adminReadAccess, new Query("ALL", null, null, "UNASSIGNED",
                    null, null, null, null, 20), null, null, now * 1000L);
            assertThat(unassignedPage.items()).hasSize(1);
            var departRow = unassignedPage.items().getFirst();
            assertThat(departRow.profile().nickname()).isEqualTo("张老板门店");
            assertThat(departRow.profile().avatarUrl()).isEqualTo("https://wx.qlogo.cn/img/4");
            assertThat(departRow.visibleFollowSummary().getFirst().remarkSummary()).isEqualTo("离职前留存备注");
            assertThat(departRow.visibleFollowSummary().getFirst().tags()).containsExactly("高意向");
            assertThat(unassignedPage.summary()).containsEntry("lost", 1).containsEntry("deleted", 0);

            // 2) 初始化二期服务
            var pools = mock(StorePoolService.class);
            var gateway = mock(WecomPrivateClient.class);
            var clock = mock(Clock.class);
            when(clock.millis()).thenReturn(now * 1000L);
            var broadcastService = new WecomBroadcastService(pools, new JdbcWecomBroadcastStore(db), gateway, null, clock);
            var groupService = new WecomGroupInviteService(
                    pools, new JdbcWecomGroupInviteStore(db), gateway, clock, "https://scm.wpbsaedu.cn");

            var noPermActor = new CallerIdentity("TENANT", strangerUserId, tenantUuid, strangerUserId, null, strangerUserId, 0, 0, 0, Set.of(), Set.of(READ));
            var adminActor = new CallerIdentity("TENANT", adminUserId, tenantUuid, adminUserId, null, adminUserId, 0, 0, 0, Set.of(), adminPerms);
            var salesActor = new CallerIdentity("TENANT", salesUserId, tenantUuid, salesUserId, null, salesUserId, 0, 0, 0, Set.of(), Set.of(READ));

            when(pools.scope(BROADCAST)).thenReturn(adminScope);
            when(pools.scope(GROUP)).thenReturn(fullScope(tenant, adminUserId.toString(), GROUP, "2", "E2", "销售乙", adminPerms));

            String idC1 = Long.toString(db.queryForObject(
                    "SELECT id FROM crm_wecom_identity WHERE tenant_id=? AND external_userid='ext_c1'", Long.class, tenant));
            String idC2 = Long.toString(db.queryForObject(
                    "SELECT id FROM crm_wecom_identity WHERE tenant_id=? AND external_userid='ext_c2'", Long.class, tenant));

            try (var auth = mockStatic(AuthorizationContext.class)) {
                // 3) 无权限调用全部拒绝 403
                auth.when(AuthorizationContext::requireCurrent).thenReturn(noPermActor);
                auth.when(() -> AuthorizationContext.hasPermission(READ)).thenReturn(true);
                auth.when(() -> AuthorizationContext.hasPermission(BROADCAST)).thenReturn(false);
                auth.when(() -> AuthorizationContext.hasPermission(GROUP)).thenReturn(false);
                assertThatThrownBy(() -> broadcastService.preview(new PreviewCommand("FILTERED", null, null, true)))
                        .isInstanceOf(AuthorizationDeniedException.class);
                assertThatThrownBy(groupService::memberContext).isInstanceOf(AuthorizationDeniedException.class);

                // 4) 管理员预览、上传海报、创建批量私发并同步发现 ext_c2 已删除我们
                auth.when(AuthorizationContext::requireCurrent).thenReturn(adminActor);
                auth.when(() -> AuthorizationContext.hasPermission(BROADCAST)).thenReturn(true);
                auth.when(() -> AuthorizationContext.hasPermission(GROUP)).thenReturn(true);

                when(gateway.uploadAttachment(eq(tenant), any())).thenReturn(
                        new UploadAttachmentResponse(0, "ok", "MEDIA_PROMO_1", now * 1000L));
                var upRes = broadcastService.uploadImage(new UploadImageCommand("banner.png", "image/png", "iVBORw=="));
                assertThat(upRes.mediaId()).isEqualTo("MEDIA_PROMO_1");

                var preview = broadcastService.preview(new PreviewCommand("FILTERED", null, null, true));
                assertThat(preview.deliverableCustomerCount()).isEqualTo(12);
                assertThat(preview.senderCount()).isEqualTo(11);

                // 验证非销售其他账号（张丽娜 -> 田海明）也可以直接勾选私发与一键拉群
                String idOther = Long.toString(db.queryForObject(
                        "SELECT id FROM crm_wecom_identity WHERE tenant_id=? AND external_userid='ext_other'", Long.class, tenant));
                var otherPreview = broadcastService.preview(new PreviewCommand("SELECTED", List.of(idOther), null, true));
                assertThat(otherPreview.deliverableCustomerCount()).isEqualTo(1);
                assertThat(otherPreview.senders().getFirst().userid()).isEqualTo("OtherStaff");
                when(gateway.sendTextCard(eq(tenant), any())).thenReturn(new SimpleWecomResponse(0, "ok"));
                var otherInvite = groupService.createInvite(new CreateInviteCommand(List.of(idOther), null, List.of(), null));
                assertThat(otherInvite.salesUserid()).isEqualTo("OtherStaff");
                assertThat(otherInvite.groupName()).isEqualTo("瑞盖服务群-田海明");

                when(gateway.addGroupMsg(eq(tenant), any())).thenAnswer(inv -> {
                    GroupMsgAddRequest req = inv.getArgument(1);
                    return new GroupMsgAddResponse(0, "ok", "msg_" + req.sender(), List.of());
                });
                var createdBatch = broadcastService.create(new CreateCommand(
                        "元旦满减活动", "SELECTED", List.of(idC1, idC2), null, true,
                        "老板您好，年底订货满万立减！", "MEDIA_PROMO_1", "banner.png",
                        null, null, null, null));
                assertThat(createdBatch.totalCustomers()).isEqualTo(2);
                assertThat(createdBatch.acceptedSenders()).isEqualTo(1);
                assertThat(createdBatch.tasks()).hasSize(1);
                var task = createdBatch.tasks().getFirst();

                // 催办未发销售
                when(gateway.remindGroupMsg(eq(tenant), any())).thenReturn(new SimpleWecomResponse(0, "已发送企微催办提醒"));
                var remindRes = broadcastService.remindTask(createdBatch.id(), task.id());
                assertThat(remindRes.errcode()).isZero();
                assertThat(remindRes.remindCount()).isEqualTo(1);

                // 同步群发状态：ext_c1 已送达 (1)，ext_c2 因客户不是好友发送失败 (2 -> 自动标红 CUSTOMER_DELETED)
                when(gateway.getGroupMsgTask(eq(tenant), any())).thenReturn(
                        new GroupMsgTaskResponse(0, "ok", List.of(new GroupMsgTaskItem("SaleA", 2, now * 1000L)), null));
                when(gateway.getGroupMsgSendResult(eq(tenant), any())).thenReturn(
                        new GroupMsgSendResultResponse(0, "ok", List.of(
                                new GroupMsgSendResultItem("ext_c1", "SaleA", 1, now * 1000L),
                                new GroupMsgSendResultItem("ext_c2", "SaleA", 2, null)
                        ), null));
                var syncedBatch = broadcastService.syncBatch(createdBatch.id());
                assertThat(syncedBatch.deliveredCustomers()).isEqualTo(1);
                assertThat(syncedBatch.deletedCustomers()).isEqualTo(1);
                assertThat(syncedBatch.newlyDetectedDeleted()).isEqualTo(1);
                assertThat(syncedBatch.deletedRecipients()).hasSize(1);
                assertThat(syncedBatch.deletedRecipients().getFirst().customerName()).isEqualTo("顺发俱乐部");

                // 5) 验证 LOST 视图立刻感知到 ext_c2 为 CUSTOMER_DELETED 且 summary.deleted = 1
                var lostPage = reader.read(adminReadAccess, new Query("ALL", null, null, "LOST",
                        null, null, null, null, 20), null, null, now * 1000L);
                assertThat(lostPage.summary()).containsEntry("lost", 2).containsEntry("deleted", 1);
                assertThat(lostPage.items()).extracting(r -> r.profile().nickname())
                        .contains("顺发俱乐部", "张老板门店");
                var deletedRow = lostPage.items().stream()
                        .filter(r -> "顺发俱乐部".equals(r.profile().nickname()))
                        .findFirst().orElseThrow();
                assertThat(deletedRow.relationState()).isEqualTo("CUSTOMER_DELETED");
                assertThat(deletedRow.visibleFollowSummary().getFirst().state()).isEqualTo("CUSTOMER_DELETED");

                // 6) 一键拉群：发起人(销售乙)把拉群人自己 + 对接销售(销售甲) + 客户(ext_c1)拉群，推送 textcard
                var memCtx = groupService.memberContext();
                assertThat(memCtx.currentOperator()).isNotNull();
                assertThat(memCtx.currentOperator().userid()).isEqualTo("SaleB");

                when(gateway.sendTextCard(eq(tenant), any())).thenReturn(new SimpleWecomResponse(0, "ok"));
                var invite = groupService.createInvite(new CreateInviteCommand(
                        List.of(idC1), null, List.of(), null));
                assertThat(invite.status()).isEqualTo("NOTIFIED");
                assertThat(invite.groupName()).isEqualTo("瑞盖服务群-旺旺台球厅");
                assertThat(invite.salesUserid()).isEqualTo("SaleA");
                assertThat(invite.memberUserids()).containsExactlyInAnyOrder("SaleA", "SaleB");
                assertThat(invite.launchUrl()).startsWith("https://scm.wpbsaedu.cn/#/wecom/group-launch/");
                assertThat(groupService.listInvites(10)).hasSize(2);

                // 7) 落地页权限校验：无关员工 403；对接销售(销售甲)无 group 权限也可打开、签名并回写 chatId
                auth.when(AuthorizationContext::requireCurrent).thenReturn(noPermActor);
                auth.when(() -> AuthorizationContext.hasPermission(GROUP)).thenReturn(false);
                when(pools.scope(READ)).thenReturn(selfScope(tenant, strangerUserId.toString(), READ, "99", "E99", "路人", Set.of(READ)));
                assertThatThrownBy(() -> groupService.launchDetail(invite.launchToken()))
                        .isInstanceOf(AuthorizationDeniedException.class);

                auth.when(AuthorizationContext::requireCurrent).thenReturn(salesActor);
                when(pools.scope(READ)).thenReturn(selfScope(tenant, salesUserId.toString(), READ, "1", "E1", "销售甲", Set.of(READ)));
                var payload = groupService.launchDetail(invite.launchToken());
                assertThat(payload.targetSales()).isTrue();
                assertThat(payload.groupName()).isEqualTo("瑞盖服务群-旺旺台球厅");
                assertThat(payload.externalUserids()).containsExactly("ext_c1");

                when(gateway.signJsApi(eq(tenant), any())).thenReturn(
                        new JsApiSignatureResponse("corp1", "1000002", now, "nonce123", "sig_corp", "sig_agent"));
                var cfg = groupService.launchSignature(invite.launchToken(), new SignatureCommand(invite.launchUrl()));
                assertThat(cfg.corpId()).isEqualTo("corp1");
                assertThat(cfg.agentSignature()).isEqualTo("sig_agent");

                var done = groupService.completeLaunch(invite.launchToken(), new CompleteCommand("wr_chat_888"));
                assertThat(done.status()).isEqualTo("CREATED");
                assertThat(done.chatId()).isEqualTo("wr_chat_888");

                // 8) 免登一次性令牌流程（Gateway 签名转发）：无需登录或销售权限即可直达建群并完成回写
                var gwPrincipal = UUID.nameUUIDFromBytes("service:rigour-gateway".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                var gwActor = new CallerIdentity("SERVICE", gwPrincipal, null, null, null,
                        UUID.randomUUID(), 0, 0, 0, Set.of(), Set.of("crm:wecom:group-launch-public"));
                auth.when(AuthorizationContext::requireCurrent).thenReturn(gwActor);
                var pubDetail = groupService.publicLaunchDetail(otherInvite.launchToken());
                assertThat(pubDetail.groupName()).isEqualTo("瑞盖服务群-田海明");
                assertThat(pubDetail.externalUserids()).containsExactly("ext_other");
                var pubSig = groupService.publicLaunchSignature(otherInvite.launchToken(), new SignatureCommand(otherInvite.launchUrl()));
                assertThat(pubSig.corpId()).isEqualTo("corp1");
                var pubDone = groupService.publicCompleteLaunch(otherInvite.launchToken(), new CompleteCommand("wr_pub_999"));
                assertThat(pubDone.status()).isEqualTo("CREATED");
                assertThat(pubDone.externalUserids()).isEmpty();
            }
        }
    }
}
