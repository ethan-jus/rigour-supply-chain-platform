package com.rigour.merchant.application.service;

import com.rigour.merchant.api.v1.model.WecomModels.*;
import com.rigour.merchant.api.v1.model.WecomCustomer;
import com.rigour.merchant.application.port.out.WecomStore;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.shared.core.time.WorkbenchHistory;
import java.time.format.DateTimeParseException;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class WecomService {
    private final StorePoolService pools; private final WecomStore store; private final Clock clock;
    private final WecomCustomerService customers;
    private final WecomStoreLinkService links;
    public WecomService(StorePoolService pools,WecomStore store,Clock clock){this(pools,store,clock,null,null);}
    public WecomService(StorePoolService pools,WecomStore store,Clock clock,WecomCustomerService customers){
        this(pools,store,clock,customers,null);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public WecomService(StorePoolService pools,WecomStore store,Clock clock,WecomCustomerService customers,
                        WecomStoreLinkService links){
        this.pools=pools;this.store=store;this.clock=clock;this.customers=customers;this.links=links;
    }
    private StoreScope scope(String view){
        if(!Set.of("MINE","ALL").contains(Objects.toString(view,"")))bad("企微视图无效");
        var s=pools.scope("MINE".equals(view)?"crm:pool:private-read":"crm:store:manage");
        if("MINE".equals(view)&&s.access().employeeId()==null)bad("当前账号未关联员工");
        // Unlinked customers have no geographic owner. Company overview requires company-wide access.
        if("ALL".equals(view)&&(s.access().personalLimitEnabled()||s.access().grants().stream().noneMatch(g->g.national()&&"ALL".equals(g.ownerScope()))))
            throw new AuthorizationDeniedException("wecom-company-scope");
        return s;
    }
    public StoreSummary storeSummary(String id,String view){
        if(!id(id))bad("门店标识无效");
        if(!Set.of("ALL","TEAM","MINE").contains(Objects.toString(view,"")))
            throw new AuthorizationDeniedException("store-contact-private-access");
        return pools.contactRead(id,view,scope->store.storeSummary(scope,id));
    }
    private WecomStore.Period period(String from,String to) {
        if(from==null || to==null || from.length()!=10 || to.length()!=10)bad("请填写完整的企微统计日期");
        try {
            var start=LocalDate.parse(from);
            var end=LocalDate.parse(to);
            WorkbenchHistory.at(clock).requireRange(start,end);
            return new WecomStore.Period(start,end);
        } catch(DateTimeParseException e) {
            throw new RequestValidationException("企微统计日期无效");
        }
    }
    public Summary summary(String view){ return summary(view,null,null); }
    public Summary summary(String view,String from,String to){
        var rights=scope(view);
        var now=clock.instant();
        var month=now.atZone(WorkbenchHistory.ZONE).withDayOfMonth(1).toLocalDate()
                .atStartOfDay(WorkbenchHistory.ZONE).toInstant();
        var range=from==null && to==null ? null : period(from,to);
        return store.summary(rights,"MINE".equals(view),month,now,range);
    }
    public Page query(ContactQuery q){
        if(q==null || !Set.of("ALL","PENDING","LINKED","ADDED").contains(Objects.toString(q.filter(),""))
                || !DirectoryPaging.valid(null,q.size(),q.cursor()))
            bad("企微筛选条件无效");
        var keyword=Objects.toString(q.keyword(),"").strip();
        if(keyword.length()>64 || keyword.codePoints().anyMatch(Character::isISOControl))bad("企微搜索关键词无效");
        var search=new WecomStore.Search(q.filter(),keyword,period(q.from(),q.to()));
        var mine=scope("MINE");
        if(customers!=null && customers.supportsPersonalDirectory() && mine.access().permissions().containsAll(
                Set.of(WecomCustomer.READ,"crm:store:wecom-status","crm:store:wecom-identity","crm:person:read"))){
            boolean period="ADDED".equals(q.filter());
            String link=Set.of("PENDING","LINKED").contains(q.filter())?q.filter():null;
            // Use the CRM directory itself, including its field grants, note masking, signed cursor and recheck.
            var query=new WecomCustomer.Query("MINE",keyword,link,"SALES",null,
                    period?q.from():null,period?search.period().to().plusDays(1).toString():null,
                    q.cursor()==null || q.cursor().isBlank()?null:q.cursor(),q.size());
            var page=customers.read(query,null);
            var result=store.project(mine,search,page);
            return links==null?result:links.includeStoreLinks(mine,result);
        }
        if(q.cursor()!=null && !q.cursor().isEmpty() && !id(q.cursor()))bad("企微分页参数无效");
        return store.list(mine,true,search,q.cursor(),q.size());
    }
    public Page list(String view,boolean pending,String cursor,int size){
        if(size<1||size>100||cursor!=null&&!cursor.isBlank()&&!id(cursor))bad("企微分页参数无效");
        return store.list(scope(view),"MINE".equals(view),pending,cursor,size);
    }
    public void accept(Snapshot c){
        if(c==null)bad("同步参数不能为空");
        var caller=AuthorizationContext.requireCurrent();
        if(!"SERVICE".equals(caller.principalScope())||caller.tenantId()==null||!caller.tenantId().toString().equals(c.tenantId()))throw new AuthorizationDeniedException("crm:wecom:source-write");
        AuthorizationContext.requirePermission("crm:wecom:source-write");
        text(c.identityScope(),192);text(c.employeeId(),64);text(c.employeeName(),100);
        if(c.sequence()<1||!c.complete()||c.observedAt()==null||c.observedAt().isAfter(clock.instant().plusSeconds(30))||c.customers()==null||c.customers().size()>10000)bad("需要完整且有效的官方关系快照");
        var seen=new HashSet<String>();
        for(var f:c.customers()){
            if(f==null)bad("客户资料不能为空");text(f.externalUserId(),192);text(f.name(),100);
            if(!seen.add(f.externalUserId())||f.addedAt()==null||f.addedAt().isAfter(c.observedAt())||!Set.of("NEW","BASELINE","TRANSFER","RETURN").contains(Objects.toString(f.origin(),"")))bad("企微关系事实无效");
        }
        store.accept(c,clock.instant());
    }
    private static boolean id(String v){return v!=null&&v.matches("[1-9][0-9]{0,18}");}
    private static void text(String v,int n){if(v==null||v.isBlank()||v.length()>n)bad("必填字段为空或过长");}
    private static void bad(String m){throw new RequestValidationException(m);}
}
