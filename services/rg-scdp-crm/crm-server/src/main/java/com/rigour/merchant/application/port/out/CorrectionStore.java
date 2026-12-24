package com.rigour.merchant.application.port.out;

import com.rigour.merchant.api.v1.model.MatchCorrection.*;
import com.rigour.merchant.api.v1.model.PersonLink.Check;
import com.rigour.merchant.application.port.out.PersonLinkStore.*;
import java.util.*;

public interface CorrectionStore {
    boolean fromCase(String tenant,String decision);
    List<Subject> list(Rights rights);
    Preview preview(Rights rights,Change change);
    Result replay(Rights rights,Commit cmd);
    Check prepare(Rights rights,Commit cmd);
    Result commit(Rights rights,Commit cmd,Live live);
    Result retry(Rights rights,Replay cmd);
}
