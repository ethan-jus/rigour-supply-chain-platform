package com.rigour.merchant.application.port.out;

import com.rigour.tenant.iam.api.v1.model.ReviewRoute.Query;
import java.util.*;

public interface ReviewDispatch {
    record Adder(String id,String code){}
    record Seed(String tenant,String city,String version,List<String> area,String store,String owner,String ownerCode,
            String identity,String domain,String key,String contact,String source,long added,UUID selection,long revision,
            String fingerprint,boolean conflict,boolean expired,List<Adder> adders){}
    record Route(String employee,String reason){}
    interface Directory {String eligible(Query query);}
    List<UUID> pending(String tenant,String cursor);
    List<UUID> children(String tenant,String cursor);
    Seed child(String tenant,UUID id);
    void assignChild(UUID id,Seed seed,Route route,long deadline);
    Seed load(String tenant,UUID selection);
    void assign(Seed seed,Route route,long deadline);
}
