package com.rigour.merchant.infrastructure.persistence.repository;

import static org.assertj.core.api.Assertions.*;
import static com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory.*;
import com.rigour.merchant.api.v1.model.WecomCustomer.Query;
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
                    :new DriverManagerDataSource(url,"root","");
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
            assertThat(result.summary()).containsEntry("pendingNet",1).containsEntry("sales",2).containsEntry("salesPairs",3);
            var self=reader.read(access("SELF"),query("MINE","ACTIVE"),null,null,now*1000);
            assertThat(self.total()).isEqualTo(1L);assertThat(self.summary()).isNull();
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
        }
    }
}
