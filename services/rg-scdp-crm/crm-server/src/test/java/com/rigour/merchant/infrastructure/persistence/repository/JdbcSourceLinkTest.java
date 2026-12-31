package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.SourceLink.*;
import static com.rigour.merchant.api.v1.model.StoreMatch.*;
import static com.rigour.merchant.infrastructure.persistence.repository.JdbcStorePoolStoreTest.*;
import static org.assertj.core.api.Assertions.*;

import com.rigour.merchant.application.service.StoreScope;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.ObjectMapper;

class JdbcSourceLinkTest {
    private static final AdminDivisionCatalog AREAS = new AdminDivisionCatalog(VERSION,"test","test",List.of(
            new AdminDivisionCatalog.Node(CITY,"西安市","PREFECTURE",null,null),
            new AdminDivisionCatalog.Node("610102","新城区","COUNTY",CITY,null)));
    private static final String NAME = "东城台球馆";
    private final JdbcStorePoolStoreTest fixture = new JdbcStorePoolStoreTest();
    private final UUID actor = UUID.randomUUID();
    private final UUID party = UUID.randomUUID();
    private JdbcSourceLinkStore links;
    private JdbcStoreMatchStore matches;
    private String tenant,store,customer;
    private long watermark;
    private List<StoreScope> access;
    private List<History> history;

    @BeforeAll static void start() { setup(); }
    @AfterAll static void stop() { stopContainer(); }

    private StoreScope scope(String action) {
        return new StoreScope(new StoreAccessView(tenant, actor.toString(), action, 1, null, null, null, null,
                Set.of(action),List.of(fixture.nationalGrant()),false,List.of()), AREAS, Map.of());
    }

    @BeforeEach void init() {
        fixture.tenant();
        tenant = fixture.tenant;
        links = new JdbcSourceLinkStore(jdbc);
        String key = Base64.getEncoder().encodeToString(new byte[32]);
        matches = new JdbcStoreMatchStore(jdbc,new MockEnvironment()
                .withProperty("CRM_MATCH_PHONE_KEY",key).withProperty("CRM_MATCH_EVIDENCE_KEY",key));
        access = List.of(READ,LIBRARY,SOURCE_READ,MANAGE,CORRECT).stream().map(this::scope).toList();
        store = fixture.create("330105",NAME);
        jdbc.update("UPDATE crm_store_master SET admin_area_code='610102' WHERE tenant_id=?",tenant);
        jdbc.update("""
                UPDATE crm_store_summary SET admin_area_code='610102',county_code='610102',
                  city_code='610100',province_code='610000' WHERE tenant_id=?
                """,tenant);
        jdbc.update("""
                INSERT INTO crm_customer_area(id,tenant_id,area_code,area_name,created_time,updated_time)
                VALUES(UUID_TO_BIN(UUID()),UUID_TO_BIN(?),'LOCAL-XA','西安市',NOW(),NOW())
                """,tenant);
        jdbc.update("""
                INSERT INTO crm_customer(tenant_id,customer_code,customer_name,party_id,region_code)
                VALUES(?,'CURRENT',?,UUID_TO_BIN(?),'LOCAL-XA')
                """,tenant,NAME,party.toString());
        customer = jdbc.queryForObject("SELECT id FROM crm_customer WHERE tenant_id=?",String.class,tenant);
        history = List.of(new History(customer,"OLD",100),new History(customer,"LATER",200));
    }

