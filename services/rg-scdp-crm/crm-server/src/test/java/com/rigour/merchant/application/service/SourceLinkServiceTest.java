package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.SourceLink.*;
import static com.rigour.merchant.api.v1.model.StoreMatch.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rigour.merchant.application.port.out.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import com.rigour.tenant.iam.api.v1.model.StoreAccessView;
import java.util.*;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;

class SourceLinkServiceTest {
    private final UUID tenant = UUID.randomUUID(), actor = UUID.randomUUID(), binding = UUID.randomUUID();
    private final StorePoolService pools = mock(StorePoolService.class);
    private final SourceLinkStore links = mock(SourceLinkStore.class);
    private final SourceLinkStore.Orders orders = mock(SourceLinkStore.Orders.class);
    private final StoreMatchStore batches = mock(StoreMatchStore.class);
    private final StoreReferenceClient references = mock(StoreReferenceClient.class);
    private final Set<String> flags = new HashSet<>();
    private final SourceDirectory directory = new SourceDirectory(links,orders,flags,true);
    private final String prefix = tenant + "/" + CITY + "/" + SOURCE + "/";
    private final String key = Base64.getEncoder().encodeToString(new byte[32]);
    private final StoreMatchService matches = new StoreMatchService(batches,references,pools,
            new MockEnvironment().withProperty("CRM_MATCH_BATCH_KEY",key),flags);
    private final SourceLinkService service = new SourceLinkService(pools,links,directory,matches);
    private final Set<String> admin = Set.of(READ,LIBRARY,SOURCE_READ,LEDGER,MANAGE,CORRECT,"crm:customer:read");
    private final AdminDivisionCatalog catalog = new AdminDivisionCatalog("V1","test","fixture",List.of(
            new AdminDivisionCatalog.Node(CITY,"西安市","PREFECTURE","610000",null),
            new AdminDivisionCatalog.Node("610102","新城区","COUNTY",CITY,null)));
    private final Decision decision = new Decision(binding,"b".repeat(64),"7",null,0,"核对原店门牌");

    private StoreScope scope(UUID enterprise,String action,boolean all) {
        var grant = new StoreAccessView.Grant(all?"ALL":"SELF",List.of(),false,true,List.of());
        var view = new StoreAccessView(enterprise.toString(),actor.toString(),action,1,
                all ? null : "2",all ? null : "E2",null,null,admin,List.of(grant),false,List.of());
        return new StoreScope(view,catalog,Map.of());
    }
    private void signIn(Set<String> permissions) {
        TestAuthorizationContext.set(new CallerIdentity("TENANT",actor,tenant,actor,null,actor,1,1,1,Set.of(),permissions));
    }
    @BeforeEach void begin() {
        signIn(admin);
        when(pools.scope(anyString())).thenAnswer(c -> scope(tenant,c.getArgument(0),true));
        when(references.divisions()).thenReturn(catalog);
        when(links.region(tenant.toString())).thenReturn("XA");
        when(orders.history("XA")).thenReturn(List.of(new History("21","OLD",100)));
    }
    @AfterEach void close() { TestAuthorizationContext.clear(); }

    @Test void emptyStoreSkipsOrdersAndLinkedStoreUsesOnlyItsOwnId() {
        flags.add(tenant+"/ALL/DINGHUOBAO/lookup");
        var scope = scope(tenant,LIBRARY,true);
        assertThat(directory.sources(scope,"10").status()).isEqualTo("CONFIRMED_EMPTY");
        verifyNoInteractions(orders);
        when(links.sources(tenant.toString(),"11",List.of())).thenReturn(
                List.of(new Entry("订货宝","ABC","OLD",List.of(),"","ACTIVE",0,5000,1L,"12567")));
        assertThat(directory.sources(scope,"11").status()).isEqualTo("CONNECTED");
        verify(orders).linked("11",null);
        verifyNoMoreInteractions(orders);
    }

