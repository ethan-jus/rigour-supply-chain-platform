package com.rigour.sales.infrastructure.persistence;

import com.rigour.merchant.api.v1.model.StoreVisitFieldworkModels.Accepted;

final class SalesVisitSummary {
    private SalesVisitSummary() {}
    static String format(String outcome,String name,String phone,String intention,String note,Accepted fieldwork) {
        if(fieldwork!=null) return fieldworkSummary(fieldwork,note);
        return ("CONTACTED".equals(outcome)?"已接触负责人":"未接触负责人："+outcome)
                +(name==null?"":"；联系人："+name)
                +(phone==null?"":"；电话："+phone)
                +(intention==null?"":"；意向："+intention)
                +(note==null?"":"；说明："+note);
    }
    private static String label(Accepted value,String dictionary,String code) {
        return value.labels().getOrDefault(dictionary+":"+code,code==null?"":code);
    }
    private static String fieldworkSummary(Accepted value,String note) {
        var d=value.draft();var parts=new java.util.ArrayList<String>();
        parts.add(label(value,"VISIT_CONTACT_OUTCOME",d.contactOutcome()));
        parts.add(label(value,"CRM_STORE_BUSINESS_STATUS",d.businessStatus()));
        parts.add(label(value,"STORE_BUSINESS_TYPE",d.businessTypeCode()));
        if(!value.contacts().isEmpty())parts.add("接待人："+value.contacts().stream().map(c->c.name()+"（"+c.role()+"）").collect(java.util.stream.Collectors.joining("、")));
        if(d.noIntention())parts.add("暂无合作意向");
        for(var b:d.businesses())parts.add(label(value,"BUSINESS_LINE",b.businessLineCode())+"："+
                (b.cooperationStatus()!=null&&!b.cooperationStatus().isBlank()?label(value,"CUSTOMER_COOP_STATUS",b.cooperationStatus()):label(value,"CUSTOMER_INTENTION_LEVEL",b.intentionLevel())));
        if(d.noContactReason()!=null&&!d.noContactReason().isBlank())parts.add(label(value,"VISIT_NO_CONTACT_REASON",d.noContactReason()));
        if(note!=null&&!note.isBlank())parts.add(note);
        String summary=String.join("；",parts);
        // The structured snapshot remains complete; the existing CRM summary is VARCHAR(2000).
        return summary.codePointCount(0,summary.length())<=2000?summary:summary.substring(0,summary.offsetByCodePoints(0,1999))+"…";
    }
}
