package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.StoreReminders.*;
import static java.time.temporal.ChronoUnit.*;
import static org.assertj.core.api.Assertions.*;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.rigour.merchant.application.port.out.StoreReminderStore.*;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;

class JdbcStoreReminderStoreTest {
    static JdbcStoreReminderStore repo;
    static final Instant T=Instant.parse("2026-12-31T06:12:03.456789Z");
    static final Rules RULES=new Rules(24,3,60,24);
    JdbcStorePoolStoreTest f;
    StoreScope read,write;
    @BeforeAll static void setup(){
        JdbcStorePoolStoreTest.setup();
        repo=new JdbcStoreReminderStore(JdbcStorePoolStoreTest.jdbc);
    }
    @AfterAll static void stop(){ JdbcStorePoolStoreTest.stopContainer(); }
    @BeforeEach void init(){
        f=new JdbcStorePoolStoreTest();f.tenant();
        read=f.hangzhou("crm:pool:private-read","2");
        write=f.hangzhou("crm:store:visit-write","2");
    }
    String claim(String name,String area,String owner,Instant start){
        var id=f.create(area,name);
        f.claim(id,f.national("crm:pool:claim",owner));
        f.jdbc.update("UPDATE crm_store_ownership SET started_at=?,deadline_at=? WHERE tenant_id=? AND store_id=?",
                Timestamp.from(start),Timestamp.from(T.plus(5,DAYS)),f.tenant,id);
        return id;
    }
    String mine(String name){ return claim(name,"330105","2",T.minus(90,DAYS)); }
    String ownership(String id){
        return f.jdbc.queryForObject("SELECT current_ownership_id FROM crm_store_summary WHERE tenant_id=? AND store_id=?",
                String.class,f.tenant,id);
    }
    long visit(String id,Instant when){
        long v=IdWorker.getId();
        var at=Timestamp.from(when);
        f.jdbc.update("""
                INSERT INTO crm_visit(id,tenant_id,created_at,updated_at,created_by,updated_by,store_id,ownership_id,
                salesperson_id,status_code,visited_at,accepted_at,checkin_accepted_at,submitted_at,checked_out_at,
                checkin_longitude,checkin_latitude,checkin_coordinate_system,distance_meters,store_snapshot,validation_policy_version,request_id)
                VALUES(?,?,NOW(6),NOW(6),'test','test',?,?,2,'SUBMITTED',?,?,?,?,?,120,30,'GCJ02',0,'{}','test',?)
                """,v,f.tenant,id,ownership(id),at,at,at,at,at,UUID.randomUUID().toString());
        return v;
    }
    void order(String id,Instant at){
        f.jdbc.update("""
                UPDATE crm_store_summary SET first_cooperated_at=?,last_order_at=?,cooperation_status='COOPERATED',
                order_synced_at=? WHERE tenant_id=? AND store_id=?
                """,Timestamp.from(at),Timestamp.from(at),Timestamp.from(T),f.tenant,id);
    }
    String sold(String name){
        var id=mine(name);
        visit(id,T.minus(65,DAYS));
        order(id,T.minus(60,DAYS));
        return id;
    }
    Summary summary(Instant now){return repo.summary(read,RULES,now);}
    Page page(String kind){return repo.page(read,write,RULES,T,kind,null,20);}
    RecordContact command(Item item,String channel){
        return new RecordContact(UUID.randomUUID().toString(),item.ownershipId(),item.kind(),item.baseAt(),channel,"已沟通，门店仍有库存");
    }
    Receipt save(String id,RecordContact c){
        return f.inTx(()->repo.recordContact(read,write,RULES,()->T,id,c));
    }

