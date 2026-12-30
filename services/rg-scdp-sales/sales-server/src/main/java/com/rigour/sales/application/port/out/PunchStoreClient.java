package com.rigour.sales.application.port.out;

import com.rigour.merchant.api.v1.model.PunchStoreReferences.Match;
import com.rigour.merchant.api.v1.model.PunchStoreReferences.Point;
import java.util.List;

public interface PunchStoreClient {
    List<Match> lookup(List<Point> points);
}
