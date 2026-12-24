package com.rigour.merchant.application.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.rigour.merchant.api.v1.model.ReviewCase.*;
import com.rigour.merchant.application.port.out.ReviewDispatch;
import com.rigour.merchant.application.port.out.ReviewDispatch.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.util.*;
import org.junit.jupiter.api.Test;

class ReviewCaseServiceTest {
    private final UUID t=UUID.randomUUID();
    private Seed seed(boolean conflict,boolean expired){
        return new Seed(t.toString(),"610100","v",List.of("610100"),"8","5","E5","7","app","key",null,
                "FRIENDS",80L,UUID.randomUUID(),1,"fp",conflict,expired,List.of(new Adder("10","E10"),new Adder("2","E2"),new Adder("5","E5")));
    }
    @Test void selectExactlyOneEligibleActorOrSendToCityThenOperations(){
        var staff=new HashSet<>(Set.of("E5","E2","E10","E1"));
        var service=new ReviewCaseDispatcher(mock(ReviewDispatch.class),q->staff.contains(q.employee())?q.employee().substring(1):null,
                Set.of(),Set.of(t+"/610100/E1"));
        assertThat(service.route(seed(false,false),1)).isEqualTo(new Route("5","OWNER_ADDER"));
        staff.remove("E5");
        assertThat(service.route(seed(false,false),1)).isEqualTo(new Route("2","ADDER"));
        assertThat(service.route(seed(false,true),1)).isEqualTo(new Route("1","CITY"));
        assertThat(service.route(seed(true,false),1)).isEqualTo(new Route("1","CITY"));
        staff.clear();
        assertThat(service.route(seed(false,false),1)).isEqualTo(new Route(null,"OPERATIONS"));
    }
    @Test void exportNeverContainsStreetPhoneOrFormula(){
        assertThat(ReviewCaseService.redact("杭州某店 1234567")).isEqualTo("杭***");
        assertThat(ReviewCaseService.redact("=1+1")).isEqualTo("***");
        assertThat(ReviewCaseService.redact(null)).isEqualTo("***");
        assertThat(ReviewCaseService.category("REPLACED")).isEqualTo("EXCLUDED");
    }
    private Item item(){return new Item(UUID.randomUUID(),"a".repeat(64),Action.NOT_PERSON,null,null,null,null,null,null);}
    private Command batch(List<Item> items){return new Command("ALL",UUID.randomUUID().toString(),"证据不符",items,null);}
    @Test void boundBatchAndNoUnpreviewedWrites(){
        var items=new ArrayList<Item>();
        for(int i=0;i<50;i++)items.add(item());
        ReviewCaseService.validate(batch(items),null,true);
        assertThatThrownBy(()->ReviewCaseService.validate(batch(items),null,false)).isInstanceOf(RequestValidationException.class);
        items.add(item());
        assertThatThrownBy(()->ReviewCaseService.validate(batch(items),null,true)).isInstanceOf(RequestValidationException.class);
        var item=item();
        assertThatThrownBy(()->ReviewCaseService.validate(batch(List.of(item,item)),null,true)).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(()->ReviewCaseService.validate(batch(List.of(item)),UUID.randomUUID(),false)).isInstanceOf(RequestValidationException.class);
    }
}
