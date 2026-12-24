package com.rigour.sales.application.port.out;

import com.rigour.merchant.api.v1.model.WecomScene.*;
import java.util.*;

public interface VisitSceneStore {
    record Staff(String tenant,String actor,String employee,UUID profile,String code){}
    Visit current(Staff staff,UUID capture,boolean watch);
    Selected select(Staff staff,Call call,Grant grant,Candidate choice,long until);
    List<Visit> ended();
    void acknowledged(Visit visit);
}
