package com.rigour.integration.infrastructure.config;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 高德 Web 服务配置；key 只从运行环境注入，不写入 Git/Nacos/日志。 */
@ConfigurationProperties(prefix = "rigour.amap")
public class AmapProperties {

    private String baseUrl = "https://restapi.amap.com/v3";
    private volatile String webKey;
    private volatile boolean webServiceEnabled = true;
    private volatile boolean searchEnabled = true;
    private volatile boolean reverseEnabled = true;

    public boolean isWebServiceEnabled() { return webServiceEnabled; }
    public void setWebServiceEnabled(boolean enabled) { webServiceEnabled = enabled; }
    public boolean isSearchEnabled() { return searchEnabled; }
    public void setSearchEnabled(boolean enabled) { searchEnabled = enabled; }
    public boolean isReverseEnabled() { return reverseEnabled; }
    public void setReverseEnabled(boolean enabled) { reverseEnabled = enabled; }

    /** 仅控制服务端 Web 请求，端上底图、设备定位和本地坐标换算独立。 */
    public boolean isEndpointEnabled(String endpoint) {
        return webServiceEnabled && switch (endpoint) {
            case "text", "around", "detail" -> searchEnabled;
            case "reverse" -> reverseEnabled;
            default -> false;
        };
    }
    private Duration connectTimeout = Duration.ofSeconds(3);
    private Duration readTimeout = Duration.ofSeconds(5);
    private Duration nearbyCacheTtl = Duration.ofMinutes(5);
    private int nearbyCacheMaxEntries = 500;

    private volatile boolean providerResultCacheEnabled;
    private Map<String,Integer> qps = Map.of();
    private Map<String,Integer> dailyBudget = Map.of();

    public boolean isProviderResultCacheEnabled() { return providerResultCacheEnabled; }
    public void setProviderResultCacheEnabled(boolean enabled) { providerResultCacheEnabled = enabled; }
    public Map<String,Integer> getQps() { return qps; }
    public void setQps(Map<String,Integer> qps) { this.qps = Map.copyOf(qps); }
    public Map<String,Integer> getDailyBudget() { return dailyBudget; }
    public void setDailyBudget(Map<String,Integer> dailyBudget) { this.dailyBudget = Map.copyOf(dailyBudget); }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getWebKey() {
        return webKey;
    }

    public void setWebKey(String webKey) {
        this.webKey = webKey;
    }

    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
    }

    public Duration getReadTimeout() {
        return readTimeout;
    }

    public void setReadTimeout(Duration readTimeout) {
        this.readTimeout = readTimeout;
    }

    public Duration getNearbyCacheTtl() {
        return nearbyCacheTtl;
    }

    public void setNearbyCacheTtl(Duration nearbyCacheTtl) {
        this.nearbyCacheTtl = nearbyCacheTtl;
    }

    public int getNearbyCacheMaxEntries() {
        return nearbyCacheMaxEntries;
    }

    public void setNearbyCacheMaxEntries(int nearbyCacheMaxEntries) {
        this.nearbyCacheMaxEntries = nearbyCacheMaxEntries;
    }
}
