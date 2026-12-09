package com.rigour.architecture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 用真实Spring配置加载器验证三种环境，不创建应用、不连接共享数据库。 */
class EnvironmentConfigurationTest {
    private static final Path ROOT = Path.of(System.getProperty("repositoryRoot"));

    @TempDir
    Path temporary;

    @Test
    void everyApplicationRegistersToSharedDevWithoutExternalFiles() throws Exception {
        List<Path> resources = applicationResources();
        assertEquals(11, resources.size());
        for (Path resource : resources) {
            var env = load(resource, "dev");
            assertEquals("scdp-nacos:8848", env.getProperty("spring.cloud.nacos.server-addr"));
            assertEquals("true", env.getProperty("spring.cloud.nacos.discovery.register-enabled"),
                    "DEV 统一注册到共享命名空间，服务间按服务名解析实例");
            assertEquals("true", env.getProperty("spring.cloud.nacos.config.enabled"),
                    "DEV 通过 Nacos 配置中心加载团队动态参数");
            boolean migrations = Files.isDirectory(resource.resolve("db/migration"));
            assertEquals(migrations ? "true" : "false", env.getProperty("spring.flyway.enabled"));
            if (migrations) {
                assertNull(env.getProperty("spring.flyway.url"), "Flyway直接复用当前数据源");
                assertNull(env.getProperty("spring.flyway.user"));
                assertNull(env.getProperty("spring.flyway.password"));
                assertEquals("true", env.getProperty("spring.flyway.validate-on-migrate"));
                assertEquals("true", env.getProperty("spring.flyway.clean-disabled"));
                assertEquals("false", env.getProperty("spring.flyway.baseline-on-migrate"));
                assertEquals("false", env.getProperty("spring.flyway.out-of-order"));
            }
            String configImport = env.getProperty("spring.config.import");
            assertNotNull(configImport, "DEV 通过 Nacos 配置中心加载动态参数");
            assertTrue(configImport.contains("optional:nacos:rigour-common.yml"),
                    "团队共享配置必须是 optional 导入，缺失不得阻断启动");
            assertTrue(configImport.contains(
                            "optional:nacos:" + env.getProperty("spring.application.name") + ".yml"),
                    "每服务可选 dataId 必须是 optional 导入");
            assertNotNull(env.getProperty("spring.application.name"));
            if (!resource.toString().contains("gateway-server")) {
                assertTrue(env.getProperty("spring.datasource.url").startsWith("jdbc:mysql://scdp-beijing-business-mysql:3306/rigour_"));
                assertEquals("scdp_dev_" + resource.getParent().getParent().getParent().getFileName()
                        .toString().replace("-server", ""), env.getProperty("spring.datasource.username"));
                assertThrows(IllegalArgumentException.class, () -> env.getProperty("spring.datasource.password"));
                env.getPropertySources().addFirst(new MapPropertySource("dev-credentials", Map.of("DB_PASSWORD", "test-only")));
                assertEquals("test-only", env.getProperty("spring.datasource.password"));
                if (!migrations) assertNull(env.getProperty("spring.flyway.password"));
                assertEquals("scdp-redis", env.getProperty("spring.data.redis.host"));
                assertEquals("6379", env.getProperty("spring.data.redis.port"));
            }
        }
    }

    @Test
    void localLoadsIndependentlyAndPersonalOverridesTakePrecedence() throws Exception {
        for (Path source : applicationResources()) {
            Path resource = Files.createDirectory(temporary.resolve(source.getParent().getParent().getParent().getFileName()));
            for (String file : List.of("application.yml", "application-local.yml")) {
                Files.copy(source.resolve(file), resource.resolve(file));
            }
            Path local = resource.resolve("application-local.yml");
            Files.writeString(local, Files.readString(local).replaceFirst("port: \\d+", "port: 28000")
                    + "\n---\nspring:\n  datasource:\n    url: jdbc:mysql://localhost:3306/personal_test\n");
            var env = load(resource, "local");
            assertEquals("28000", env.getProperty("server.port"));
            assertEquals("jdbc:mysql://localhost:3306/personal_test", env.getProperty("spring.datasource.url"));
            assertEquals("localhost:8848", env.getProperty("spring.cloud.nacos.server-addr"));
            assertEquals("true", env.getProperty("spring.cloud.nacos.discovery.register-enabled"),
                    "local 在独立命名空间注册");
            assertEquals("local", env.getProperty("spring.cloud.nacos.config.namespace"));
            assertEquals(env.getProperty("spring.cloud.nacos.config.namespace"),
                    env.getProperty("spring.cloud.nacos.discovery.namespace"),
                    "配置中心与注册中心必须使用同一命名空间，避免读到其他环境的动态参数");
            if (Files.isDirectory(source.resolve("db/migration"))) {
                assertEquals("true", env.getProperty("spring.flyway.enabled"));
                assertNull(env.getProperty("spring.flyway.url"),
                        "迁移必须复用个人覆盖后的数据源，不能保留独立的共享DEV地址");
            }
        }
    }

    @Test
    void productionDoesNotFallBackToDevOrInsecureAuthentication() throws Exception {
        for (Path resource : applicationResources()) {
            String text = Files.readString(resource.resolve("application-prod.yml"));
            assertFalse(text.contains("192.168.12.7"));
            assertFalse(text.contains("82.157.4.176"));
            var env = load(resource, "prod");
            if (resource.toString().contains("rg-scdp-crm")) {
                assertEquals("true", env.getProperty("rigour.crm.store-lifecycle.enabled"),
                        "生产门店保护期到期后须由现有任务主动核验归属");
            }
            assertEquals("nacos:8848", env.getProperty("spring.cloud.nacos.server-addr"));
            assertThrows(IllegalArgumentException.class, () -> env.getProperty("spring.cloud.nacos.password"));
            if (!resource.toString().contains("gateway-server")) {
                assertThrows(IllegalArgumentException.class, () -> env.getProperty("spring.datasource.url"));
            }
            if (resource.toString().contains("rg-scdp-iam")) {
                assertEquals("true", env.getProperty("server.servlet.session.cookie.secure"));
                assertEquals("false", env.getProperty("rigour.iam.oidc.server.allow-insecure-lan"));
            }
            env.getPropertySources().addFirst(new MapPropertySource("deployment", Map.of(
                    "NACOS_SERVER_ADDR", "127.0.0.1:8848",
                    "NACOS_USERNAME", "test-user",
                    "NACOS_PASSWORD", "test-only-password",
                    "NACOS_NAMESPACE", "scm-prod-test-id")));
            assertEquals("127.0.0.1:8848", env.getProperty("spring.cloud.nacos.server-addr"));
            assertEquals("test-user", env.getProperty("spring.cloud.nacos.username"));
            assertEquals("test-only-password", env.getProperty("spring.cloud.nacos.password"));
            assertEquals("scm-prod-test-id", env.getProperty("spring.cloud.nacos.discovery.namespace"));
            assertEquals("scm-prod-test-id", env.getProperty("spring.cloud.nacos.config.namespace"));
            assertEquals("false", env.getProperty("spring.flyway.enabled"));
        }
    }

    private static List<Path> applicationResources() throws Exception {
        try (var paths = Files.walk(ROOT.resolve("services"))) {
            return paths.filter(path -> path.endsWith("src/main/resources/application.yml"))
                    .map(Path::getParent).sorted().toList();
        }
    }

    private static StandardEnvironment load(Path resource, String profile) {
        var environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "spring.config.location", resource.resolve("application.yml").toUri().toString(),
                "spring.profiles.active", profile)));
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        return environment;
    }
}
