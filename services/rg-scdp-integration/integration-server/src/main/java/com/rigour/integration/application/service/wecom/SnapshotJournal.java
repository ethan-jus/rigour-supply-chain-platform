package com.rigour.integration.application.service.wecom;

import static com.rigour.integration.api.v1.model.WecomSnapshot.*;
import com.rigour.integration.api.v1.model.WecomScope.Request;
import com.rigour.integration.application.service.wecom.ScopeConfig.Domain;
import java.util.*;

public interface SnapshotJournal {
    record Staff(Request request,String name){
        @Override public String toString(){return "[staff]";}
    }
    record Listing(String cursor,String next,List<String> ids){
        @Override public String toString(){return "[list]";}
    }
    record Gap(String external,String change,long time,long sequence,String digest,boolean ambiguous){
        public boolean deletion(){return Set.of("del_follow_user","del_external_contact").contains(change);}
        @Override public String toString(){return "[gap]";}
    }
    List<Staff> staff(Domain d);
    Run start(Domain d,Staff staff,String mode);
    void renew(Run r);
    void list(Run r,int pass,int no,Listing page,String key);
    List<Gap> gaps(Run r);
    void freeze(Run r,Page page,DeltaStore.Stamp stamp,String key);
    Seal seal(Run r,String listDigest);
    Page load(Run r,int number);
    void record(Run r,int number,Proof proof);
    boolean replay(Run r,Seal seal);
    void complete(Run r);
    void stop(Run r,String reason);
}
