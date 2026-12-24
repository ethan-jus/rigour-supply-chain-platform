package com.rigour.merchant.application.service;

import com.rigour.merchant.api.v1.model.StoreContactModels.Role;
import com.rigour.merchant.application.port.out.StoreReferenceClient;
import com.rigour.shared.core.exception.RequestValidationException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Null explicit roles preserves the legacy command and its idempotency key. */
public record ContactRoles(String first, List<Role> explicit) {
    private static final String DICT = "STORE_CONTACT_ROLE";

    public static Role text(String name) {
        String value = name.strip();
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return new Role("T_" + HexFormat.of().withUpperCase().formatHex(hash), value);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static ContactRoles normalize(String first, List<Role> roles) {
        if (roles == null) return new ContactRoles(name(first), null);
        if (roles.isEmpty()) throw new RequestValidationException("请至少保留一个门店角色");
        var unique = new LinkedHashMap<String, Role>();
        var names = new HashSet<String>();
        for (Role item : roles) {
            String value = name(item == null ? null : item.name());
            // Free text clients omit code. Never trust a client-supplied text digest.
            var role = item.code() == null ? text(value) : new Role(item.code(), value);
            if (!role.code().matches("D_[A-Z0-9_]{1,94}") && !role.equals(text(value)))
                throw new RequestValidationException("门店角色编码无效");
            var previous = unique.putIfAbsent(role.code(), role);
            if (previous == null ? !names.add(value) : !previous.equals(role))
                throw new RequestValidationException("门店角色名称与编码冲突");
        }
        var result = List.copyOf(unique.values());
        String head = result.getFirst().name();
        if (first != null && !head.equals(name(first))) throw new RequestValidationException("门店角色与首项不一致");
        return new ContactRoles(head, result);
    }

    private static String name(String name) {
        if (name == null || name.isBlank() || name.strip().length() > 50)
            throw new RequestValidationException("门店角色不能为空或超过50字");
        return name.strip();
    }

    public static void validateNew(String tenant, List<Role> roles, List<Role> existing, StoreReferenceClient reference) {
        var additions = roles.stream().filter(r -> r.code().startsWith("D_") && !existing.contains(r)).toList();
        if (additions.isEmpty()) return;
        var enabled = new HashSet<Role>();
        for (var dictionary : reference.dictionaries(tenant, List.of(DICT))) {
            if (!DICT.equals(dictionary.dictionary().dictionaryCode())) continue;
            for (var item : dictionary.items()) {
                if (item.enabled() && !item.alias() && DICT.equals(item.dictionaryCode()))
                    enabled.add(new Role("D_" + item.dictionaryItemCode().toUpperCase(Locale.ROOT), item.dictionaryItemName()));
            }
        }
        if (!enabled.containsAll(additions)) throw new RequestValidationException("门店角色已停用或名称变化，请刷新后重新选择");
    }
}
