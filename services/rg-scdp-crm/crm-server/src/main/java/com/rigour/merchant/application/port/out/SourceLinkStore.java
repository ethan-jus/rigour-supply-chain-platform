package com.rigour.merchant.application.port.out;

import com.rigour.merchant.api.v1.model.SourceLink.*;
import com.rigour.merchant.application.service.StoreScope;
import java.util.*;

public interface SourceLinkStore {
    record Binding(UUID id, long revision, String hash, String location, String customerId) {}
    String region(String tenant);
    List<Binding> bindings(String tenant);
    Directory directory(List<StoreScope> scopes);
    Map<String, Preview> previews(List<StoreScope> scopes, Set<String> ids, boolean writable);
    void decide(List<StoreScope> scopes, Decision decision, List<History> history);
    List<Entry> sources(String tenant, String storeId, List<History> history);
    List<Target> lookup(List<StoreScope> scopes, String code, String sourceCode, Set<String> customers,
                        List<History> history);

    interface Orders {
        OrderSnapshot orderDates(String tenant);
        List<History> history(String region);
        List<History> linked(String storeId, String code);
    }
}
