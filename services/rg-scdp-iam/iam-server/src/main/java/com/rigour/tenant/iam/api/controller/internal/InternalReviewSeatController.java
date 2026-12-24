package com.rigour.tenant.iam.api.controller.internal;

import static com.rigour.tenant.iam.api.v1.model.ReviewRoute.*;
import com.rigour.shared.context.*;
import com.rigour.tenant.iam.application.service.settings.StoreAccessService;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.*;

@RestController
public class InternalReviewSeatController {
    private final StoreAccessService service;
    private final Environment env;
    public InternalReviewSeatController(StoreAccessService service,Environment env){this.service=service;this.env=env;}
    @PostMapping(PATH)
    public Seat seat(@RequestBody Request body){
        var a=AuthorizationContext.requireCurrent();
        if(!"SERVICE".equals(a.principalScope()) || !a.permissions().contains(PERMISSION)
                || !UUID.nameUUIDFromBytes(("service:"+CLIENT).getBytes(StandardCharsets.UTF_8)).equals(a.principalId())
                || a.tenantId()==null || body==null || body.query()==null || !a.tenantId().equals(body.query().tenant()))
            throw new AuthorizationDeniedException(PERMISSION);
        String key=env.getRequiredProperty(KEY);
        if(!valid(body,key))throw new AuthorizationDeniedException(PERMISSION);
        var q=body.query();
        var seat=new StoreAccessService.SeatQuery(q.tenant(),q.employee(),q.owner(),q.version(),q.area(),q.mine());
        return reply(q,service.reviewSeat(seat),key);
    }
}