    @Test void overdueDrillDownCountsOnlyDueClaimsAcrossPagesWithoutOpeningRemoteWrites(){
        String oldest=claim("逾期较久","330105","2",T.minus(28,HOURS));
        String due=claim("刚满二十四小时","330105","2",T.minus(24,HOURS));
        claim("还差一微秒","330105","2",T.minus(24,HOURS).plus(1,MICROS));
        claim("他人逾期","330105","3",T.minus(35,HOURS));
        sold("回访逾期");
        assertThat(summary(T).firstVisit()).isEqualTo(3);
        assertThat(summary(T).overdue()).isEqualTo(2);
        assertThat(page(FIRST).items().stream().filter(Item::overdue).map(Item::id))
                .containsExactly(oldest,due);
        assertThat(repo.page(read,null,RULES,T.minus(1,MICROS),OVERDUE,null,10).total()).isOne();
        var first=repo.page(read,write,RULES,T,OVERDUE,null,1);
        assertThat(first.kind()).isEqualTo(OVERDUE);
        assertThat(first.total()).isEqualTo(summary(T).overdue());
        assertThat(first.nextCursor()).startsWith("OVERDUE-");
        var row=first.items().getFirst();
        assertThat(row.id()).isEqualTo(oldest);
        assertThat(row.kind()).isEqualTo(OVERDUE);
        assertThat(row.overdue()).isTrue();
        assertThat(row.canRecord()).isFalse();
        var next=repo.page(read,null,RULES,T,OVERDUE,new Cursor(row.dueAt(),Long.parseLong(oldest)),1);
        assertThat(next.items()).extracting(Item::id).containsExactly(due);
        assertThat(next.total()).isEqualTo(2);
        assertThat(next.nextCursor()).isNull();
        visit(oldest,T.minus(1,HOURS));
        assertThat(page(OVERDUE).items()).extracting(Item::id).containsExactly(due);
        assertThat(summary(T).overdue()).isOne();
    }

