package com.rigour.sales.application.service;

import static com.rigour.merchant.api.v1.model.WecomScene.*;
import com.rigour.sales.application.port.out.*;
import com.rigour.sales.application.port.out.VisitSceneStore.Staff;
import com.rigour.shared.context.AuthorizationContext;
import com.rigour.shared.core.exception.*;
import java.time.Clock;
import java.util.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class VisitSceneService {
    private final SalesWorkContextService context;
    private final WorkbenchAdmission admission;
    private final VisitSceneStore store;
    private final VisitSceneClient client;
    private final CrmStoreVisitClient crm;
    private final Clock clock;
    public VisitSceneService(SalesWorkContextService context,WorkbenchAdmission admission,VisitSceneStore store,
                             VisitSceneClient client,CrmStoreVisitClient crm,Clock clock){
        this.context=context;this.admission=admission;this.store=store;this.client=client;this.crm=crm;this.clock=clock;
    }
    private static void require(boolean ok){
        if(!ok)throw new StateConflictException("企微授权、候选或拜访已变化，请刷新");
    }
    private Staff staff(Action action){
        AuthorizationContext.requirePermission("sales:visit:own:write");
        AuthorizationContext.requirePermission(switch(action){case SCANS,FRIENDS,SELECT -> READ; default -> SHOW;});
        if(action==Action.SELECT)AuthorizationContext.requirePermission(CONFIRM);
        var a=AuthorizationContext.requireCurrent();
        require("TENANT".equals(a.principalScope()));
        var who=context.resolveIdentity(a,clock.instant());
        admission.checkAction(a.tenantId(),who.profile());
        require(who.profile().hrEmployeeId()!=null);
        return new Staff(a.tenantId().toString(),a.userId().toString(),who.employeeReference(),who.profile().id(),who.profile().employeeCode());
    }
    private String verify(Staff staff,Visit v){
        var c=crm.context(v.store(),v.visit());
        require(v.capture().toString().equals(c.captureRef()) && v.store().equals(c.storeId()) && v.visit().equals(c.visitId())
                && v.ownership().equals(c.ownershipId()) && staff.code().equals(c.employeeCode()) && "IN_PROGRESS".equals(c.status()));
        return c.storeName();
    }
    private record Checked(Staff staff,Call call,Answer answer,String name){}
    private Checked check(UUID capture,Action action,UUID request,UUID scene,String cursor,String identity,UUID candidate){
        var person=staff(action);
        var v=store.current(person,capture,action==Action.CREATE);
        verify(person,v);
        var call=new Call(v,action,request,scene,cursor,identity,candidate,Math.min(v.cutoff(),clock.millis()+25000));
        var a=client.send(call);
        String name=verify(person,v);
        require(person.equals(staff(action)) && v.equals(store.current(person,capture,false)) && a.grant()!=null
                && a.grant().until()>clock.millis() && a.grant().until()<=call.deadline());
        return new Checked(person,call,a,name);
    }
    public Display display(UUID capture,Action action,UUID request,UUID scene){
        require(action!=Action.CREATE || request!=null);
        var checked=check(capture,action,request,scene,null,null,null);
        var a=checked.answer();
        long now=clock.millis();
        boolean active="ACTIVE".equals(a.status());
        if(active)require(a.expires()>now && a.scene()!=null && (action!=Action.IMAGE || scene.equals(a.scene())));
        return new Display(a.scene(),a.status(),a.expires(),now,Math.min(a.grant().until(),active?a.expires():Long.MAX_VALUE),
                active && action==Action.IMAGE?a.image():null,checked.staff().code(),checked.name(),
                "RATE_LIMIT".equals(a.status())?1:"CREATING".equals(a.status())?3:0);
    }
    private Page page(Checked checked){
        var result=client.lookup(new Lookup(checked.call(),checked.answer()));
        var v=checked.call().visit();
        verify(checked.staff(),v);
        require(v.equals(store.current(checked.staff(),v.capture(),false)) && result.until()>clock.millis()
                && result.until()<=checked.answer().grant().until());
        return result;
    }
    public Choices list(UUID capture,String source,String cursor){
        require("FRIENDS".equals(source)||"SCANS".equals(source));
        if(cursor!=null)require("FRIENDS".equals(source)?cursor.matches("[1-9][0-9]{0,18}"):
                cursor.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"));
        var result=page(check(capture,Action.valueOf(source),null,null,cursor,null,null));
        return new Choices(result.rows(),result.next(),clock.millis(),result.until());
    }
    public Selected select(UUID capture,Selection cmd){
        require(cmd!=null && cmd.requestId()!=null && cmd.version()!=null && cmd.version().matches("[a-f0-9]{64}")
                && cmd.identity()!=null && cmd.identity().matches("[1-9][0-9]{0,18}"));
        var checked=check(capture,Action.SELECT,cmd.requestId(),null,null,cmd.identity(),cmd.candidate());
        var result=page(checked);
        require(result.rows().size()==1);
        var row=result.rows().getFirst();
        require(cmd.identity().equals(row.identity()) && cmd.version().equals(row.version()) && Objects.equals(cmd.candidate(),row.candidate()));
        var fresh=client.send(checked.call());
        var g=checked.answer().grant();
        var h=fresh.grant();
        require(g.generation()==h.generation() && g.binding()==h.binding() && g.scope().equals(h.scope())
                && g.accountHash().equals(h.accountHash()) && fresh.signals().equals(checked.answer().signals()));
        verify(checked.staff(),checked.call().visit());
        return store.select(checked.staff(),checked.call(),h,row,result.until());
    }
    @Scheduled(fixedDelayString="${rigour.sales.scene-delay-ms:5000}")
    public void notifyEnds(){
        for(var v:store.ended())try{
            var result=client.send(new Call(v,Action.END,null,null,null,null,null,clock.millis()+25000));
            if("CLOSED".equals(result.status()))store.acknowledged(v);
        }catch(RuntimeException unavailable){
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("场景码失效通知待重试");
        }
    }
}
