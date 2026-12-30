package com.rigour.merchant.domain.store;

import static com.rigour.merchant.domain.store.StoreMatcher.*;
import static org.assertj.core.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class StoreMatchTest {
    private final StoreMatcher matcher=new StoreMatcher("610100","西安市");
    private static Place place(long id,String name){
        return new Place(id,1,"610100","610102",name,"测试路"+id+"号","ACTIVE",null,false,null,null);
    }
    private static Input in(String name,String address,String... phones){
        return new Input("610100","610102",name,address,Set.of(phones),null,null,10,false);
    }
    private Decision match(Input input){return matcher.decide(input,List.of());}
    @Test void syntheticShortAliasRisk106(){
        for(int i=1;i<=106;i++)matcher.index(place(i,"星"+(char)(0x4e00+i)+"台球厅"),List.of(),Set.of());
        for(int i=1;i<=106;i++){
            var r=match(in("星"+(char)(0x4e00+i)+"桌球",null));
            assertThat(r.reason()).isEqualTo("SHORT_ALIAS");
            assertThat(r.state()).isEqualTo("REVIEW");
        }
    }
    @Test void syntheticForeignOriginalRisk51EvenWithLocalAddress(){
        for(int i=1;i<=51;i++){
            String name="云山"+i;
            matcher.index(place(i,name+"台球厅"),List.of(),Set.of());
            matcher.index(new Place(i+100,1,"330100","330105",name+"桌球",null,"ACTIVE",null,false,null,null),List.of(),Set.of());
            assertThat(match(in(name+"桌球","测试路"+i+"号")).reason()).isEqualTo("FOREIGN_EXACT");
        }
    }
    @Test void syntheticPhoneRisk25AndSharedNumber(){
        for(int i=1;i<=25;i++){
            matcher.index(place(i,"云山"+i),List.of(),Set.of("t"+i));
            assertThat(match(in(null,null,"t"+i)).reason()).isEqualTo("PHONE_ONLY");
        }
        matcher.index(place(26,"另一家"),List.of(),Set.of("t1"));
        assertThat(match(in("云山1","测试路1号","t1")).reason()).isEqualTo("SHARED_PHONE");
    }
    @Test void tieDoesNotUseStableKeyAndStemsAreNotAdditive(){
        matcher.index(place(2,"云山之巅"),List.of("云山之巅"),Set.of());
        matcher.index(place(1,"云山之巅"),List.of(),Set.of());
        var r=match(in("云山之巅",null));
        assertThat(r.reason()).isEqualTo("TIE");
        assertThat(r.hits()).extracting(Hit::store).containsExactly(1L,2L);
        assertThat(r.hits()).extracting(Hit::classes).containsOnly(1);
        assertThat(match(in("云山之巅","测试路2号")).hits().getFirst().store()).isEqualTo(2);
    }
    @Test void branchesNeverCollapseAndSourceAccountsMayShareAPhysicalStore(){
        matcher.index(place(1,"云山台球厅（南门店）"),List.of("西安云山老店"),Set.of());
        assertThat(match(in("云山台球厅",null)).reason()).isEqualTo("BRANCH_UNPROVEN");
        matcher.index(place(2,"云山台球厅（北门店）"),List.of(),Set.of());
        assertThat(match(in("云山台球厅",null)).reason()).isEqualTo("MULTI_BRANCH");
        var one=match(in("云山台球厅（南门店）",null));
        var two=match(in("西安市云山桌球(南门店)","测试路1号"));
        assertThat(one.state()).isEqualTo("RECOMMEND");
        assertThat(two.state()).isEqualTo("RECOMMEND");
        assertThat(one.hits().getFirst().store()).isEqualTo(two.hits().getFirst().store()).isEqualTo(1);
        assertThat(match(in("云山台球厅（北门店）",null)).hits().getFirst().store()).isEqualTo(2);
        assertThat(match(in("云山台球厅（东门店）","测试路1号")).state()).isEqualTo("REVIEW");
    }
    @Test void verifiedIdentityIsStableAcrossAnotherStoresSameName(){
        matcher.index(place(1,"同名台球厅"),List.of(),Set.of());
        matcher.index(place(2,"同名台球厅"),List.of(),Set.of());
        var decision=matcher.decide(in("同名台球厅",null),List.of(new Link(1,10,20,true,true)));
        assertThat(decision.reason()).isEqualTo("VERIFIED_LINK");
        assertThat(decision.hits()).extracting(Hit::store).containsExactly(1L);
    }

    @Test void onlyOneCurrentVerifiedLinkCanBeReused(){
        matcher.index(place(1,"隔离试验店"),List.of(),Set.of());
        var input=in(null,null);
        var left=new Link(1,0,10,true,true);
        var right=new Link(1,10,20,true,true);
        assertThat(matcher.decide(input,List.of(left,right)).state()).isEqualTo("REUSE");
        assertThat(matcher.decide(input,List.of(left,new Link(1,0,20,false,true))).state()).isEqualTo("UNMATCHED");
        assertThat(matcher.decide(input,List.of(right,right)).reason()).isEqualTo("LINK_OVERLAP");
        assertThat(matcher.decide(input,List.of(new Link(1,0,20,true,false))).reason()).isEqualTo("BRANCH_UNPROVEN");
        assertThat(matcher.decide(input,List.of(new Link(3,0,20,true,true))).reason()).isEqualTo("BROKEN_LINK");
    }
    @Test void mergePathsAreAuditableAndCyclesOrFrozenStayInReview(){
        matcher.index(new Place(1,1,"610100",null,"曾用名称",null,"MERGED",2L,false,null,null),List.of(),Set.of());
        matcher.index(place(2,"门店新名"),List.of(),Set.of());
        var merged=match(in("曾用名称",null));
        assertThat(merged.reason()).isEqualTo("MERGED");
        assertThat(merged.hits()).extracting(Hit::store).containsExactly(2L,1L);
        matcher.index(new Place(3,1,"610100",null,"循环跳转",null,"MERGED",4L,false,null,null),List.of(),Set.of());
        matcher.index(new Place(4,1,"610100",null,"循环终点",null,"MERGED",3L,false,null,null),List.of(),Set.of());
        assertThat(match(in("循环跳转",null)).reason()).isEqualTo("MERGE_CYCLE");
        matcher.index(new Place(5,1,"610100",null,"冻结门店",null,"ACTIVE",null,true,null,null),List.of(),Set.of());
        assertThat(match(in("冻结门店",null)).reason()).isEqualTo("FROZEN");
    }
}
