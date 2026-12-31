package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory.*;
import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.api.v1.model.StoreContactModels.Create;
import com.rigour.merchant.api.v1.model.WecomStoreLink.*;
import com.rigour.merchant.application.port.out.WecomStoreLinkStore.Rights;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;

class JdbcWecomStoreLinkStoreTest {
    static JdbcStoreContactStore contacts;
    static JdbcWecomStoreLinkStore links;
    JdbcStorePoolStoreTest f;
    DirectoryImport importer;
    String own,other,identity;
    final Instant now=Instant.now().minusSeconds(5);
    final String secret=Base64.getEncoder().encodeToString(new byte[32]);

    @BeforeAll static void setup(){
        JdbcStorePoolStoreTest.setup();
        contacts=new JdbcStoreContactStore(JdbcStorePoolStoreTest.jdbc,JdbcStorePoolStoreTest.store);
        links=new JdbcWecomStoreLinkStore(JdbcStorePoolStoreTest.jdbc,JdbcStorePoolStoreTest.store,contacts);
    }
    @AfterAll static void stop(){JdbcStorePoolStoreTest.stopContainer();}

    Rights seller(String employee){
        var s=f.hangzhou("crm:store:visit-write",employee);
        return new Rights(s,List.of(s,f.hangzhou("crm:store:library-read",employee)));
    }
    Rights reviewer(String employee){
        var s=f.national("crm:store:manage",employee);
        return new Rights(s,List.of(s,f.national("crm:store:library-read",employee),f.national("crm:match:case-decide",employee)));
    }
    void load(long generation,String employee,String marker){
        var staff=new Account("a","测试销售",employee,"E"+employee,"8","销售部",true,true);
        importer.accept(new Batch(f.tenant,"corp",generation,null,List.of(staff),List.of(
                new Contact("a","customer",now.getEpochSecond()-1000,"官方昵称",null,marker,List.of("类型"),null,1)),List.of()));
    }
    @BeforeEach void init(){
        f=new JdbcStorePoolStoreTest();f.tenant();
        own=f.create("330105","个人门店");other=f.create("330105","第二间门店");
        f.claim(own,f.hangzhou("crm:pool:claim","2"));
        importer=new DirectoryImport(f.jdbc,f.tx,f.tenant,"corp",secret,".");
        load(now.getEpochSecond(),"2","本人备注");
        identity=f.jdbc.queryForObject("SELECT id FROM crm_wecom_identity WHERE tenant_id=?",String.class,f.tenant);
    }
    Target at(String id){return new Target(identity,id);}
    String key(){return UUID.randomUUID().toString();}
    Submit command(Preview p,String request,Choice contact){
        return new Submit(request,identity,p.storeId(),p.mode(),p.version(),"测试姓名","店长","已核实门店地址",contact);
    }
    long count(String table){
        return f.jdbc.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE tenant_id=?",Long.class,f.tenant);
    }
    @Test void directIsAtomicIdempotentScopeCheckedAndDoesNotMoveStoreOrRewriteAddDate(){
        var s=seller("2");
        var before=f.store.detail(s.writer(),own);
        var p=links.preview(s,at(own),now);
        assertThat(p.mode()).isEqualTo("DIRECT");
        assertThat(p.nickname()).isEqualTo("官方昵称");
        assertThat(p.address()).contains("浙江省","杭州市","拱墅区","测试地址个人门店");
        assertThatThrownBy(()->links.preview(seller("3"),at(own),now)).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->links.preview(s,at(own),now.plusSeconds(TTL))).isInstanceOf(StateConflictException.class);
        var command=command(p,key(),null);
        var receipt=f.inTx(()->links.submit(s,command,now));
        assertThat(receipt.state()).isEqualTo("CONFIRMED");
        assertThat(f.inTx(()->links.submit(s,command,now))).isEqualTo(receipt);
        assertThat(links.preview(s,at(own),now).mode()).isEqualTo("LINKED");
        assertThatThrownBy(()->f.inTx(()->links.submit(s,command(p,key(),null),now))).isInstanceOf(StateConflictException.class);
        assertThat(count("crm_match_identity_history")).isOne();
        assertThat(count("crm_match_assignment")).isOne();
        assertThat(count("crm_contact_person")).isOne();
        assertThat(count("crm_store_contact")).isOne();
        assertThat(count("crm_wecom_store_request")).isOne();
        assertThat(f.jdbc.queryForObject("SELECT acquisition FROM crm_wecom_relation WHERE tenant_id=?",Boolean.class,f.tenant)).isFalse();
        assertThat(f.jdbc.queryForObject("SELECT added_at FROM crm_wecom_relation WHERE tenant_id=?",java.sql.Timestamp.class,f.tenant)
                .toInstant().getEpochSecond()).isEqualTo(now.getEpochSecond()-1000);
        assertThat(f.store.detail(s.writer(),own).currentOwnershipId()).isEqualTo(before.currentOwnershipId());
    }
    @Test void reviewerCannotSelfApproveAndCrossStoreReusesOneContactOnlyAfterConfirmation(){
        var s=seller("2");var manager=reviewer("1");
        f.inTx(()->links.submit(s,command(links.preview(s,at(own),now),key(),null),now));
        var p=links.preview(s,at(other),now);
        assertThat(p.mode()).isEqualTo("REVIEW");
        assertThat(p.contacts()).isEmpty();
        var forged=new Submit(key(),identity,other,"DIRECT",p.version(),"测试姓名","店长","本人确认",null);
        assertThatThrownBy(()->f.inTx(()->links.submit(s,forged,now))).isInstanceOf(StateConflictException.class);
        var command=command(p,key(),null);
        var receipt=f.inTx(()->links.submit(s,command,now));
        assertThat(receipt.state()).isEqualTo("PENDING");
        assertThat(links.preview(s,at(other),now).mode()).isEqualTo("PENDING");
        var library=s.scopes().getLast();
        assertThat(links.confirmed(library,List.of(identity)).get(identity)).extracting("id").containsExactly(own);
        assertThat(f.inTx(()->links.submit(s,command,now))).isEqualTo(receipt);
        assertThat(count("crm_store_contact")).isOne();
        assertThat(links.requests(reviewer("2"),true,null,10,null).items()).isEmpty();
        assertThat(links.requests(manager,true,null,10,null).items()).hasSize(1);
        assertThat(links.requests(s,false,null,1,null).nextCursor()).isNotBlank();
        var first=links.requests(s,false,null,1,identity);
        assertThat(first.items()).extracting("id").containsExactly(receipt.id());
        assertThat(first.nextCursor()).isEqualTo(receipt.id());
        var older=links.requests(s,false,first.nextCursor(),1,identity);
        assertThat(older.items()).extracting("storeId").containsExactly(own);
        assertThat(older.nextCursor()).isNull();
        assertThat(links.requests(s,false,null,20,"9223372036854775807").items()).isEmpty();
        assertThat(links.requests(seller("3"),false,null,20,identity).items()).isEmpty();
        assertThatThrownBy(()->links.requests(manager,true,null,10,identity)).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->links.review(reviewer("2"),receipt.id(),now)).isInstanceOf(AuthorizationDeniedException.class);
        var review=links.review(manager,receipt.id(),now);
        var decide=new Decision(key(),review.version(),true,"核对无误",null);
        assertThatThrownBy(()->f.inTx(()->links.decide(reviewer("2"),receipt.id(),decide,now))).isInstanceOf(AuthorizationDeniedException.class);
        var done=f.inTx(()->links.decide(manager,receipt.id(),decide,now));
        assertThat(done.state()).isEqualTo("CONFIRMED");
        assertThat(f.inTx(()->links.decide(manager,receipt.id(),decide,now))).isEqualTo(done);
        assertThat(count("crm_contact_person")).isOne();
        assertThat(count("crm_store_contact")).isEqualTo(2);
        assertThat(count("crm_match_assignment")).isEqualTo(2);
        assertThat(f.store.detail(manager.writer(),other).poolType()).isEqualTo("PUBLIC");
        var confirmed=links.confirmed(library,List.of(identity)).get(identity);
        assertThat(confirmed).extracting("id").containsExactlyInAnyOrder(own,other);
        assertThat(confirmed).allSatisfy(row->{
            assertThat(row.address()).isNotBlank();
            assertThat(row.role()).isEmpty();
        });
        assertThat(links.confirmed(manager.scopes().get(1),List.of(identity))).isEmpty();
        assertThat(links.confirmed(seller("3").scopes().getLast(),List.of(identity))).isEmpty();
        assertThatThrownBy(()->links.confirmed(s.writer(),List.of(identity))).isInstanceOf(AuthorizationDeniedException.class);
        assertThat(links.requests(manager,true,null,10,null).items()).isEmpty();
    }
    @Test void cancellationRejectionAndChangedAddressNeverBind(){
        var s=seller("2");var reviewer=reviewer("1");
        var p=links.preview(s,at(other),now);
        var req=f.inTx(()->links.submit(s,command(p,key(),null),now));
        var library=s.scopes().getLast();
        assertThat(links.pending(library,List.of(identity,"1"))).containsExactly(identity);
        assertThat(links.pending(library,List.of())).isEmpty();
        assertThat(links.pending(library,List.of("1"))).isEmpty();
        assertThat(links.pending(seller("3").scopes().getLast(),List.of(identity))).isEmpty();
        assertThat(links.pending(reviewer.scopes().get(1),List.of(identity))).isEmpty();
        assertThatThrownBy(()->links.pending(s.writer(),List.of(identity))).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(()->f.inTx(()->links.cancel(seller("3"),req.id(),now))).isInstanceOf(AuthorizationDeniedException.class);
        assertThat(f.inTx(()->links.cancel(s,req.id(),now)).state()).isEqualTo("CANCELLED");
        assertThat(links.pending(library,List.of(identity))).isEmpty();
        assertThat(f.inTx(()->links.cancel(s,req.id(),now)).state()).isEqualTo("CANCELLED");
        var another=f.inTx(()->links.submit(s,command(p,key(),null),now));
        var reject=new Decision(key(),null,false,"门店不符",null);
        assertThat(f.inTx(()->links.decide(reviewer,another.id(),reject,now)).state()).isEqualTo("REJECTED");
        var last=f.inTx(()->links.submit(s,command(p,key(),null),now));
        f.jdbc.update("UPDATE crm_store_master SET address='新地址',revision=revision+1 WHERE tenant_id=? AND id=?",f.tenant,other);
        assertThatThrownBy(()->links.review(reviewer,last.id(),now)).isInstanceOf(StateConflictException.class);
        assertThatThrownBy(()->f.inTx(()->links.decide(reviewer,last.id(),new Decision(key(),p.version(),true,"批准",null),now)))
                .isInstanceOf(StateConflictException.class);
        assertThat(count("crm_contact_person")).isZero();
        assertThat(count("crm_store_contact")).isZero();
        assertThat(count("crm_match_assignment")).isZero();
        assertThat(count("crm_match_identity_history")).isZero();
    }
    @Test void sameNameDoesNotAutoBindAndExplicitChoiceRequiresBothCurrentVersions(){
        var s=seller("2");
        var saved=f.inTx(()->contacts.create(s.writer(),own,new Create(key(),"官方昵称","老板",false,null,null),now));
        var p=links.preview(s,at(own),now);
        assertThat(p.contacts()).extracting(Option::id).containsExactly(saved.id());
        assertThat(p.knownPerson()).isFalse();
        var bad=new Choice(saved.id(),saved.personRevision(),saved.revision()+1);
        assertThatThrownBy(()->f.inTx(()->links.submit(s,command(p,key(),bad),now))).isInstanceOf(StateConflictException.class);
        assertThat(count("crm_match_identity_history")).isZero();
        var choose=new Choice(saved.id(),saved.personRevision(),saved.revision());
        var receipt=f.inTx(()->links.submit(s,command(p,key(),choose),now));
        assertThat(receipt.state()).isEqualTo("CONFIRMED");
        assertThat(count("crm_contact_person")).isOne();
        assertThat(contacts.list(s.writer(),own).getFirst().role()).isEqualTo("老板");
    }
    @Test void unchangedSyncIsSafeButSubsequentProfileChangeInvalidatesConfirmation(){
        var s=seller("2");
        var p=links.preview(s,at(own),now);
        load(now.getEpochSecond()+1,"2","本人备注");
        assertThat(links.preview(s,at(own),now.plusSeconds(1)).version()).isEqualTo(p.version());
        load(now.getEpochSecond()+2,"2","更新备注");
        assertThatThrownBy(()->f.inTx(()->links.submit(s,command(p,key(),null),now.plusSeconds(2))))
                .isInstanceOf(StateConflictException.class);
        assertThat(count("crm_store_contact")).isZero();
        assertThat(count("crm_wecom_store_request")).isZero();
    }
    @Test void anotherPrivateOwnerRequiresReviewUnderAVisibleLibraryAndOwnershipNeverChanges(){
        f.claim(other,f.hangzhou("crm:pool:claim","3"));
        var usual=seller("2");
        assertThatThrownBy(()->links.preview(usual,at(other),now)).isInstanceOf(AuthorizationDeniedException.class);
        var s=new Rights(usual.writer(),List.of(usual.writer(),f.national("crm:store:library-read","2")));
        var p=links.preview(s,at(other),now);
        assertThat(p.mode()).isEqualTo("REVIEW");
        var ticket=f.inTx(()->links.submit(s,command(p,key(),null),now));
        assertThat(count("crm_store_contact")).isZero();
        var manager=reviewer("1");
        var approval=links.review(manager,ticket.id(),now);
        var result=f.inTx(()->links.decide(manager,ticket.id(),new Decision(key(),approval.version(),true,"核实",null),now));
        assertThat(result.state()).isEqualTo("CONFIRMED");
        assertThat(f.store.detail(manager.writer(),other).ownerEmployeeId()).isEqualTo("3");
        assertThat(count("crm_store_contact")).isOne();
    }
}
