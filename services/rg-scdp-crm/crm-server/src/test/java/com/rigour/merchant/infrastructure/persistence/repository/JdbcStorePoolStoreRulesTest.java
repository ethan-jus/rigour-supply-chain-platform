package com.rigour.merchant.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.rigour.merchant.api.v1.model.StoreModels.AmapAdmission;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class JdbcStorePoolStoreRulesTest {
    private static StoreScope scope(String allowedArea) {
        var catalog = new AdminDivisionCatalog("V", "test", "test", List.of(
                new AdminDivisionCatalog.Node("330100", "杭州市", "PREFECTURE", null, "EAST"),
                new AdminDivisionCatalog.Node("330105", "拱墅区", "COUNTY", "330100", null),
                new AdminDivisionCatalog.Node("330203", "海曙区", "COUNTY", null, "EAST")));
        var access = new StoreAccessView("T", "U1", "crm:lead:create", 1, "E1", "EC1", "销售", "D1",
                Set.of("crm:lead:create"),
                List.of(new StoreAccessView.Grant("SELF", List.of(), false, false,
                        List.of(new StoreAccessView.Area("V", allowedArea)))),
                false, List.of());
        return new StoreScope(access, catalog, Map.of());
    }

    @Test
    void possibleDuplicateDistinguishesRealBranchesFromOperationalOrFloorBrackets() {
        // 1. 明确不同分店名且不同门牌 -> 放行
        assertThat(JdbcStorePoolStore.isPossibleDuplicate(
                "复核球馆1（万达店）", "西街15号", "复核球馆1（银泰店）", "北街50号")).isFalse();
        // 2. 同地址即使括号分店名不同 -> 转人工核验
        assertThat(JdbcStorePoolStore.isPossibleDuplicate(
                "复核球馆2（万达店）", "中路28号", "复核球馆2（银泰店）", "中路28号")).isTrue();
        // 3. 单边无分店括号 -> 转人工核验
        assertThat(JdbcStorePoolStore.isPossibleDuplicate(
                "复核球馆3（万达店）", "南路50号", "复核球馆3", "南路51号")).isTrue();
        // 4. 营业时长/业态描述括号 + 同门牌不同楼层 -> 转人工核验
        assertThat(JdbcStorePoolStore.isPossibleDuplicate(
                "复核球馆4（24小时）", "华兴路158号", "复核球馆4（自助）", "华兴路158号三楼")).isTrue();
        // 5. 经营状态描述括号 + 同门牌不同楼层 -> 转人工核验
        assertThat(JdbcStorePoolStore.isPossibleDuplicate(
                "复核球馆5（暂停营业）", "青山路118号", "复核球馆5（新装修）", "青山路118号一层")).isTrue();
        // 6. 不同分店名但剥离楼层后同门牌 -> 转人工核验
        assertThat(JdbcStorePoolStore.isPossibleDuplicate(
                "复核球馆6（万达店）", "华兴路158号", "复核球馆6（银泰店）", "华兴路158号3F")).isTrue();
        // 7. 营业描述混在“店”字前 -> 仍转人工核验
        assertThat(JdbcStorePoolStore.isPossibleDuplicate(
                "复核球馆7（24小时店）", "西街15号", "复核球馆7（自助店）", "北街50号")).isTrue();
    }

    @Test
    void findAdmittedByRequestRevalidatesCurrentAreaAndRecordStatus() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        var repo = new JdbcStorePoolStore(jdbc);
        var cmd = new AmapAdmission(UUID.randomUUID().toString(), "B001");
        Map<String, Object> row = Map.of(
                "store_id", 1001L,
                "actor_user_id", "U1",
                "event_type", "AMAP_ADMITTED",
                "poi", "B001",
                "name", "改名后的门店",
                "admin_area_code", "330105",
                "admin_area_version", "V",
                "record_status", "ACTIVE");
        when(jdbc.queryForList(anyString(), eq("T"), eq(cmd.requestId()))).thenReturn(List.of(row));

        // 原地区权限有效 -> 正常返回历史准入回执
        assertThat(repo.findAdmittedByRequest(scope("330105"), cmd))
                .contains(new com.rigour.merchant.api.v1.model.StoreModels.Admission("1001", "改名后的门店"));

        assertThatThrownBy(() -> repo.findAdmittedByRequest(scope("330105"),
                new AmapAdmission(cmd.requestId(),cmd.poiId(),"TIANDITU"))).isInstanceOf(StateConflictException.class);

        // 地区权限收窄至 330203 -> 拒绝暴露 330105 改名后的门店名
        assertThatThrownBy(() -> repo.findAdmittedByRequest(scope("330203"), cmd))
                .isInstanceOf(AuthorizationDeniedException.class);

        // 门店已合并 -> 拒绝复用
        Map<String, Object> merged = new HashMap<>(row);
        merged.put("record_status", "MERGED");
        when(jdbc.queryForList(anyString(), eq("T"), eq(cmd.requestId()))).thenReturn(List.of(merged));
        assertThatThrownBy(() -> repo.findAdmittedByRequest(scope("330105"), cmd))
                .isInstanceOf(StateConflictException.class);
    }

    @Test
    void directoryMatchBindsPlaceholderCountAndFullWidthOrBranchVariantsInOrder() {
        for (String term : List.of("小铁台球（万达店）", "ABC台球", "49台球", "147台球", "一百四十七台球")) {
            var args = new ArrayList<Object>();
            String sql = JdbcStorePoolStore.directoryMatch(term, "s.name", "s.address", true, args);
            long placeholders = sql.chars().filter(ch -> ch == '?').count();
            assertThat(placeholders).as("SQL placeholder count for " + term).isEqualTo(args.size());
        }
        var branchArgs = new ArrayList<Object>();
        String branchSql = JdbcStorePoolStore.directoryMatch("小铁台球（万达店）", "s.name", "s.address", false, branchArgs);
        assertThat(branchSql).contains("LOCATE(?,REPLACE(REPLACE(REPLACE(REPLACE(s.name,'·',''),'•',''),' ',''),'　',''))>0");
        assertThat(branchArgs).contains("小铁", "万达店");
        assertThat(branchArgs.indexOf("小铁")).isLessThan(branchArgs.indexOf("万达店"));

        var fwArgs = new ArrayList<Object>();
        JdbcStorePoolStore.directoryMatch("ABC台球", "s.name", "s.address", false, fwArgs);
        assertThat(fwArgs).contains("abc", "ＡＢＣ");
    }
}
