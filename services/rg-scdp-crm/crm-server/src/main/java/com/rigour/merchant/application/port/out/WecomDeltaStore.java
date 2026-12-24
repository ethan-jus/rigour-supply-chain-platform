package com.rigour.merchant.application.port.out;

import com.rigour.integration.api.v1.model.WecomDelta.*;
import java.time.Instant;

public interface WecomDeltaStore {
    Ack apply(Command command,Instant expires,String digest);
    void reject(Command command,String digest,String reason);
}
