package com.rigour.shared.export;

import com.rigour.shared.core.api.ApiResponse;

import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ContentDisposition;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

public abstract class ExportEndpoints {
    protected ExportJobs jobs;

    @Autowired
    void configure(
            org.springframework.beans.factory.ObjectProvider<StringRedisTemplate> redisTemplates,
            Environment env,
            javax.sql.DataSource database) {
        var redis = redisTemplates.getIfUnique();
        var prefix =
                env.getProperty(
                        "rigour.export.namespace", String.join("-", env.getActiveProfiles()));
        var dir =
                Path.of(
                        env.getProperty(
                                "rigour.export.directory", System.getProperty("java.io.tmpdir")),
                        "rigour-exports",
                        env.getProperty("spring.application.name", getClass().getSimpleName()));
        jobs =
                new ExportJobs(
                        new ExportCapacity(redis, prefix),
                        dir,
                        () ->
                                redis != null
                                        && env.getProperty(
                                                "rigour.export.enabled", Boolean.class, true)
                                        && idleCapacity(database),
                        () -> env.getProperty("rigour.export.images-enabled", Boolean.class, true));
    }

    private static boolean idleCapacity(javax.sql.DataSource database) {
        if (!(database instanceof com.zaxxer.hikari.HikariDataSource ds)) return true;
        var pool = ds.getHikariPoolMXBean();
        if (pool == null) return true;
        int max = ds.getMaximumPoolSize();
        return pool.getThreadsAwaitingConnection() == 0
                && pool.getActiveConnections() < Math.max(1, max - 1);
    }

    @GetMapping
    public ApiResponse<List<ExportJobs.Status>> list() {
        return ApiResponse.success(jobs.list());
    }

    @DeleteMapping("/{id}")
    public ApiResponse<ExportJobs.Status> cancel(@PathVariable UUID id) {
        return ApiResponse.success(jobs.cancel(id));
    }

    @GetMapping("/{id}/download")
    public void download(@PathVariable UUID id, HttpServletResponse response) throws IOException {
        jobs.download(
                id,
                (name, bytes) -> {
                    response.setHeader("Cache-Control", "private, no-store");
                    response.setHeader("X-Content-Type-Options", "nosniff");
                    response.setContentType("application/octet-stream");
                    response.setContentLengthLong(bytes);
                    response.setHeader(
                            "Content-Disposition",
                            ContentDisposition.attachment()
                                    .filename(name, StandardCharsets.UTF_8)
                                    .build()
                                    .toString());
                    return response.getOutputStream();
                });
    }

    @PreDestroy
    void shutdown() {
        if (jobs != null) jobs.close();
    }
}
