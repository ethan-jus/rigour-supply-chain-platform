package com.rigour.integration.application.service.wecom;

import static com.rigour.integration.api.v1.model.WecomSnapshot.*;
import static com.rigour.integration.application.service.wecom.SnapshotJournal.*;
import com.rigour.integration.api.v1.model.WecomDelta.CustomerFactV2;
import com.rigour.integration.api.v1.model.WecomDelivery;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.integration.application.service.wecom.ScopeModels.Failure;
import com.rigour.shared.context.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class SnapshotSync {
    public interface Source {Session connect(Domain d,String user);}
    public interface Session {
        String roster();
        Listing page(String cursor);
        CustomerFactV2 read(String external);
    }
    public interface Sink {Reply send(Call call);}
    private final SnapshotJournal journal;
    private final DeltaStore versions;
    private final DeltaSync delta;
    private final Source source;
    private final Sink sink;
    private final ScopeConfig scopes;
    private final EventConfig config;
    private final Set<String> scheduled,manual,staging,apply,coverage;
    private final Set<String> running=ConcurrentHashMap.newKeySet();
    private final Map<String,Long> backoff=new ConcurrentHashMap<>();
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(SnapshotSync.class);
    public SnapshotSync(SnapshotJournal journal,DeltaStore versions,DeltaSync delta,Source source,Sink sink,
            ScopeConfig scopes,EventConfig config,@Value("${rigour.wecom.snapshot-scheduled:}") Set<String> scheduled,
            @Value("${rigour.wecom.snapshot-manual:}") Set<String> manual,
            @Value("${rigour.wecom.snapshot-stage:}") Set<String> staging,
            @Value("${rigour.wecom.snapshot-apply:}") Set<String> apply,
            @Value("${rigour.wecom.snapshot-coverage:}") Set<String> coverage){
        this.journal=journal;this.versions=versions;this.delta=delta;this.source=source;this.sink=sink;
        this.scopes=scopes;this.config=config;this.scheduled=scheduled;this.manual=manual;
        this.staging=staging;this.apply=apply;this.coverage=coverage;
    }
    private String domain(Domain d){
        return d.tenant()+"/"+WecomDelivery.fenceKey(d.corpId(),d.agentId(),d.scopeId(),d.identityScope());
    }
    @Scheduled(cron="${rigour.wecom.snapshot-cron:-}",zone="Asia/Shanghai")
    public void lowPeak(){
        var apps=new HashSet<String>();
        for(var d:scopes.getDomains())if(scheduled.contains(domain(d)) && !apps.contains(app(d))
                && submit(d,"SCHEDULED"))apps.add(app(d));
    }
    public boolean manual(String scope){
        var a=AuthorizationContext.requireCurrent();
        String permission="integration:wecom:snapshot-run";
        if("SERVICE".equals(a.principalScope()) && a.permissions().contains(permission) && a.tenantId()!=null
                && UUID.nameUUIDFromBytes("service:rigour-merchant-crm-service".getBytes(StandardCharsets.UTF_8)).equals(a.principalId()))
            for(var d:scopes.getDomains())if(d.tenantId().equals(a.tenantId()) && d.scopeId().equals(scope)
                    && manual.contains(domain(d)))return submit(d,"MANUAL");
        throw new AuthorizationDeniedException(permission);
    }
    private String app(Domain d){return ScopeConfig.hash(List.of(d.tenant(),d.corpId(),d.agentId()));}
    private boolean ready(Domain d){
        return staging.contains(domain(d)) && d.callbackReady() && config.isEnabled() && config.isConsume()
                && config.isNotifyCrm() && scopes.isDownstreamEnabled() && delta.enabled(d);
    }
    private boolean submit(Domain d,String mode){
        String key=app(d);
        if(!ready(d) || backoff.getOrDefault(key,0L)>System.currentTimeMillis() || !running.add(key))return false;
        Thread.startVirtualThread(()->{
            try{
                var domains="MANUAL".equals(mode)?List.of(d):scopes.getDomains().stream()
                        .filter(v->key.equals(app(v)) && scheduled.contains(domain(v)) && ready(v)).toList();
                for(var target:domains)for(var staff:journal.staff(target)){
                    try{sync(target,staff,mode);}
                    catch(Failure denied){
                        if(Set.of("RATE_LIMIT","RETRY_EXHAUSTED").contains(denied.getMessage())){
                            backoff.put(key,System.currentTimeMillis()+60000);return;
                        }
                        LOG.warn("企微存量核对未完成");
                    }
                }
            }catch(RuntimeException unavailable){LOG.warn("企微存量任务待恢复");}
            finally{running.remove(key);}
        });
        return true;
    }
    private static void waitForEvents(long millis){
        try{Thread.sleep(millis);}
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new Failure("INTERRUPTED");}
    }
    private <T> T read(Run r,Supplier<T> fn){
        for(int attempt=0;;attempt++){
            journal.renew(r);
            try{return fn.get();}
            catch(Failure f){
                if(attempt>=2 || !"WECOM_UNAVAILABLE".equals(f.getMessage()))throw f;
                waitForEvents(500L<<attempt);
            }
        }
    }
    private Reply send(Run r,Step step,Page page,Seal seal,int number){
        for(int attempt=0;;attempt++){
            journal.renew(r);
            var c=new Call(r,step,page,seal,number,System.currentTimeMillis()+30000);
            try{return sink.send(c);}
            catch(RuntimeException lost){
                if(attempt>=2)throw new Failure("CRM_UNCONFIRMED");
                waitForEvents(250L<<attempt);
                if(step==Step.APPLY || step==Step.COMPLETE){
                    journal.renew(r);
                    try{
                        var status=sink.send(new Call(r,Step.STATUS,null,seal,number,System.currentTimeMillis()+30000));
                        if(step==Step.APPLY?status.proof()!=null:"COMPLETE".equals(status.state()))return status;
                    }catch(RuntimeException retry){continue;}
                }
            }
        }
    }
    private SortedMap<String,String> collect(Session api,Run r,int pass,String key){
        var found=new TreeMap<String,String>();var seen=new HashSet<String>();
        String cursor="";
        do{
            String current=cursor;
            if(!seen.add(current) || seen.size()>10000)throw new Failure("CURSOR_LOOP");
            var page=read(r,()->api.page(current));
            if(!current.equals(page.cursor()) || page.ids().isEmpty() && (!current.isEmpty() || !page.next().isEmpty()))
                throw new Failure("BAD_LIST");
            for(String id:page.ids())if(found.put(hash(List.of(r.subject().identityScope(),id)),id)!=null)
                throw new Failure("DUPLICATE");
            journal.list(r,pass,seen.size(),page,key);
            cursor=page.next();
        }while(!cursor.isEmpty());
        return found;
    }
    static Removal removal(Gap gap,long addedAt,Instant now){
        if(gap==null || !gap.deletion() || gap.ambiguous() || gap.time()<=addedAt || gap.time()>=now.getEpochSecond())
            throw new Failure("MISSING_UNVERIFIED");
        return new Removal(addedAt,gap.time(),gap.sequence(),gap.digest());
    }
    void sync(Domain d,Staff staff,String mode){
        if(!delta.allowed(d,staff.request()))throw new Failure("REVOKED");
        var r=journal.start(d,staff,mode);
        String key=config.getRoutes().stream().filter(route->route.owns(d)).findFirst().orElseThrow().wrappingVersion();
        try{
            var api=source.connect(d,r.subject().userid());
            String roster=read(r,api::roster);
            var begin=send(r,Step.BEGIN,null,null,0);
            var first=collect(api,r,1,key);
            var all=new TreeMap<>(first);
            var gaps=new HashMap<String,Gap>();
            for(var gap:journal.gaps(r)){
                String identity=hash(List.of(d.identityScope(),gap.external()));
                all.put(identity,gap.external());gaps.put(identity,gap);
            }
            var prior=new HashMap<String,Long>();
            for(var p:begin.prior()){
                prior.put(p.identity(),p.addedAt());
                if(!all.containsKey(p.identity()))throw new Failure("MISSING_UNVERIFIED");
            }
            if(first.size()*2<prior.size() || first.isEmpty() && !all.isEmpty())throw new Failure("ABNORMAL_DROP");
            int count=0;String root=hash(r);
            for(var entry:all.entrySet()){
                var id=entry.getKey();var external=entry.getValue();var gap=gaps.get(id);
                var stamp=versions.before(d,external);
                CustomerFactV2 fact=null;Removal deletion=null;
                try{fact=read(r,()->api.read(external));}
                catch(Failure e){
                    if(first.containsKey(id) || !"RELATION_UNKNOWN".equals(e.getMessage()))throw e;
                    deletion=removal(gap,prior.getOrDefault(id,0L),Instant.now());
                }
                if(fact!=null && (!first.containsKey(id) || !external.equals(fact.externalUserId())
                        || gap!=null && gap.deletion() && fact.addedAt().getEpochSecond()<=gap.time()))
                    throw new Failure("DETAIL_DRIFT");
                var item=new Item(external,stamp.version()+1,stamp.arrivals(),Instant.ofEpochMilli(System.currentTimeMillis()),fact,deletion);
                var page=new Page(++count,root,item);
                journal.freeze(r,page,stamp,key);
                root=hash(page);
                var staged=send(r,Step.PAGE,page,null,count);
                if(staged.count()!=count || !root.equals(staged.root()))throw new Failure("PAGE_MISMATCH");
            }
            if(!first.equals(collect(api,r,2,key)))throw new Failure("LIST_DRIFT");
            if(!roster.equals(read(r,api::roster)) || !delta.allowed(d,r.subject()))throw new Failure("REVOKED");
            var seal=journal.seal(r,hash(first.keySet()));
            if(!root.equals(seal.root()) || count!=seal.count())throw new Failure("PAGE_MISMATCH");
            check(send(r,Step.SEAL,null,seal,0),seal,"SEALED");
            if(!apply.contains(r.domain()))throw new Failure("STAGE_ONLY");
            for(int i=1;i<=count;i++){
                var page=journal.load(r,i);
                if(page.item().removal()!=null){
                    try{
                        read(r,()->api.read(page.item().external()));
                        throw new Failure("DETAIL_DRIFT");
                    }catch(Failure missing){
                        if(!"RELATION_UNKNOWN".equals(missing.getMessage()))throw missing;
                    }
                    journal.load(r,i);
                }
                var result=send(r,Step.APPLY,null,seal,i);
                if(!hash(page).equals(result.proof().appliedDigest()))throw new Failure("RECEIPT_MISMATCH");
                journal.record(r,i,result.proof());
            }
            if(!coverage.contains(r.domain()))throw new Failure("COVERAGE_OFF");
            for(int i=0;!journal.replay(r,seal);i++){
                if(i>=10)throw new Failure("REPLAY_PENDING");
                waitForEvents(1000);
            }
            check(send(r,Step.COMPLETE,null,seal,0),seal,"COMPLETE");
            journal.complete(r);
        }catch(RuntimeException failed){
            String code=failed instanceof Failure?failed.getMessage():"UNAVAILABLE";
            journal.stop(r,code);
            throw new Failure(code);
        }
    }
    private static void check(Reply reply,Seal seal,String state){
        if(!state.equals(reply.state()) || !seal.root().equals(reply.root()) || seal.count()!=reply.count())
            throw new Failure("BATCH_MISMATCH");
    }
}
