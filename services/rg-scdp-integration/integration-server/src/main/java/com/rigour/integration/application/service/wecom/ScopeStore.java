package com.rigour.integration.application.service.wecom;

import static com.rigour.integration.application.service.wecom.ScopeModels.*;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import com.rigour.integration.api.v1.model.WecomScope.*;
import java.util.*;

public interface ScopeStore {
    record Lease(Result result,boolean acquired){}
    Lease begin(Domain d,UUID actor,Check check);
    Map<String,Binding> bindings(Domain d);
    void complete(Domain d,UUID run,Evidence evidence,Check check);
    void fail(Domain d,UUID run,String reason);
    boolean replay(Domain d,UUID actor,Confirm confirm);
    void validateCandidate(Domain d,Confirm confirm);
    void verifyStaff(Domain d,UUID run,String employee,long revision,long version);
    void pause(Domain d,UUID run);
    void bind(Domain d,UUID actor,Confirm confirm);
    Report report(Domain d,String filter,int page,int size,boolean identify);
    Decision resolve(Domain d,Request request);
}
