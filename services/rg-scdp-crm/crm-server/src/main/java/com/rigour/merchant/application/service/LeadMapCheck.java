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
        return new LeadMapCheck(null, "附近未找到可核实的高德门店", false);
    }

    static LeadMapCheck evaluate(LeadCommand command, double lng, double lat, List<Poi> nearby) {
        var candidates = new LinkedHashMap<String,Poi>();
        String name = normalized(command.name()), address = normalized(command.address());
        for (Poi p : nearby) {
            if (p == null || p.id() == null || !p.id().matches("[A-Za-z0-9]{1,64}") ||
                    p.longitude() == null || p.latitude() == null || p.longitude().abs().doubleValue()>180 || p.latitude().abs().doubleValue()>90 || !command.areaCode().equals(p.areaCode())) continue;
            if (StorePoolService.distance(lng,lat,p.longitude().doubleValue(),p.latitude().doubleValue()) > 100) continue;
            if (name.equals(normalized(p.name())) || address.equals(normalized(p.address()))) candidates.put(p.id(),p);
        }
        if (candidates.isEmpty()) return missing();
        if (candidates.size() > 1) return new LeadMapCheck(null, "附近有多个同名或同址的高德门店", true);
        Poi p = candidates.values().iterator().next();
        if (!name.equals(normalized(p.name())) || !address.equals(normalized(p.address()))
                || (command.amapPoiId() != null && !command.amapPoiId().equals(p.id())))
            return new LeadMapCheck(null, "高德门店与提报的店名、详细地址或所选门店不一致", true);
        if (!detailedAddress(command.address(),command.name()))
            return new LeadMapCheck(null,"高德候选的门牌或分店信息不足",false);
        return new LeadMapCheck(p, "高德门店 " + p.id() + "，同区、100米内唯一同名同址", false);
    }

    public static boolean detailedAddress(String address, String name) {
        String value = normalized(address);
        return value.length() >= 5 && (value.matches(".*[0-9一二三四五六七八九十]+(?:号|栋|幢|座|楼|层|室|铺|弄|单元).*")
                || value.matches(".*[路街巷弄道][0-9]+.*")
                || (normalized(name).matches(".*[(][^()]+店[)].*") && value.matches(".*(路|街|巷|广场|商场|商厦|中心).*")));
    }

    private static String normalized(String value) {
        return value == null ? "" : Normalizer.normalize(value, Normalizer.Form.NFKC)
                .replaceAll("[\\s\\p{Z}]+","").toLowerCase(Locale.ROOT);
    }
}
