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
        return LeadMapCheck.evaluate(command,120.15,30.28,nearby);
    }
    @Test void fullNameAddressAreaAndPositionMustAgreeWithSelectedId() {
        var hit=poi("BA","星光(万达店)","登云路１９号");
        assertThat(check(List.of(hit,hit)).match()).isEqualTo(hit);
        assertThat(check(List.of(poi("BB",command.name(),command.address()))).conflict()).isTrue();
        assertThat(check(List.of(poi("BA",command.name(),"登云路190号"))).conflict()).isTrue();
        assertThat(LeadMapCheck.evaluate(command,120.17,30.28,List.of(hit)).match()).isNull();
        assertThat(check(List.of(new Poi("BA",hit.name(),hit.address(),null,null,"330106",hit.longitude(),hit.latitude()))).match()).isNull();
    }
    @Test void sharedAddressesAndNamesRemainForReview() {
        var hit=poi("BA",command.name(),command.address());
        assertThat(check(List.of(hit,poi("BB","另一家店",command.address()))).conflict()).isTrue();
        assertThat(check(List.of(hit,poi("BB",command.name(),"登云路29号"))).conflict()).isTrue();
        assertThat(check(List.of()).match()).isNull();
    }
}
