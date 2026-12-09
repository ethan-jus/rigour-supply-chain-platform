package com.rigour.tenant.iam.api.v1.model;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/** Correlates reported App installations across logins and punches. */
public final class WorkbenchInstallation {
    private static final Pattern NATIVE = Pattern.compile("app-crm-[0-9a-z]{1,16}-[0-9a-z]{1,32}");
    private static final String PREFIX = "app:v1:";
    private WorkbenchInstallation() {}

    public record LoginQuery(String employeeCode, java.time.LocalDate date) {}
    public record LoginEvent(java.time.Instant occurredAt, String deviceNumber) {}

    public static byte[] fingerprint(String instance) {
        return instance != null && NATIVE.matcher(instance).matches() ? sha256(instance) : null;
    }

    public static String punchHash(String instance, String legacy) {
        byte[] digest = fingerprint(instance);
        if (digest != null) return PREFIX + HexFormat.of().formatHex(digest);
        return legacy != null && !legacy.toLowerCase(Locale.ROOT).startsWith(PREFIX) ? legacy : null;
    }

    public static boolean collected(String hash) {
        return hash != null && hash.startsWith(PREFIX) && hash.length() == PREFIX.length() + 64;
    }

    public static String number(UUID tenant, String punchHash) {
        return collected(punchHash) ? display(tenant, punchHash.substring(PREFIX.length())) : null;
    }

    public static String number(UUID tenant, byte[] fingerprint) {
        return fingerprint == null ? null : display(tenant, HexFormat.of().formatHex(fingerprint));
    }

    private static String display(UUID tenant, String digest) {
        String hex = HexFormat.of().withUpperCase().formatHex(sha256(tenant + "/" + digest), 0, 8);
        return "D-" + hex.substring(0,4) + "-" + hex.substring(4,8) + "-" + hex.substring(8,12) + "-" + hex.substring(12);
    }

    private static byte[] sha256(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
