package com.rigour.analytics.infrastructure.integration;

import static org.assertj.core.api.Assertions.*;

import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.BusinessException;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.*;

class HttpHrTargetClientTest {
    @Test
    void signsEachWindowAndNeverReturnsPartialTargets() throws Exception {
        var trust = new ContextTrustProperties();
        trust.setKeysBase64(Map.of("v1", Base64.getEncoder().encodeToString(new byte[32])));
        var signer = new TrustedContextSigner(trust);
        var tenant = UUID.randomUUID();
        var fail = new AtomicBoolean();
        var queries = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api/v1/hr/target-settings/values",
                exchange -> {
                    var request =
                            new MockHttpServletRequest(
                                    "GET", exchange.getRequestURI().getRawPath());
                    request.setQueryString(exchange.getRequestURI().getRawQuery());
                    exchange.getRequestHeaders()
                            .forEach((k, v) -> request.addHeader(k, v.getFirst()));
                    boolean valid =
                            signer.verify(request)
                                    && tenant.toString()
                                            .equals(request.getHeader(RequestHeaders.TENANT_ID))
                                    && "SERVICE"
                                            .equals(
                                                    request.getHeader(
                                                            RequestHeaders.PRINCIPAL_SCOPE))
                                    && "hr:targets:service-read"
                                            .equals(request.getHeader(RequestHeaders.PERMISSIONS));
                    String query = request.getQueryString();
                    queries.add(query);
                    String[] months = query.substring("from=".length()).split("&to=");
                    var start = YearMonth.parse(months[0]);
                    var end = YearMonth.parse(months[1]);
                    int status = 200;
                    if (!valid) status = 403;
                    else if (end.isAfter(start.plusMonths(23))) status = 400;
                    else if (fail.get() && queries.size() == 2) status = 503;
                    var rows = new StringJoiner(",");
                    for (var month = start; !month.isAfter(end); month = month.plusMonths(1)) {
                        rows.add("""
{"month":"%s","dimensionType":"CITY","code":"BJ","name":"北京","metric":"SALES_AMOUNT","value":123456789012.12,"revision":2}
""".formatted(month));
                    }
                    byte[] body = ("{\"code\":\"OK\",\"data\":[" + rows + "]}").getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(status, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
        try {
            var client =
                    new HttpHrTargetClient(
                            signer,
                            RestClient.builder(),
                            "http://127.0.0.1:" + server.getAddress().getPort());
            assertThat(client.values(tenant.toString(), "2026-10", "2026-10"))
                    .singleElement()
                    .satisfies(t -> assertThat(t.value()).isEqualByComparingTo("123456789012.12"));
            assertThat(queries).containsExactly("from=2026-10&to=2026-10");
            queries.clear();
            var history = client.values(tenant.toString(), "2020-01", "2026-12");
            assertThat(history).hasSize(84);
            for (int i = 0; i < history.size(); i++)
                assertThat(history.get(i).month()).isEqualTo(YearMonth.of(2020, 1).plusMonths(i).toString());
            assertThat(queries).containsExactly(
                    "from=2020-01&to=2021-12", "from=2022-01&to=2023-12",
                    "from=2024-01&to=2025-12", "from=2026-01&to=2026-12");
            queries.clear();
            fail.set(true);
            assertThatThrownBy(() -> client.values(tenant.toString(), "2024-10", "2026-10"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("人事指标暂时无法读取");
            assertThat(queries).containsExactly("from=2024-10&to=2026-09", "from=2026-10&to=2026-10");
        } finally {
            server.stop(0);
        }
    }
}
