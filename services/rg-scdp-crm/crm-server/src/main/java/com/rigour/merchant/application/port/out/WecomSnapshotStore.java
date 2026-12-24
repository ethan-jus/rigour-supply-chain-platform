package com.rigour.merchant.application.port.out;

import java.time.Instant;
import com.rigour.integration.api.v1.model.WecomSnapshot.*;

public interface WecomSnapshotStore {
    Reply execute(Call call,Instant expires);
}
