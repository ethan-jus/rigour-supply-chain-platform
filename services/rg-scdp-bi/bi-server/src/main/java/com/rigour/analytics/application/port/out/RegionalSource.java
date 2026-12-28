package com.rigour.analytics.application.port.out;

import com.rigour.merchant.api.v1.model.RegionalReach.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import java.util.*;

public interface RegionalSource {
    AdminDivisionCatalog catalog(UUID tenant);
    Counts reach(UUID tenant, Request request);
}