    @Test void firstStartsAtClaimOnlyRealCurrentOwnerVisitCounts(){
        var id=claim("待首访","330105","2",T.minus(24,HOURS));
        assertThat(summary(T.minus(1,MICROS)).firstVisit()).isOne();
        assertThat(summary(T.minus(1,MICROS)).overdue()).isZero();
        assertThat(summary(T).overdue()).isOne();
        var item=page(FIRST).items().getFirst();
        assertThat(item.dueAt()).isEqualTo(T);
        assertThat(item.address()).contains("浙江省","杭州市","拱墅区","测试地址待首访");
        assertThat(item.canRecord()).isFalse();
        assertThatThrownBy(()->save(id,command(item,"PHONE"))).isInstanceOf(StateConflictException.class);
        var v=visit(id,T.minus(2,HOURS));
        for (String reason : List.of("CANCELLED","RISK","WORK_DAY_CUTOFF","PERMISSION_LOST")){
            f.jdbc.update("UPDATE crm_visit SET review_source=? WHERE id=?",reason,v);
            assertThat(summary(T).firstVisit()).isOne();
        }
        f.jdbc.update("UPDATE crm_visit SET review_source=NULL,checked_out_at=NULL WHERE id=?",v);
        assertThat(summary(T).firstVisit()).isOne();
        f.jdbc.update("UPDATE crm_visit SET checked_out_at=submitted_at,salesperson_id=3 WHERE id=?",v);
        assertThat(summary(T).firstVisit()).isOne();
        f.jdbc.update("UPDATE crm_visit SET salesperson_id=2 WHERE id=?",v);
        assertThat(summary(T).firstVisit()).isZero();
        assertThat(summary(T).noOrder()).isZero();
    }
    @Test void notOrderedThreeDaysSnoozesWithExplicitTouchAndSaleImmediatelySupersedes(){
        var id=mine("拜访未成交");
        visit(id,T.minus(3,DAYS));
        assertThat(summary(T.minus(1,MICROS)).noOrder()).isZero();
        assertThat(summary(T).noOrder()).isOne();
        var item=page(NO_ORDER).items().getFirst();
        assertThat(item.canRecord()).isTrue();
        var cmd=command(item,"WECOM");
        var receipt=save(id,cmd);
        assertThat(save(id,cmd)).isEqualTo(receipt);
        assertThatThrownBy(()->save(id,command(item,"PHONE"))).isInstanceOf(StateConflictException.class);
        assertThat(summary(T.plus(3,DAYS).minus(1,MICROS)).noOrder()).isZero();
        assertThat(summary(T.plus(3,DAYS)).noOrder()).isOne();
        assertThat(page(HISTORY).items()).singleElement().satisfies(r->{
            assertThat(r.channel()).isEqualTo("WECOM");
            assertThat(r.note()).isEqualTo(cmd.note());
            assertThat(r.id()).isEqualTo(receipt.id());
            assertThat(r.canRecord()).isFalse();
        });
        order(id,T);
        assertThat(summary(T.plus(3,DAYS)).noOrder()).isZero();
        assertThat(summary(T.plus(3,DAYS)).revisit()).isZero();
    }
    @Test void equalSixtyDaysNewOrderAndVisitMoveOnlyTheRightStore(){
        var a=sold("六十日回访");
        var b=sold("正常补货");
        var c=sold("重新拜访");
        assertThat(summary(T.minus(1,MICROS)).revisit()).isZero();
        assertThat(summary(T).revisit()).isEqualTo(3);
        var oldB=page(REVISIT).items().stream().filter(i->b.equals(i.id())).findFirst().orElseThrow();
        order(b,T.minus(1,DAYS));
        assertThatThrownBy(()->save(b,command(oldB,"WECOM"))).isInstanceOf(StateConflictException.class);
        visit(c,T.minus(2,HOURS));
        assertThat(summary(T).revisit()).isOne();
        var item=page(REVISIT).items().getFirst();
        assertThat(item.storeId()).isEqualTo(a);
        var deadline=item.deadlineAt();
        var cmd=command(item,"PHONE");
        save(a,cmd);
        assertThat(summary(T).revisit()).isZero();
        assertThat(page(HISTORY).items().getFirst().channel()).isEqualTo("PHONE");
        var changed=new RecordContact(cmd.requestId(),cmd.ownershipId(),cmd.kind(),cmd.baseAt(),cmd.channel(),"别的结果");
        assertThatThrownBy(()->save(a,changed)).isInstanceOf(StateConflictException.class);
        assertThat(f.jdbc.queryForObject("SELECT deadline_at FROM crm_store_ownership WHERE tenant_id=? AND id=?",
                Timestamp.class,f.tenant,ownership(a)).toInstant()).isEqualTo(deadline);
    }
    @Test void imminentPoolReturnIsSeparateAndDoesNotIncrementTheSixtyDayTotal(){
        var id=sold("合作临期");
        order(id,T.minus(59,DAYS));
        f.jdbc.update("UPDATE crm_store_ownership SET deadline_at=? WHERE tenant_id=? AND id=?",
                Timestamp.from(T.plus(1,DAYS)),f.tenant,ownership(id));
        assertThat(summary(T.minus(1,MICROS)).expiring()).isZero();
        assertThat(summary(T).expiring()).isOne();
        assertThat(summary(T).revisit()).isZero();
        assertThat(summary(T.plus(1,DAYS)).expiring()).isZero();
        assertThat(summary(T.plus(1,DAYS)).revisit()).isOne();
        save(id,command(page(EXPIRING).items().getFirst(),"WECOM"));
        assertThat(summary(T).expiring()).isZero();
        assertThat(summary(T.plus(1,DAYS)).revisit()).isZero();
    }
    @Test void historicOrUnverifiedSaleIsNotLabeledNeverOrdered(){
        String past=mine("确认历史合作");
        visit(past,T.minus(3,DAYS));
        f.jdbc.update("UPDATE crm_store_master SET historical_cooperation_confirmed=1 WHERE tenant_id=? AND id=?",f.tenant,past);
        String other=mine("订单同步中");
        visit(other,T.minus(5,DAYS));
        f.jdbc.update("UPDATE crm_store_ownership SET hold_reason='SOURCE_UNAVAILABLE' WHERE tenant_id=? AND id=?",f.tenant,ownership(other));
        assertThat(summary(T).noOrder()).isZero();
        order(other,Instant.parse("2025-12-31T16:00:00Z"));
        assertThat(summary(T).revisit()).isZero(); // a later completed visit already exists
        String prior=mine("接手已成交门店");
        f.jdbc.update("UPDATE crm_store_ownership SET acquire_type='TRANSFER' WHERE tenant_id=? AND id=?",f.tenant,ownership(prior));
        order(prior,Instant.parse("2025-12-31T15:59:59.999999Z"));
        assertThat(summary(T).revisit()).isZero();
        order(prior,Instant.parse("2025-12-31T16:00:00Z"));
        assertThat(summary(T).revisit()).isOne();
    }
    @Test void privateScopeSurvivesNationalGrantAndChangingOwnershipBlocksStaleWriteAndReplay(){
        var mine=sold("授权门店");
        claim("其他销售","330105","3",T.minus(1,DAYS));
        claim("不同区域","330203","2",T.minus(1,DAYS));
        assertThat(summary(T).firstVisit()).isZero();
        assertThat(repo.summary(f.national("crm:pool:private-read","2"),RULES,T).firstVisit()).isOne();
        assertThat(repo.page(read,null,RULES,T,REVISIT,null,20).items().getFirst().canRecord()).isFalse();
        var item=page(REVISIT).items().getFirst();
        var cmd=command(item,"PHONE");
        var restricted=f.scope("crm:store:visit-write","2",List.of(f.self("330200")),false,List.of(),Map.of());
        assertThatThrownBy(()->f.inTx(()->repo.recordContact(read,restricted,RULES,()->T,mine,cmd)))
                .isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->save(mine,new RecordContact(cmd.requestId(),"42",cmd.kind(),cmd.baseAt(),"PHONE","确认")))
                .isInstanceOf(StateConflictException.class);
        save(mine,cmd);
        f.jdbc.update("UPDATE crm_store_ownership SET ended_at=?,end_reason='TRANSFER' WHERE tenant_id=? AND id=?",Timestamp.from(T),f.tenant,item.ownershipId());
        assertThat(page(HISTORY).items()).isEmpty();
        assertThatThrownBy(()->save(mine,cmd)).isInstanceOf(StateConflictException.class);
    }
    @Test void keysetTiesAndResolutionBeforeSecondPageNeverSkipOrDuplicate(){
        for(String name:List.of("甲店","乙店","丙店")) sold(name);
        var first=repo.page(read,write,RULES,T,REVISIT,null,1);
        var a=first.items().getFirst();
        assertThat(first.total()).isEqualTo(3);
        assertThat(first.nextCursor()).isEqualTo(REVISIT+"-"+T.getEpochSecond()+"-456789-"+a.storeId());
        save(a.id(),command(a,"PHONE"));
        var rest=repo.page(read,write,RULES,T,REVISIT,new Cursor(T,Long.parseLong(a.id())),2);
        assertThat(rest.total()).isEqualTo(2);
        assertThat(rest.items()).hasSize(2).extracting(Item::id).doesNotContain(a.id()).doesNotHaveDuplicates();
        assertThat(rest.nextCursor()).isNull();
        for(Item item:rest.items()) save(item.id(),command(item,"WECOM"));
        var newer=repo.page(read,null,RULES,T,HISTORY,null,1);
        var latest=newer.items().getFirst();
        var earlier=repo.page(read,null,RULES,T,HISTORY,new Cursor(T,Long.parseLong(latest.id())),2);
        assertThat(earlier.items()).hasSize(2).extracting(Item::id).doesNotContain(latest.id());
    }
    @Test void waitingRequestCannotIgnoreALaterContactThatWonTheStoreLock() throws Exception {
        var id=sold("同一回访分开提交");
        var item=page(REVISIT).items().getFirst();
        var first=command(item,"WECOM");
        var other=command(item,"PHONE");
        var winnerTime=T.plusMillis(2);
        var committedCutoff=T.plusMillis(3);
        var clock=new java.util.concurrent.atomic.AtomicReference<>(T);
        var written=new CompletableFuture<Void>();
        var started=new CompletableFuture<Void>();
        try(var executor=Executors.newFixedThreadPool(2)){
            var winner=executor.submit(()->f.inTx(()->{
                var receipt=repo.recordContact(read,write,RULES,()->winnerTime,id,first);
                written.complete(null);
                started.orTimeout(10,TimeUnit.SECONDS).join();
                clock.set(committedCutoff);
                return receipt;
            }));
            written.get(10,TimeUnit.SECONDS);
            var waiting=executor.submit(()->f.inTx(()->{
                started.complete(null);
                return repo.recordContact(read,write,RULES,clock::get,id,other);
            }));
            assertThat(winner.get(15,TimeUnit.SECONDS).recordedAt()).isEqualTo(winnerTime);
            assertThatThrownBy(()->waiting.get(15,TimeUnit.SECONDS)).hasCauseInstanceOf(StateConflictException.class);
        }
        assertThat(repo.page(read,null,RULES,committedCutoff,HISTORY,null,20).items())
                .singleElement().extracting(Item::channel).isEqualTo("WECOM");
    }
    @Test void concurrentRetriesWriteOnlyOneRecord() throws Exception {
        var id=sold("并发重试");
        var cmd=command(page(REVISIT).items().getFirst(),"PHONE");
        var start=new CountDownLatch(1);
        try(var executor=Executors.newFixedThreadPool(2)){
            Callable<Receipt> request=()->{start.await();return save(id,cmd);};
            var one=executor.submit(request);
            var two=executor.submit(request);
            start.countDown();
            assertThat(one.get(15,TimeUnit.SECONDS)).isEqualTo(two.get(15,TimeUnit.SECONDS));
        }
        assertThat(page(HISTORY).total()).isOne();
    }
}
