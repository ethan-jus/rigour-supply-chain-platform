package com.rigour.shared.export;

import jakarta.servlet.*;
import jakarta.servlet.http.*;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.Semaphore;

@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class ExportWebConfiguration {
    @Bean
    FilterRegistrationBean<Guard> legacyExportGuard(Environment env) {
        return new FilterRegistrationBean<>(new Guard(env));
    }

    /** Existing synchronous endpoints only. Never queue a servlet thread behind another export. */
    static final class Guard extends OncePerRequestFilter {
        private static final Set<String> ROUTES =
                Set.of(
                        "export",
                        "export-selection",
                        "export-selected",
                        "performance-export",
                        "report-export",
                        "export.xlsx",
                        "export.csv");
        private final Semaphore slot = new Semaphore(1);
        private final Environment env;

        Guard(Environment env) {
            this.env = env;
        }

        @Override
        protected boolean shouldNotFilter(HttpServletRequest request) {
            String path = request.getRequestURI();
            if (!("GET".equals(request.getMethod()) || "POST".equals(request.getMethod())))
                return true;
            if (path.endsWith("/hr/payroll/commission-review")
                    || path.endsWith("/hr/payroll/commission-review-report")) return false;
            if (path.contains("/cost-dashboard/exports"))
                return !(path.endsWith("/download") || "POST".equals(request.getMethod()));
            return !ROUTES.contains(path.substring(path.lastIndexOf('/') + 1));
        }

        @Override
        protected void doFilterInternal(
                HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws IOException, ServletException {
            if (!available(env) || !slot.tryAcquire()) {
                res.setStatus(429);
                res.setHeader("Retry-After", "15");
                res.setContentType("application/json;charset=UTF-8");
                res.getWriter()
                        .write(
                                """
                                {"code":"EXPORT_BUSY","message":"导出繁忙或暂时停用，请稍后重试"}
                                """);
                return;
            }
            try {
                chain.doFilter(req, res);
            } finally {
                slot.release();
            }
        }
    }

    static boolean available(Environment env) {
        Runtime rt = Runtime.getRuntime();
        return env.getProperty("rigour.export.enabled", Boolean.class, true)
                && rt.totalMemory() - rt.freeMemory() <= rt.maxMemory() * 0.90;
    }
}
