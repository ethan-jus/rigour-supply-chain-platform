package com.rigour.merchant.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;
import static com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory.*;
import com.rigour.merchant.api.v1.model.WecomCustomer.Query;
import com.rigour.merchant.api.v1.model.WecomCustomer;
import com.rigour.merchant.application.port.out.WecomStore;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.merchant.application.port.out.WecomCustomerStore.Access;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.time.Instant;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;

class DirectoryImportTest {
    private final String t=UUID.randomUUID().toString();
    private final String secret=Base64.getEncoder().encodeToString(new byte[32]);
    private final long now=Instant.now().getEpochSecond()-100;
    private Access access(String kind){
        var a=new StoreAccessView(t,"1","read",1,"ALL".equals(kind)?null:"1","A",null,"1",Set.of(),
                List.of(new StoreAccessView.Grant(kind,List.of("8"),true,true,List.of())),false,List.of());
        var s=new StoreScope(a,new AdminDivisionCatalog("V","test","test",List.of()),Map.of("8:true",List.of("A")));
        return new Access(s,s,Map.of("status",s,"identity",s,"notes",s));
    }
    private Contact contact(String uid,String id,String name){
        return new Contact(uid,id,now-1000,name,"http://wx.qlogo.cn/img/0","手机138",List.of("标签"),null,1);
    }
    private Query query(String view,String kind){return new Query(view,null,null,kind,null,null,null,null,20);}

    private void mobileDirectory(JdbcTemplate db,DirectoryCustomers reader){
        var base=access("SELF");
        var me=base.page();
        var personal=new Access(me,me,Map.of("notes",me,"identity",me,"status",me,"person",me));
        var pending=new Query("MINE",null,"PENDING","SALES",null,null,null,null,20);
        assertThatThrownBy(()->reader.read(base,pending,null,null,now*1000))
                .isInstanceOf(com.rigour.shared.context.AuthorizationDeniedException.class);
        var result=reader.read(personal,pending,null,null,now*1000);
        assertThat(result.total()).isOne();
        assertThat(reader.read(personal,new Query("MINE",null,"LINKED","SALES",null,null,null,null,20),
                null,null,now*1000).total()).isZero();
        var official=new WecomCustomer.Page(result.items(),result.total(),"IDENTITY",now*1000,null,"READY",result.lastSuccess(),
                result.expires(),new WecomCustomer.Capabilities(true,false),null,null,null,List.of(),null,true);
        var day=Instant.ofEpochSecond(now-1000).atZone(com.rigour.shared.core.time.WorkbenchHistory.ZONE).toLocalDate();
        var search=new WecomStore.Search("ADDED","",new WecomStore.Period(day,day));
        var mobile=new JdbcWecomStore(db,null);
        var person=mobile.project(me,search,official).items().getFirst();
        assertThat(person.name()).isEqualTo("张");
        assertThat(person.addedOn()).isEqualTo(day);
        assertThat(person.official().addedAt()).isEqualTo(Instant.ofEpochSecond(now-1000));
        assertThat(person.official().employeeName()).isEqualTo("甲");
        assertThat(person.official().department()).isEqualTo("总部");
        assertThat(person.official().tags()).containsExactly("标签");
        assertThat(person.official().addWay()).isOne();
        assertThat(person.official().remark()).isEqualTo(result.items().getFirst().myNoteSummary());
        assertThat(person.relations()).isEmpty();
        assertThat(person.official().avatarUrl()).isEqualTo("https://wx.qlogo.cn/img/0");
        assertThat(JSON.writeValueAsString(person)).doesNotContain("externalUserId","userid","displayId","identityKey","externalUserid");
        var limited=new Access(me,me,Map.of("identity",me,"status",me,"person",me));
        var remark=new Query("MINE","手机","PENDING","SALES",null,null,null,null,20);
        assertThat(reader.read(personal,remark,null,null,now*1000).total()).isOne();
        assertThat(reader.read(limited,remark,null,null,now*1000).total()).isZero();
        assertThat(reader.read(personal,new Query("MINE","138",null,"SALES",null,null,null,null,20),
                null,null,now*1000).total()).isZero();
        assertThat(reader.read(personal,new Query("MINE","张",null,"SALES",null,null,null,null,20),
                null,null,now*1000).total()).isOne();
        assertThat(reader.read(personal,new Query("MINE","手机","LINKED","SALES",null,null,null,null,20),
                null,null,now*1000).total()).isZero();
        var interval=reader.read(limited,pending,null,null,now*1000).items().getFirst().visibleFollowSummary().getFirst();
        assertThat(interval.remarkSummary()).isNull();
        assertThat(interval.addWay()).isNull();
        assertThat(interval.tags()).isEmpty();
        var tomorrow=new WecomStore.Search("ADDED","",new WecomStore.Period(day.plusDays(1),day.plusDays(1)));
        assertThatThrownBy(()->mobile.project(me,tomorrow,official))
                .isInstanceOf(com.rigour.shared.core.exception.StateConflictException.class);
    }

