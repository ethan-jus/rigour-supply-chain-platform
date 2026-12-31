package com.rigour.sales.infrastructure.integration;

import static org.assertj.core.api.Assertions.*;
import com.rigour.merchant.api.v1.model.StoreWorkModels.CheckIn;
import com.rigour.shared.context.*;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.web.client.RestClient;

class HttpCrmStoreVisitClientTest {
    HttpServer server; HttpCrmStoreVisitClient client; int status; String body;
    @BeforeEach void setup() throws Exception {
        var trust=new ContextTrustProperties();trust.setKeysBase64(Map.of("v1",Base64.getEncoder().encodeToString(new byte[32])));
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/v1/crm/stores/100/visits",exchange->{
            byte[] bytes=body.getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(status,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });server.start();
        client=new HttpCrmStoreVisitClient(RestClient.builder(),new TrustedContextSigner(trust),"http://127.0.0.1:"+server.getAddress().getPort());
        UUID user=UUID.randomUUID();var setter=AuthorizationContext.class.getDeclaredMethod("set",CallerIdentity.class);setter.setAccessible(true);
        setter.invoke(null,new CallerIdentity("TENANT",user,UUID.randomUUID(),user,null,UUID.randomUUID(),1,1,1,Set.of(),Set.of("crm:store:visit-write")));
    }
    @AfterEach void clear() throws Exception {server.stop(0);var clear=AuthorizationContext.class.getDeclaredMethod("clear");clear.setAccessible(true);clear.invoke(null);}
    @ParameterizedTest @EnumSource(value=ErrorCode.class,
            names={"CRM_STORE_VISIT_OUTSIDE_RADIUS","CRM_STORE_OWNERSHIP_CHANGED"})
    void visitRejectionRetainsItsStableBusinessCode(ErrorCode reason){
        status=409;body="{\"code\":\""+reason.getCode()+"\",\"message\":\"private upstream diagnostic\"}";
        assertThatThrownBy(()->client.checkIn("100",new CheckIn("request-123456789","200",null,null,"GCJ02",null)))
            .isInstanceOfSatisfying(BusinessException.class,e->assertThat(e.getErrorCode()).isEqualTo(reason))
            .hasMessageNotContaining("private");
    }
    @ParameterizedTest @CsvSource({"400,BAD_REQUEST","403,FORBIDDEN","404,NOT_FOUND","409,CONFLICT"})
    void otherRejectionsKeepStatusWithoutLeakingResponse(int httpStatus,ErrorCode expected){
        status=httpStatus;body="private upstream diagnostic";
        assertThatThrownBy(()->client.context("100","300"))
            .isInstanceOfSatisfying(BusinessException.class,e->assertThat(e.getErrorCode()).isEqualTo(expected))
            .hasMessageNotContaining("private");
    }
    @Test void personalQueryForwardsEncodedFiltersAndReturnsCrmAuthorityWithoutSaving() {
        var seen=new java.util.concurrent.atomic.AtomicReference<String>();
        server.createContext("/api/v1/crm/store-visits/me",exchange->{
            seen.set(exchange.getRequestURI().getRawQuery());
            var bytes="{\"code\":\"OK\",\"data\":{\"items\":[],\"total\":0,\"summary\":{\"totalVisitCount\":0,\"effectiveVisitCount\":0,\"firstVisitCount\":0},\"active\":null}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });
        var result=client.ownVisits(java.time.LocalDate.parse("2026-11-01"),java.time.LocalDate.parse("2026-11-12"),"all","SUBMITTED","台球 & 科华",2,20);
        assertThat(result.total()).isZero();assertThat(result.summary().effectiveVisitCount()).isZero();
        assertThat(seen.get()).contains("from=2026-11-01","status=SUBMITTED","page=2","%26").doesNotContain("employeeId=");
    }
    @Test void homeReadsOnlyCountsEvenWhenAnOlderCrmStillReturnsThePage() {
        var seen = new java.util.concurrent.atomic.AtomicReference<String>();
        server.createContext("/api/v1/crm/store-visits/me", exchange -> {
            seen.set(exchange.getRequestURI().getRawQuery());
            var bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        var day = java.time.LocalDate.of(2026, 12, 31);
        for (String extra : List.of("", ",\"items\":[{\"name\":\"门店\"}],\"total\":5,\"active\":null")) {
            body = "{\"code\":\"OK\",\"data\":{\"summary\":{\"totalVisitCount\":4,\"effectiveVisitCount\":1,\"firstVisitCount\":2}" + extra + "}}";
            var result = client.ownVisitOverview(day, day);
            assertThat(result.summary().totalVisitCount()).isEqualTo(4);
            assertThat(seen.get()).isEqualTo("from=2026-12-31&to=2026-12-31&summaryOnly=true");
        }
        for (String invalid : List.of("{}", "{\"summary\":{}}",
                "{\"summary\":{\"totalVisitCount\":3,\"firstVisitCount\":1}}",
                "{\"summary\":{\"totalVisitCount\":3,\"effectiveVisitCount\":0.7,\"firstVisitCount\":1}}",
                "{\"summary\":{\"totalVisitCount\":3,\"effectiveVisitCount\":4,\"firstVisitCount\":0}}",
                "{\"summary\":{\"totalVisitCount\":3,\"effectiveVisitCount\":0,\"firstVisitCount\":-1}}")) {
            body = "{\"code\":\"OK\",\"data\":" + invalid + "}";
            assertThatThrownBy(() -> client.ownVisitOverview(day, day))
                    .isInstanceOf(com.rigour.shared.core.exception.StateConflictException.class);
        }
        body = "{\"code\":\"OK\",\"data\":{\"summary\":{\"totalVisitCount\":0,\"effectiveVisitCount\":0,\"firstVisitCount\":0}}}";
        assertThat(client.ownVisitOverview(day, day).summary().totalVisitCount()).isZero();
    }
    @Test void missingCrmReceiptIsAnErrorNotAnEmptySuccessfulList() {
        server.createContext("/api/v1/crm/store-visits/me",exchange->{
            var bytes="{\"code\":\"OK\",\"data\":null}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });
        assertThatThrownBy(()->client.ownVisits(java.time.LocalDate.now(),java.time.LocalDate.now(),"all","ALL",null,1,20)).isInstanceOf(com.rigour.shared.core.exception.StateConflictException.class);
    }

    @Test void fieldworkValidationPreservesIntentionalFieldFeedbackOnly() {
        var draft=new com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Draft(1,"OPEN",null,"TYPE","CONTACTED",List.of(),true,List.of(),null,null,null,null);
        status=400;body="{\"code\":\"VALIDATION_FAILED\",\"message\":\"请选择接待人\"}";
        assertThatThrownBy(()->client.validateFieldwork("100","300",draft)).isInstanceOf(com.rigour.shared.core.exception.RequestValidationException.class).hasMessage("请选择接待人");
        status=409;body="{\"code\":\"CONFLICT\",\"message\":\"门店资料已更新，请刷新后确认\"}";
        assertThatThrownBy(()->client.validateFieldwork("100","300",draft)).isInstanceOf(com.rigour.shared.core.exception.StateConflictException.class).hasMessage("门店资料已更新，请刷新后确认");
        status=400;body="{\"code\":\"UNKNOWN\",\"message\":\"private upstream diagnostic\"}";
        assertThatThrownBy(()->client.validateFieldwork("100","300",draft)).hasMessageNotContaining("private");
        status=409;body="{\"code\":\"CONFLICT\",\"message\":\"门店已停业，无法发起拜访\"}";
        assertThatThrownBy(()->client.checkIn("100",new CheckIn("request-123456789","200",null,null,"GCJ02",null)))
                .isInstanceOf(com.rigour.shared.core.exception.StateConflictException.class)
                .hasMessage("门店已停业，无法发起拜访");
    }
}
