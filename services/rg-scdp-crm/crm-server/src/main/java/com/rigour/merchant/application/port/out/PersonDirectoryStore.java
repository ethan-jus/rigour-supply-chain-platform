package com.rigour.merchant.application.port.out;

import com.rigour.merchant.api.v1.model.PersonDirectory.*;
import com.rigour.merchant.application.service.StoreScope;
import java.util.List;

public interface PersonDirectoryStore {
    record Rights(StoreScope person, StoreScope view, StoreScope status) {}
    record Window(long upper, long before, String revision, long expiry) {}
    record Result(List<Person> items, int total, long upper, Long next, String revision,
                  long lease, java.util.Set<java.util.UUID> batches, String status, boolean email,
                  List<Option> cities, List<Option> owners, List<String> roles, Stats stats) {
        public Result(List<Person> items, int total, long upper, Long next, String revision,
                      long lease, java.util.Set<java.util.UUID> batches, String status, boolean email,
                      List<Option> cities, List<Option> owners) {
            this(items, total, upper, next, revision, lease, batches, status, email, cities, owners, List.of(), null);
        }
    }
    // Owner codes are internal and must be replaced with authorized display names before serialization.
    Result read(Rights rights, Query query, String detailId, Window window, long now);
    void recheck(String tenant, java.util.Set<java.util.UUID> batches);
}