    @org.junit.jupiter.api.Test void directoryOnlyUpgradesTrustedAvatarHosts(){
        for(String host:List.of("wx.qlogo.cn","mmhead.c2c.wechat.com","mmhead.hk.wechat.com")){
            String path=host+"/img/0?t=1";
            assertThat(DirectoryImport.directoryAvatar("http://"+path)).isEqualTo("https://"+path);
            assertThat(DirectoryImport.directoryAvatar("https://"+path)).isEqualTo("https://"+path);
        }
        assertThat(DirectoryImport.directoryAvatar(null)).isNull();
        for(String bad:List.of("http://wx.qlogo.cn.fake.example/x","http://user@wx.qlogo.cn/x",
                "http://mmhead.c2c.wechat.com:80/a","http://wx.qlogo.cn/x#x","http://127.0.0.1/x",
                "data:image/jpeg,xxx","//wx.qlogo.cn/x","http://other.wechat.com/x"))
            assertThat(DirectoryImport.directoryAvatar(bad)).isNull();
    }
    @org.junit.jupiter.api.Test void unicodeDisplay(){
        String name="张".repeat(99)+"😀";
        assertThat(DirectoryImport.display(name+"名字","企微客户")).isEqualTo(name);
        assertThat(DirectoryImport.display("  ","企微客户")).isEqualTo("企微客户");
        assertThat(DirectoryImport.display(null,"企微成员")).isEqualTo("企微成员");
    }
    @ParameterizedTest @ValueSource(strings={"FRESH","UPGRADE"})
    void publication(String mode){
        String url=System.getenv("CRM_DIRECTORY_"+mode);
        if(url!=null && !url.matches("jdbc:mysql://127[.]0[.]0[.]1:[0-9]+/crm_map_test_[a-f0-9]+"))
            throw new IllegalArgumentException();
        try(var mysql=new MySQLContainer<>("mysql:8.4")){
            if(url==null)mysql.start();
            var ds=url==null?new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword())
                    :new DriverManagerDataSource(url,System.getenv().getOrDefault("CRM_DIRECTORY_TEST_USER","root"),
                            System.getenv().getOrDefault("CRM_DIRECTORY_TEST_PASSWORD",""));
            var db=new JdbcTemplate(ds);
            assertThat(db.queryForList("SHOW TABLES")).isEmpty();
            if(mode.equals("UPGRADE"))Flyway.configure().dataSource(ds).target("63").load().migrate();
            var flyway=Flyway.configure().dataSource(ds).locations("classpath:db/migration","classpath:db/bootstrap").load();
            flyway.migrate();flyway.validate();assertThat(flyway.migrate().migrationsExecuted).isZero();
            var imp=new DirectoryImport(db,new TransactionTemplate(new DataSourceTransactionManager(ds)),t,"corp",secret,".");
            var reader=new DirectoryCustomers(db,secret);
            var stats=new JdbcDirectoryStatistics(db);
            var all=access("ALL");
            var q=query("ALL","ACTIVE");
            assertThat(reader.read(all,q,null,null,now*1000).status()).isEqualTo("SYNCING");
            var staff=List.of(new Account("a","甲","1","A","8","总部",true),new Account("b","乙","2","B","9","团队",true),
                    new Account("c","其他",null,null,null,null,false));
            var pending=List.of(new Handover("p","x",now-2),new Handover("U","x",now-2));
            var rows=List.of(contact("a","U","张"),contact("b","U","张"),contact("b","u","王"),contact("c","k","李"));
            var first=new Batch(t,"corp",now-1,null,staff,rows,pending);
            imp.accept(JSON.readValue(JSON.writeValueAsBytes(first),Batch.class));imp.accept(first);
            // Existing rows originally had HTTP filtered out. Unchanged relations still need the avatar.
            db.update("UPDATE crm_wecom_identity SET avatar_url=NULL WHERE tenant_id=?",t);
            imp.accept(new Batch(t,"corp",now,null,staff,rows,pending));
            assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_identity WHERE avatar_url='https://wx.qlogo.cn/img/0'",Integer.class)).isEqualTo(3);
            var result=reader.read(all,q,null,null,now*1000);
            assertThat(result.total()).isEqualTo(4L);
            mobileDirectory(db,reader);
            var last=reader.read(all,new Query("ALL",null,null,"ACTIVE",null,null,null,null,1,4),null,null,now*1000);
            assertThat(last.total()).isEqualTo(4L);
            assertThat(last.items()).containsExactly(result.items().getLast());
            assertThat(last.next()).isNull();
            var tagged=reader.read(all,new Query("ALL",null,null,"ACTIVE",null,null,null,null,2,null,1,"标签",null,null,2),
                    null,null,now*1000);
            assertThat(tagged.total()).isEqualTo(3L);
            assertThat(tagged.items()).hasSize(1);
            assertThat(tagged.next()).isNull();
            var pastEnd=reader.read(all,new Query("ALL",null,null,"ACTIVE",null,null,null,null,200,Integer.MAX_VALUE),
                    null,null,now*1000);
            assertThat(pastEnd.total()).isEqualTo(4L);
            assertThat(pastEnd.items()).isEmpty();
            assertThat(pastEnd.next()).isNull();
            assertThat(result.teams()).containsExactly("团队","总部");
            assertThat(result.tags()).contains("标签");
            assertThat(result.summary()).containsEntry("pendingNet",1).containsEntry("sales",2).containsEntry("salesPairs",3);
            assertThat(reader.read(all,new Query("ALL",null,null,"ACTIVE",null,null,null,null,20,"总部",null,null),null,null,now*1000).total()).isEqualTo(1L);
            assertThat(reader.read(all,new Query("ALL",null,null,"ACTIVE",null,null,null,null,20,null,1,"标签"),null,null,now*1000).total()).isEqualTo(3L);
            assertThat(reader.read(all,new Query("ALL",null,null,"ACTIVE",null,null,null,null,20,null,2,null),null,null,now*1000).total()).isZero();
            var self=reader.read(access("SELF"),query("MINE","ACTIVE"),null,null,now*1000);
            assertThat(self.total()).isEqualTo(1L);assertThat(self.summary()).isNull();
            var firstFollow=self.items().getFirst().visibleFollowSummary().getFirst();
            assertThat(firstFollow.team()).isEqualTo("总部");
            assertThat(firstFollow.addWay()).isEqualTo(1);
            assertThat(firstFollow.tags()).containsExactly("标签");
            assertThat(firstFollow.remarkSummary()).isEqualTo("手机•••");
            var id=self.items().getFirst().identityId();
            assertThat(self.items().getFirst().profile().avatarUrl()).isEqualTo("https://wx.qlogo.cn/img/0");
            var detail=reader.read(access("DEPARTMENT"),query("ALL","ANY"),id,null,now*1000).items().getFirst();
            assertThat(detail.followRows()).hasSize(1);
            assertThat(detail.followRows().getFirst().fields().remark()).isEqualTo("手机•••");
            assertThat(detail.profile().externalUserId()).isNull();
            assertThat(reader.read(all,query("ALL","UNASSIGNED"),null,null,now*1000).total()).isEqualTo(2L);
            assertThat(stats.snapshot(UUID.fromString(t)).sellers()).hasSize(2);
            assertThat(stats.snapshot(UUID.randomUUID()).sellers()).isEmpty();
            assertThatThrownBy(()->imp.accept(new Batch(t,"corp",now+1,null,staff,List.of(),pending))).isInstanceOf(IllegalArgumentException.class);
            assertThat(head(db,t,false).generation()).isEqualTo(now);
            var update=List.of(contact("a","U","张二"),contact("b","U","张二"),contact("b","new","新增"),contact("c","k","李"));
            imp.accept(new Batch(t,"corp",now+1,null,staff,update,List.of()));
            assertThat(reader.read(all,q,null,null,(now+2)*1000).total()).isEqualTo(3L);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_relation WHERE active=0",Integer.class)).isOne();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM crm_wecom_identity WHERE contact_id IS NOT NULL",Integer.class)).isZero();
            assertThatThrownBy(()->imp.accept(first)).isInstanceOf(IllegalArgumentException.class);
            // 一人多企微号：同一 HR 员工 1 拥有主号 a 与附加号 a2 (primary=false)
            var multiStaff=List.of(
                    new Account("a","甲","1","A","8","总部",true,true),
                    new Account("a2","甲","1","A","8","总部",true,false),
                    new Account("b","乙","2","B","9","团队",true,true),
                    new Account("c","其他",null,null,null,null,false,null));
            var multiRows=List.of(
                    contact("a","U","张二"),contact("a2","U","张二"),contact("a2","extra","副号客"),
                    contact("b","U","张二"),contact("b","new","新增"),contact("c","k","李"));
            imp.accept(new Batch(t,"corp",now+2,null,multiStaff,multiRows,List.of()));
            var multiAll=reader.read(all,q,null,null,(now+3)*1000);
            assertThat(multiAll.total()).isEqualTo(4L);
            assertThat(multiAll.employees()).hasSize(2);
            assertThat(multiAll.summary()).containsEntry("sales",3).containsEntry("salesPairs",5).containsEntry("other",1);
            var emp1=reader.read(all,new Query("ALL",null,null,"SALES","1",null,null,null,20),null,null,(now+3)*1000);
            assertThat(emp1.total()).isEqualTo(2L);
            var mine1=reader.read(access("SELF"),query("MINE","ACTIVE"),null,null,(now+3)*1000);
            assertThat(mine1.total()).isEqualTo(2L);
            assertThat(mine1.items()).allSatisfy(row->assertThat(row.visibleFollowSummary()).allSatisfy(i->assertThat(i.mine()).isTrue()));
            var multiStats=stats.snapshot(UUID.fromString(t));
            assertThat(multiStats.sellers()).hasSize(2);
            assertThat(multiStats.sellers().stream().filter(s->s.id().equals("1")).findFirst().orElseThrow()
                    .days().values().stream().flatMap(List::stream).distinct().count()).isEqualTo(2L);
            // 部门树（父部门包含子部门）筛选 + 统计汇总实时随筛选条件联动
            var treeClient=new com.rigour.merchant.application.port.out.CrmEmployeeClient(){
                @Override public Map<String,String> names(String tenant,List<String> codes){return Map.of();}
                @Override public Owner owner(String tenant,String code){return null;}
                @Override public List<String> departmentMembers(String tenant,List<String> depts,boolean desc){return List.of();}
                @Override public List<Owner> search(String tenant,String kw){return List.of();}
                @Override public List<Long> departed(String tenant,List<Long> ids){return List.of();}
                @Override public List<Department> salesDepartments(String tenant){
                    return List.of(
                            new Department("100",null,"华东战区"),
                            new Department("8","100","总部"),
                            new Department("9","100","团队"));
                }
            };
            var treeReader=new DirectoryCustomers(db,secret,treeClient);
            var parentDeptRes=treeReader.read(all,new Query("ALL",null,null,"ACTIVE",null,null,null,null,20,null,null,null,"100"),null,null,(now+3)*1000);
            assertThat(parentDeptRes.departments()).hasSize(3);
            assertThat(parentDeptRes.total()).isEqualTo(3L);
            assertThat(parentDeptRes.summary()).containsEntry("enterprise",3).containsEntry("sales",3).containsEntry("other",0).containsEntry("pending",0);
            var childDeptRes=treeReader.read(all,new Query("ALL",null,null,"ACTIVE",null,null,null,null,20,null,null,null,"8"),null,null,(now+3)*1000);
            assertThat(childDeptRes.total()).isEqualTo(2L);
            assertThat(childDeptRes.summary()).containsEntry("enterprise",2).containsEntry("sales",2).containsEntry("other",0);
            var kwRes=treeReader.read(all,new Query("ALL","李",null,"SALES",null,null,null,null,20,null,null,null,null),null,null,(now+3)*1000);
            assertThat(kwRes.total()).isZero();
            assertThat(kwRes.summary()).containsEntry("enterprise",1).containsEntry("sales",0).containsEntry("other",1);
        }
    }
}
