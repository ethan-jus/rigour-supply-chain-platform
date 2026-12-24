package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.MatchCorrection.*;
import static org.assertj.core.api.Assertions.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CorrectionServiceTest {
    private Change change(Kind kind,String store,String person,Long end,UUID undo){
        return new Change(UUID.randomUUID(),"a".repeat(16),"9","b".repeat(64),kind,store,person,10,end,undo,"核对");
    }
    @Test void rejectsCrossKindTargetsInvertedIntervalsAndEditableUndo(){
        CorrectionService.validate(change(Kind.STORE,"2",null,null,null));
        CorrectionService.validate(change(Kind.PERSON,null,"8",100L,null));
        CorrectionService.validate(change(Kind.BRANCH,null,null,null,UUID.randomUUID()));
        for(var bad:java.util.List.of(change(Kind.TIME,"2",null,null,null),change(Kind.PERSON,"2","3",null,null),
                change(Kind.STORE,"9",null,null,null),change(Kind.TIME,null,null,10L,null),
                change(Kind.BRANCH,"3",null,null,UUID.randomUUID())))
            assertThatThrownBy(()->CorrectionService.validate(bad)).isInstanceOf(RequestValidationException.class);
    }
}
