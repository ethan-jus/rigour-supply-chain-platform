package com.rigour.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/** 本机和北京 DEV 各自通过所属环境的 Nacos 发现服务。 */
class GatewayLocalProfileOverrideTest {
    /** 只用来看配置数据装载结果，不启用任何自动配置，也不参与其他测试的上下文搜索。 */
    @Configuration
    static class BareConfiguration {
    }

    @Test
    void localProfileUsesLocalRegistryWithoutStaticServiceUrls() {
        try (ConfigurableApplicationContext context =
                new SpringApplicationBuilder(BareConfiguration.class)
                        .profiles("local")
                        .web(WebApplicationType.NONE)
                        .run()) {
            var environment = context.getEnvironment();

            assertThat(environment.getProperty("spring.cloud.nacos.server-addr"))
                    .isEqualTo("localhost:8848");
            assertThat(environment.getProperty("spring.cloud.nacos.discovery.namespace")).isEqualTo("local");
            assertThat(environment.getProperty("spring.cloud.nacos.discovery.namespace"))
                    .isEqualTo(environment.getProperty("spring.cloud.nacos.config.namespace"));
            assertThat(environment.getProperty("spring.cloud.nacos.discovery.register-enabled"))
                    .isEqualTo("true");

            // 静态服务地址表已移除，服务间按服务名解析实例
            assertThat(environment.getProperty("IAM_SERVICE_URL")).isNull();
            assertThat(environment.getProperty("ERP_SERVICE_URL")).isNull();
            assertThat(environment.getProperty("ORDER_SERVICE_URL")).isNull();
        }
    }

    @Test
    void devProfileRegistersWithoutStaticServiceUrls() {
        try (ConfigurableApplicationContext context =
                new SpringApplicationBuilder(BareConfiguration.class)
                        .profiles("dev")
                        .web(WebApplicationType.NONE)
                        .run()) {
            var environment = context.getEnvironment();

            assertThat(environment.getProperty("spring.cloud.nacos.discovery.register-enabled"))
                    .isEqualTo("true");
            assertThat(environment.getProperty("ERP_SERVICE_URL")).isNull();
            assertThat(environment.getProperty("ORDER_SERVICE_URL")).isNull();
        }
    }
}