    @Test void nationalLookupDoesNotGrantPilotOrCrossTenantWrites() {
        flags.add(tenant+"/ALL/DINGHUOBAO/lookup");
        assertThat(service.capabilities()).isEqualTo(new SourceLinkService.Capabilities(false,false,true));
        service.lookup("OLD",null,null);
        verify(orders).linked(null,"OLD");
        assertThatThrownBy(service::generate).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> service.decide(decision,false)).isInstanceOf(AuthorizationDeniedException.class);
        signIn(Set.of(LIBRARY,LEDGER));
        assertThatThrownBy(() -> service.lookup("OLD",null,null)).isInstanceOf(AuthorizationDeniedException.class);
        verify(links,never()).decide(anyList(),any(),anyList());
    }

    @Test void defaultOffAndOtherCitiesAreNotConnected() {
        flags.add(tenant + "/610400/" + SOURCE + "/read");
        assertThat(service.capabilities().enabled()).isFalse();
        assertThat(directory.sources(scope(tenant,SOURCE_READ,true),"7").status()).isEqualTo("NOT_CONNECTED");
        assertThatThrownBy(service::directory).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(service::generate).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> service.decide(decision,false)).isInstanceOf(AuthorizationDeniedException.class);
        verifyNoInteractions(links,orders,batches);
    }

    @Test void administratorWithoutEmployeeUsesOnlyServerOwnedSignedVersions() {
        flags.addAll(List.of(prefix+"read",prefix+"generate"));
        assertThat(service.capabilities()).isEqualTo(new SourceLinkService.Capabilities(true,true));
        assertThat(directory.sources(scope(tenant,SOURCE_READ,true),"7").status()).isEqualTo("CONFIRMED_EMPTY");
        when(links.bindings(tenant.toString())).thenReturn(List.of(
                new SourceLinkStore.Binding(binding,4,"c".repeat(64),"陕西省-西安市-新城区","21")));
        when(batches.advance(any(),any(),any(),any())).thenReturn(1);
        assertThat(service.generate()).isOne();
        var captor = ArgumentCaptor.forClass(Batch.class);
        verify(batches).advance(captor.capture(),anyString(),any(),eq(catalog));
        var batch = captor.getValue();
        assertThat(batch.tenant()).isEqualTo(tenant);
        var ref = batch.refs().getFirst();
        assertThat(ref.binding()).isEqualTo(binding);
        assertThat(ref.fromMs()).isEqualTo(100);
        assertThat(ref.district()).isEqualTo("610102");
        assertThat(ref.revision()).isEqualTo(4);
        assertThatThrownBy(() -> service.decide(decision,false)).isInstanceOf(AuthorizationDeniedException.class);
        flags.add(prefix+"approve");
        service.decide(decision,false);
        verify(links).decide(anyList(),eq(decision),eq(List.of(new History("21","OLD",100))));
        when(pools.scope(SOURCE_READ)).thenReturn(scope(UUID.randomUUID(),SOURCE_READ,true));
        assertThatThrownBy(() -> service.lookup("OLD",null,null)).isInstanceOf(AuthorizationDeniedException.class);
    }

    @Test void readOnlyRoleCannotFetchExtraHistoryOrGuessOrWrite() {
        flags.addAll(List.of(prefix+"read",prefix+"generate",prefix+"approve"));
        signIn(Set.of(READ,LIBRARY,SOURCE_READ));
        when(pools.scope(anyString())).thenAnswer(c -> scope(tenant,c.getArgument(0),false));
        assertThat(service.capabilities().generate()).isFalse();
        service.lookup("OLD",null,null);
        verify(links).lookup(anyList(),eq("OLD"),isNull(),eq(Set.of()),eq(List.of()));
        verifyNoInteractions(orders);
        assertThatThrownBy(() -> service.lookup(null,null,List.of("1"))).isInstanceOf(AuthorizationDeniedException.class);
        assertThatThrownBy(() -> service.lookup("OLD","DHB",null)).isInstanceOf(RequestValidationException.class);
        assertThatThrownBy(() -> service.decide(decision,false)).isInstanceOf(AuthorizationDeniedException.class);
        signIn(admin);
        assertThatThrownBy(service::generate).isInstanceOf(AuthorizationDeniedException.class);
        signIn(Set.of(READ,LIBRARY));
        assertThatThrownBy(() -> service.previews(List.of(binding))).isInstanceOf(AuthorizationDeniedException.class);
        verify(links,never()).decide(anyList(),any(),anyList());
    }
}
