package com.rigour.merchant.application.port.out;

import com.rigour.merchant.api.v1.model.StoreReminders.*;
import com.rigour.merchant.application.service.StoreScope;
import java.time.Instant;
import java.util.function.Supplier;

public interface StoreReminderStore {
    record Rules(int firstHours, int noOrderDays, int revisitDays, int dueSoonHours) {}
    record Cursor(Instant time, long id) {}
    Summary summary(StoreScope read, Rules rules, Instant now);
    Page page(StoreScope read, StoreScope write, Rules rules, Instant now, String kind, Cursor cursor, int size);
    Receipt recordContact(StoreScope read, StoreScope write, Rules rules, Supplier<Instant> now, String storeId, RecordContact command);
}