    private Ref ref(String number) {
        UUID binding = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO crm_source_binding(id,tenant_id,connector_id,source_system,source_object_type,source_object_id,
                    source_code,source_name,source_status,target_type,target_id,source_fields_json,source_payload_hash,
                    synced_at,created_time,updated_time)
                VALUES(UUID_TO_BIN(?),UUID_TO_BIN(?),UUID_TO_BIN(UUID()),'DINGHUOBAO','CUSTOMER',?,?,?,'A','PARTY',
                  UUID_TO_BIN(?),JSON_OBJECT('clientAdd',?,'clientCity','西安市','clientGUID',?),?,NOW(),NOW(),NOW())
                """,binding.toString(),tenant,binding.toString(),number,NAME,party.toString(),"测试地址"+NAME,
                binding.toString(),"a".repeat(64));
        return new Ref(binding,0,"a".repeat(64),"610102",100,200,100,1,null,null);
    }

    private List<Row> run(Ref... refs) {
        var batch = new Batch(UUID.fromString(tenant),UUID.randomUUID(),SOURCE,CITY,VERSION,++watermark,RULE,List.of(refs));
        var index = matches.index(batch,AREAS);
        fixture.inTx(() -> matches.advance(batch,digest(new ObjectMapper().writeValueAsBytes(batch)),index,AREAS));
        return matches.read(access.getFirst(),access.get(1),CITY,"ALL",1,20).items();
    }

    private Decision command(Row row) {
        var preview = links.previews(access,Set.of(row.id()),true).get(row.id());
        return new Decision(UUID.fromString(row.id()),row.version(),store,preview.linkId(),preview.revision(),"分店证据已核");
    }

    private void decide(Decision decision) {
        fixture.inTx(() -> { links.decide(access,decision,history); return null; });
    }

    @Test void onlyActiveLocalBindingsEnterTheBatchAndRevokedReuseBecomesStale() {
        var a = ref("A");
        assertThat(links.bindings(tenant)).singleElement().satisfies(b -> {
            assertThat(b.id()).isEqualTo(a.binding());
            assertThat(b.customerId()).isEqualTo(customer);
        });
        var row = run(a).getFirst();
        var preview = links.previews(access,Set.of(row.id()),true).get(row.id());
        assertThat(preview.approvableStores()).containsExactly(store);
        decide(command(row));
        var reuse = run(a).getFirst();
        assertThat(reuse.state()).isEqualTo("REUSE");
        decide(command(reuse));
        assertThat(matches.read(access.getFirst(),access.get(1),CITY,"ALL",1,20).items().getFirst().state())
                .isEqualTo("STALE");
        jdbc.update("UPDATE crm_source_binding SET deleted=1 WHERE tenant_id=UUID_TO_BIN(?)",tenant);
        assertThat(links.bindings(tenant)).isEmpty();
        assertThat(links.lookup(access,"CURRENT",null,Set.of(),history)).isEmpty();
    }

    @Test void unknownDistrictCanBeReviewedButCannotBeApproved() {
        var b = ref("A");
        var row = run(new Ref(b.binding(),b.revision(),b.payloadHash(),null,100,200,101,1,null,null)).getFirst();
        var preview = links.previews(access,Set.of(row.id()),true).get(row.id());
        assertThat(preview.approvableStores()).isEmpty();
        assertThatThrownBy(() -> decide(command(row))).isInstanceOf(StateConflictException.class);
        assertThat(links.sources(tenant,store,history)).isEmpty();
    }

    @Test void oneOrderMappingCanExposeOnlyItsVerifiedDhbAccounts() {
        var a = ref("DHB-A");
        decide(command(run(a).getFirst()));
        var b = ref("DHB-B");
        ref("DHB-UNREVIEWED");
        jdbc.update("UPDATE crm_source_store_link SET match_source_id=NULL WHERE tenant_id=?",tenant);
        jdbc.update("""
                UPDATE crm_source_binding b JOIN crm_source_store_link l ON b.tenant_id=UUID_TO_BIN(l.tenant_id)
                SET b.connector_id=l.connector_id,b.primary_customer_source_id=l.source_object_id
                WHERE l.tenant_id=? AND b.id=UUID_TO_BIN(?)
                """,tenant,b.binding().toString());
        assertThat(links.sources(tenant,store,history)).extracting(Entry::sourceObjectId)
                .containsExactly(a.binding().toString(), b.binding().toString());
        assertThat(links.directory(access).accounts().get(customer).links()).hasSize(1);
        assertThat(links.lookup(access,null,"DHB-B",Set.of(),history)).extracting(Target::storeId).containsExactly(store);
        assertThat(links.lookup(access,null,"DHB-UNREVIEWED",Set.of(),history)).isEmpty();
        assertThat(links.sources(UUID.randomUUID().toString(),store,history)).isEmpty();
        assertThat(links.sources(tenant,"0",history)).isEmpty();
        assertThat(JdbcSourceLinkStore.verified(jdbc,tenant,b)).hasSize(1);
        assertThat(run(b)).extracting(Row::reason).containsOnly("VERIFIED_LINK");
        jdbc.update("UPDATE crm_source_binding SET source_code='NEW' WHERE tenant_id=UUID_TO_BIN(?) AND id=UUID_TO_BIN(?)",
                tenant,b.binding().toString());
        assertThat(links.lookup(access,null,"NEW",Set.of(),history)).hasSize(1);
        assertThat(links.sources(tenant,store,history)).extracting(Entry::sourceObjectId).contains(b.binding().toString());
        jdbc.update("UPDATE crm_source_binding SET target_id=UUID_TO_BIN(UUID()) WHERE tenant_id=UUID_TO_BIN(?) AND id=UUID_TO_BIN(?)",
                tenant,b.binding().toString());
        assertThat(links.sources(tenant,store,history)).extracting(Entry::sourceCode).containsExactly("DHB-A");
        jdbc.update("UPDATE crm_source_binding SET target_id=UUID_TO_BIN(?),source_object_id='changed' WHERE tenant_id=UUID_TO_BIN(?) AND id=UUID_TO_BIN(?)",
                party.toString(),tenant,b.binding().toString());
        assertThat(links.lookup(access,null,"NEW",Set.of(),history)).isEmpty();
        jdbc.update("UPDATE crm_source_binding SET source_object_id=? WHERE tenant_id=UUID_TO_BIN(?) AND id=UUID_TO_BIN(?)",
                b.binding().toString(),tenant,b.binding().toString());
        assertThat(links.sources(tenant,store,history)).hasSize(2);
        jdbc.update("UPDATE crm_source_store_link SET status='REVOKED' WHERE tenant_id=?",tenant);
        assertThat(links.sources(tenant,store,history)).isEmpty();
        assertThat(links.lookup(access,null,"NEW",Set.of(),history)).isEmpty();
    }

    @Test void twoNumbersRemainIndependentAndExactSearchUsesOrderTime() {
        var a = ref("DHB-A");
        var b = ref("DHB-B");
        var rows = run(a,b);
        for (var row : rows) decide(command(row));
        assertThat(links.sources(tenant,store,history)).extracting(Entry::sourceCode).containsExactly("DHB-A","DHB-B");
        assertThat(links.directory(access).accounts().get(customer).sourceCount()).isEqualTo(2);
        for (String code : List.of("CURRENT","OLD"))
            assertThat(links.lookup(access,code,null,Set.of(),history)).extracting(Target::storeId).containsExactly(store);
        assertThat(links.lookup(access,"LATER",null,Set.of(),history)).isEmpty();
        assertThat(links.lookup(access,"DHB-A",null,Set.of(),history)).isEmpty();
        assertThat(links.lookup(access,null,"CURRENT",Set.of(),history)).isEmpty();
        assertThat(links.lookup(access,null,"DHB-A",Set.of(),history)).hasSize(1);
        assertThat(links.lookup(access,null,null,Set.of(customer),history)).hasSize(1);
        assertThat(links.sources(UUID.randomUUID().toString(),store,history)).isEmpty();
        assertThat(run(a,b)).extracting(Row::reason).containsOnly("VERIFIED_LINK");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_store_ownership WHERE tenant_id=?",Integer.class,tenant)).isZero();
    }

    @Test void competingApprovalsSerialiseAndOldRevocationCannotOverwriteNewerDecision() throws Exception {
        var ref = ref("A");
        var row = run(ref).getFirst();
        var cmd = command(row);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Boolean> attempt = () -> {
                try { decide(cmd); return true; }
                catch (StateConflictException conflict) { return false; }
            };
            var futures = pool.invokeAll(List.of(attempt,attempt));
            assertThat(List.of(futures.get(0).get(),futures.get(1).get())).containsExactlyInAnyOrder(true,false);
        }
        var revoke = command(row);
        decide(revoke);
        assertThat(links.sources(tenant,store,history)).isEmpty();
        assertThatThrownBy(() -> decide(cmd)).isInstanceOf(StateConflictException.class);
        decide(command(row));
        assertThatThrownBy(() -> decide(revoke)).isInstanceOf(StateConflictException.class);
        var latest = command(row);
        jdbc.update("UPDATE crm_source_store_link SET revision=2 WHERE tenant_id=? AND status='ACTIVE'",tenant);
        assertThatThrownBy(() -> decide(latest)).isInstanceOf(StateConflictException.class);
        assertThatThrownBy(() -> decide(command(row))).isInstanceOf(StateConflictException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM crm_source_store_change WHERE tenant_id=?",Integer.class,tenant)).isEqualTo(3);
    }

    @Test void branchKeysAndHalfOpenIntervalsCannotCrossOrOverlap() {
        var base = ref("A");
        var a = new Ref(base.binding(),0,base.payloadHash(),"610102",100,200,120,1,null,null,"A");
        var b = new Ref(base.binding(),0,base.payloadHash(),"610102",100,200,120,1,null,null,"B");
        for (var row : run(a,b)) decide(command(row));
        assertThat(JdbcSourceLinkStore.verified(jdbc,tenant,a)).hasSize(1);
        assertThat(JdbcSourceLinkStore.verified(jdbc,tenant,base)).hasSize(2);
        var overlap = new Ref(base.binding(),0,base.payloadHash(),"610102",90,110,90,1,null,null,"A");
        var cmd = command(run(overlap).getFirst());
        assertThatThrownBy(() -> decide(cmd)).isInstanceOf(StateConflictException.class);
        var adjacent = new Ref(base.binding(),0,base.payloadHash(),"610102",200,300,200,1,null,null,"A");
        assertThat(JdbcSourceLinkStore.verified(jdbc,tenant,adjacent)).isEmpty();
        decide(command(run(adjacent).getFirst()));
        assertThat(links.sources(tenant,store,history)).hasSize(3);
    }

    @Test void staleAndRestrictedCandidatesDoNotExposeCodesOrAcceptWrites() {
        var row = run(ref("A")).getFirst();
        var cmd = command(row);
        fixture.claim(store,new StoreScope(fixture.national("crm:pool:claim","42").access(),AREAS,Map.of()));
        jdbc.update("UPDATE crm_store_summary SET deadline_at=UTC_TIMESTAMP()-INTERVAL 1 DAY WHERE tenant_id=?",tenant);
        var limited = new StoreScope(new StoreAccessView(tenant,actor.toString(),READ,1,"8","E8",null,null,
                Set.of(READ),List.of(fixture.self(CITY)),false,List.of()),AREAS,Map.of());
        assertThat(links.previews(List.of(limited,access.get(1),access.get(2)),Set.of(row.id()),false)).isEmpty();
        assertThatThrownBy(() -> decide(cmd)).isInstanceOf(StateConflictException.class);
        jdbc.update("UPDATE crm_source_binding SET revision=revision+1 WHERE tenant_id=UUID_TO_BIN(?)",tenant);
        assertThatThrownBy(() -> decide(cmd)).isInstanceOf(StateConflictException.class);
        assertThat(links.sources(tenant,store,history)).isEmpty();
    }
}
