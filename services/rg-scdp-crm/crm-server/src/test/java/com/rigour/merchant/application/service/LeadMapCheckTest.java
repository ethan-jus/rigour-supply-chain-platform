package com.rigour.merchant.application.service;

import com.rigour.merchant.api.v1.model.StoreModels.*;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class LeadMapCheckTest {
    private final LeadCommand command = new LeadCommand("req","星光（万达店）","登云路19号","330105",
            new BigDecimal("120.15"),new BigDecimal("30.28"),null,"POI_080113","GCJ02","BA");
    private Poi poi(String id,String name,String address) {
        return new Poi(id,name,address,null,"080113",command.areaCode(),command.longitude(),command.latitude());
    }
    private LeadMapCheck check(List<Poi> nearby) {
        return LeadMapCheck.evaluate(command,nearby,List.of());
    }
    @Test void fullNameAddressAndAreaMustAgreeWithSelectedIdRegardlessOfDistance() {
        var hit=poi("BA","星光(万达店)","登云路１９号");
        assertThat(check(List.of(hit,hit)).match()).isEqualTo(hit);
        assertThat(check(List.of(poi("BB",command.name(),command.address()))).conflict()).isTrue();
        assertThat(check(List.of(poi("BA",command.name(),"登云路190号"))).conflict()).isTrue();
        var distant = new Poi(hit.id(),hit.name(),hit.address(),null,null,hit.areaCode(),new BigDecimal("121"),new BigDecimal("31"));
        assertThat(check(List.of(distant)).match()).isEqualTo(distant);
        assertThat(check(List.of(new Poi("BA",hit.name(),hit.address(),null,null,"330106",hit.longitude(),hit.latitude()))).match()).isNull();
    }
    @Test void officialDivisionPrefixesKeepBranchAndDoorNumbersIntact() {
        var path=List.of("浙江省","杭州市","拱墅区");
        var same=poi("BA",command.name(),"浙江省杭州市拱墅区"+command.address());
        assertThat(LeadMapCheck.evaluate(command,List.of(same),path).match()).isEqualTo(same);
        assertThat(LeadMapCheck.evaluate(command,List.of(same,poi("BX","其他分店","拱墅区"+command.address())),path).match()).isEqualTo(same);
        assertThat(LeadMapCheck.evaluate(command,List.of(poi("BA",command.name(),"拱墅区登云路190号")),path).match()).isNull();
    }
    @Test void fullNameAndDoorNumberDisambiguateBranchesAndNeighbors() {
        var hit=poi("BA",command.name(),command.address());
        assertThat(check(List.of(hit,poi("BB","另一家店",command.address()))).match()).isEqualTo(hit);
        assertThat(check(List.of(hit,poi("BB",command.name(),"登云路29号"))).match()).isEqualTo(hit);
        assertThat(check(List.of(hit,poi("BB",command.name(),command.address()))).conflict()).isTrue();
        assertThat(LeadMapCheck.detailedAddress("博汇大厦1509","瑞盖成都分公司")).isTrue();
        assertThat(check(List.of()).match()).isNull();
    }
}
