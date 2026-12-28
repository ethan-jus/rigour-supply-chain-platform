package com.rigour.analytics.api.controller;

import com.rigour.analytics.application.service.RegionalDisplayService;
import com.rigour.analytics.application.service.RegionalDisplayService.Display;
import com.rigour.analytics.application.port.out.RegionalDisplayStore.Device;
import com.rigour.shared.core.api.ApiResponse;
import jakarta.servlet.http.HttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Duration;

import com.rigour.analytics.application.port.out.RegionalDisplayStore.Plan;
import com.rigour.analytics.application.service.RegionalCoverage.Report;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class RegionalDisplayController {
    public static final String SCREEN = "/api/v1/analytics/regional-display";
    private static final String MANAGE = "/api/v1/analytics/supply/dashboard/regional-devices";
    private static final String COOKIE = "__Secure-rg-display";
    private final SecureRandom random = new SecureRandom();
    private final RegionalDisplayService service;

    public RegionalDisplayController(RegionalDisplayService service) {
        this.service = service;
    }

    @GetMapping(SCREEN)
    public ApiResponse<Display> display(
            @CookieValue(name = COOKIE, required = false) String secret,
            @RequestParam(defaultValue = "month") String period,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required=false) String metric, HttpServletResponse response) throws NoSuchAlgorithmException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        if (secret == null || !secret.matches("[a-zA-Z0-9_-]{43}")) {
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            cookie(response, secret, Duration.ofMinutes(15));
            return ApiResponse.success(Display.pairing(code(secret)));
        }
        Display result = service.read(code(secret), period, from, to);
        // 旧版屏仍按客户人数或户数标注，刷新新版前不混用口径。
        if ("READY".equals(result.state()) && !"stores-v2".equals(metric)) return ApiResponse.success(Display.status("WAITING"));
        switch (result.state()) {
            case "REVOKED" -> cookie(response, "", Duration.ZERO);
            case "READY", "WAITING", "CONFIGURE" -> cookie(response, secret, Duration.ofDays(30));
        }
        return ApiResponse.success(result);
    }

    private static String code(String secret) throws NoSuchAlgorithmException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.US_ASCII));
        return HexFormat.of().withUpperCase().formatHex(digest, 0, 10);
    }

    private static void cookie(HttpServletResponse response, String value, Duration lifetime) {
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(COOKIE, value)
                .path(SCREEN).secure(true).httpOnly(true).sameSite("Strict").maxAge(lifetime).build().toString());
    }

    public record DeviceRequest(String code, String name) {}

    private static final String CONTACTS = "/api/v1/analytics/supply/dashboard/regional-reach";

    @GetMapping(CONTACTS)
    public ApiResponse<Report> report(@RequestParam(required=false) java.time.LocalDate from,
            @RequestParam java.time.LocalDate to, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        return ApiResponse.success(service.report(from,to));
    }

    @PostMapping(CONTACTS)
    public ApiResponse<Boolean> save(@RequestBody Plan submission) {
        return ApiResponse.success(service.save(submission));
    }

    @GetMapping(MANAGE)
    public ApiResponse<List<Device>> devices() {
        return ApiResponse.success(service.devices());
    }

    @PostMapping(MANAGE + "/bind")
    public ApiResponse<Boolean> bind(@RequestBody DeviceRequest request) {
        return ApiResponse.success(service.bind(request.code(), request.name()));
    }

    @PostMapping(MANAGE + "/disable")
    public ApiResponse<Boolean> disable(@RequestBody DeviceRequest request) {
        return ApiResponse.success(service.disable(request.code()));
    }
}
