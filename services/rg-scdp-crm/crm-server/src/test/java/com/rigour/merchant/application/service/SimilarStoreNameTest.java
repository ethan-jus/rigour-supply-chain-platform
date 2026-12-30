package com.rigour.merchant.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Test;

class SimilarStoreNameTest {
    @Test void comparesNamesNotAddressesAndRanksFullNamesFirst() {
        var term=SimilarStoreName.of(" 星球台球俱乐部 ");
        assertThat(term.keyword()).isEqualTo("星球");
        assertThat(term.rank("星球台球俱乐部")).isZero();
        for (var title:new String[]{"星球","星球台球","星球俱乐部","星球24h自助台球（万达店）","星·球 桌球"})
            assertThat(term.rank(title)).isBetween(1,3);
        for (var title:new String[]{"星球超市","火星球台球","另一家台球馆","星球用品店"})
            assertThat(term.rank(title)).isEqualTo(Integer.MAX_VALUE);
    }
    @Test void preservesNumericBoundariesAndAvoidsUnboundedVenueQueries() {
        assertThat(SimilarStoreName.of("49台球").rank("149台球")).isEqualTo(Integer.MAX_VALUE);
        assertThat(SimilarStoreName.of("49台球").rank("４９ 24h自助台球")).isLessThan(4);
        assertThat(SimilarStoreName.of("147台球").rank("一百四十七俱乐部")).isLessThan(4);
        assertThat(SimilarStoreName.of("ＡＢＣ台球（万达店）").rank("abc台球馆")).isLessThan(4);
        assertThat(SimilarStoreName.of("台球俱乐部").distinctive()).isFalse();
    }
}
