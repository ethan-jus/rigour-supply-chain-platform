package com.rigour.merchant.application.service;

import com.rigour.shared.core.exception.RequestValidationException;
import java.util.Locale;

final class ContactEmail {
    private ContactEmail() {}

    static String normalize(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.strip();
        if (value.length() > 200) throw new RequestValidationException("邮箱不能超过200字符");
        String[] parts = value.split("@", -1);
        if (raw.chars().anyMatch(Character::isISOControl) || parts.length != 2 || parts[0].length() > 64
                || !parts[0].matches("[A-Za-z0-9_+%-]+(?:[.][A-Za-z0-9_+%-]+)*")
                || !parts[1].matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:[.][A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+"))
            throw new RequestValidationException("请填写单个有效的英文邮箱，如 name+tag@example.com");
        return parts[0] + "@" + parts[1].toLowerCase(Locale.ROOT);
    }

    static void requireWrite(boolean enabled) {
        if (!enabled) throw new RequestValidationException("邮箱编辑暂未开放，请确认客户端版本或稍后重试");
    }
}
