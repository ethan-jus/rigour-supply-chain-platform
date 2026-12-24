package com.rigour.merchant.application.port.out;

import com.rigour.merchant.api.v1.model.PersonLink;
import com.rigour.merchant.api.v1.model.ReviewCase.*;
import com.rigour.merchant.application.port.out.PersonLinkStore.*;
import java.util.*;

public interface ReviewCaseStore {
    record Step(Item item,Impact impact,PersonLink.Command link,String fingerprint,long expires){}
    record Plan(List<Step> steps,String digest){}
    Page sources(List<com.rigour.merchant.application.service.StoreScope> scopes,String city,int page,int size,boolean export);
    Page list(Rights rights,String store,String city,String state,int page,int size,boolean export);
    List<Result> replay(Rights rights,Command cmd);
    Plan plan(Rights rights,Command cmd);
    Preview preview(Rights rights,Command cmd);
    List<Result> commit(Rights rights,Command cmd,Plan plan,Map<UUID,Live> live);
}
