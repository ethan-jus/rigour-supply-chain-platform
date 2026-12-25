package com.rigour.merchant.application.port.out;

import com.rigour.merchant.application.service.StoreScope;
import com.rigour.merchant.api.v1.model.PersonLink.*;
import java.util.*;

public interface PersonLinkStore {
    record Rights(String store,String view,StoreScope writer,List<StoreScope> scopes){
        public String tenant(){return writer.access().tenantId();}
        public String actor(){return writer.access().userId();}
        public boolean readOnly(){return switch(writer.access().action()){
            case "crm:store:library-read","crm:pool:private-read","crm:pool:team-read" -> true;
            default -> false;
        };}
        public boolean mine(){return "MINE".equals(view);}
    }
    record Live(Check check,long until){}
    interface Verifier {Receipt send(Envelope body);}
    String receive(Selection selection,String digest);
    Options options(Rights rights,String source,String cursor,String identity);
    Check prepare(Rights rights,Command command);
    Confirmed confirm(Rights rights,Command command,Check check,long until);
}
