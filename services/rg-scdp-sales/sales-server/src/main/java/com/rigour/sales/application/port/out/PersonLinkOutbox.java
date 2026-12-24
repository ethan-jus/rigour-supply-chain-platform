package com.rigour.sales.application.port.out;

import com.rigour.merchant.api.v1.model.PersonLink.*;
import java.util.*;

public interface PersonLinkOutbox {
    List<Selection> claim(UUID tenant);
    void done(Selection selection,Receipt receipt);
    interface Transport {Receipt send(Envelope message);}
}
