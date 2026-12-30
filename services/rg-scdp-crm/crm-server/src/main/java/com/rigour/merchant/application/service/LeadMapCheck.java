package com.rigour.merchant.application.service;

import com.rigour.merchant.api.v1.model.StoreModels.LeadCommand;
import com.rigour.merchant.api.v1.model.StoreModels.Poi;
import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/** Evidence for the current proposal only, calculated from a fresh provider response. */
public record LeadMapCheck(Poi match, String reason, boolean conflict) {
    public static LeadMapCheck missing() {
        return new LeadMapCheck(null, "高德在所选地区未查到与提报店名一致的门店", false);
    }

    static LeadMapCheck evaluate(LeadCommand command, List<Poi> results, List<String> districtPath) {
        var matches = new LinkedHashMap<String,Poi>();
        String name = normalized(command.name()), address = streetAddress(command.address(),districtPath);
        boolean sameName = false;
        for (Poi p : results) {
            if (p == null || p.id() == null || !p.id().matches("[A-Za-z0-9]{1,64}") ||
                    p.longitude() == null || p.latitude() == null || p.longitude().abs().doubleValue()>180 || p.latitude().abs().doubleValue()>90 ||
                    !command.areaCode().equals(p.areaCode()) || !name.equals(normalized(p.name()))) continue;
            sameName = true;
            if (address.equals(streetAddress(p.address(),districtPath))) matches.put(p.id(),p);
        }
        if (!sameName) return missing();
        if (matches.isEmpty()) return new LeadMapCheck(null, "所选地区有同名门店，但详细地址与提报不一致", true);
        if (matches.size() > 1) return new LeadMapCheck(null, "所选地区有多个同名同址的高德门店记录", true);
        Poi p = matches.values().iterator().next();
        if (command.amapPoiId() != null && !command.amapPoiId().equals(p.id()))
            return new LeadMapCheck(null, "匹配结果与所选高德门店不一致", true);
        if (!detailedAddress(address,command.name()))
            return new LeadMapCheck(null,"高德候选的门牌或分店信息不足",false);
        return new LeadMapCheck(p, "高德门店 " + p.id() + "，所选地区内店名和详细地址唯一匹配", false);
    }

    public static boolean detailedAddress(String address, String name) {
        String value = normalized(address);
        return value.length() >= 5 && (value.matches(".*[0-9一二三四五六七八九十]+(?:号|栋|幢|座|楼|层|室|铺|弄|单元).*")
                || value.matches(".*[路街巷弄道][0-9]+.*")
                || value.matches(".+(大厦|写字楼|广场)[0-9]{3,5}")
                || (normalized(name).matches(".*[(][^()]+店[)].*") && value.matches(".*(路|街|巷|广场|商场|商厦|中心).*")));
    }

    private static String streetAddress(String value, List<String> districtPath) {
        String street=normalized(value);
        // Only remove official enclosing divisions, in geographic order. Keep every branch and house number.
        for (String area : districtPath) {
            String prefix=normalized(area);
            if (!prefix.isEmpty() && street.startsWith(prefix)) street=street.substring(prefix.length());
        }
        return street;
    }

    public static String normalized(String value) {
        return value == null ? "" : Normalizer.normalize(value, Normalizer.Form.NFKC)
                .replaceAll("[\\s\\p{Z}]+","").toLowerCase(Locale.ROOT);
    }
}
