package com.rigour.merchant.application.service;
import com.rigour.merchant.api.v1.model.StoreVisitVerificationModels.*;
import com.rigour.merchant.application.port.out.StoreVisitVerificationStore;
import com.rigour.shared.core.exception.RequestValidationException;
import java.time.Clock;
import org.springframework.stereotype.Service;

@Service
public class StoreVisitVerificationService {
    private static final String HISTORY = "crm:store:history-read";
    private static final String WRITE = "crm:store:visit-write";
    private final StorePoolService pools;private final StoreVisitVerificationStore store;private final Clock clock;
    public StoreVisitVerificationService(StorePoolService pools,StoreVisitVerificationStore store,Clock clock){this.pools=pools;this.store=store;this.clock=clock;}
    public Verification read(String id,String visit){
        var scope=pools.scope(HISTORY);
        boolean own=store.belongsTo(scope,id,visit);
        if(!own)scope=pools.scopeForStore(HISTORY,id);
        var result=store.read(scope,id,visit);
        // 查询使用 IAM 的当前权限快照。可看历史不等于可以代表本人提交申诉。
        if(!result.canAppeal() || (own && scope.access().permissions().contains(WRITE)))return result;
        return new Verification(result.visitId(),result.state(),result.reason(),result.revision(),
                false,result.appeals(),result.pendingReview(),result.visitResult());
    }
    public Verification appeal(String id,String visit,AppealCommand c){
        if(c==null||c.reason()==null||c.reason().isBlank()||c.reason().length()>2000||c.requestId()==null||!c.requestId().matches("[A-Za-z0-9_-]{16,64}"))
            throw new RequestValidationException("请填写申诉原因，最多 2000 字");
        return store.appeal(pools.scope(WRITE),id,visit,c,clock.instant());
    }
    public void startVoiceReview(java.util.UUID capture) {
        com.rigour.shared.context.AuthorizationContext.requirePermission("sales:risk:read");
        store.startVoiceReview(pools.scope("crm:store:visit-review"), capture, clock.instant());
    }
    public Queue queue(String status,int page,int size){
        if(!java.util.Set.of("PENDING","RESOLVED").contains(status)||page<1||size<1||size>100)throw new RequestValidationException("申诉查询参数无效");
        return store.queue(pools.scope("crm:store:visit-review"),status,page,size);
    }
}
