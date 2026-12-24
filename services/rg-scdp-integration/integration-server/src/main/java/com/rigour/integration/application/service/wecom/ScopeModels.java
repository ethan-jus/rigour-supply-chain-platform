package com.rigour.integration.application.service.wecom;

import java.time.Instant;
import java.util.*;
import com.rigour.hr.api.v1.model.WecomStaff.Staff;

public final class ScopeModels {
    private ScopeModels(){}
    public record Check(UUID requestId,String scopeId,UUID acceptShrinkRun,String reason) {}
    public record Confirm(UUID requestId,String scopeId,UUID runId,String employeeId,long employeeRevision,
                          long bindingRevision,String userid,String evidence) {}
    public record Choice(String scopeId,String label,String corpId,String agentId,String departmentId,
                         boolean callbackReady,boolean canCheck,boolean canBind,boolean canIdentify) {}
    public record Result(UUID runId,String state) {}
    public record Member(String employeeId,String code,String name,String departmentId,String department,
                         long employeeRevision,String userid,long bindingRevision,boolean visible,boolean activated,
                         boolean followEnabled,String reason) {
        public Member redact(){return new Member(employeeId,code,name,departmentId,department,employeeRevision,null,
                bindingRevision,visible,activated,followEnabled,reason);}
    }
    public record Report(UUID runId,String state,String error,boolean paused,long generation,Instant lastSuccessAt,
                         Instant observedAt,int staff,int aligned,int candidates,int gaps,int unknown,int extra,
                         int removed,int total,List<Member> items){}
    public record Binding(String userid,long revision){}
    public record StaffList(long version,List<Staff> people){}
    public record User(String id,String name,boolean active,boolean inDepartment){}
    public record Roster(boolean enabled,Set<String> members,Set<String> visible,Set<String> followers){}
    public record Evidence(long version,String rosterHash,List<Member> rows){}
    public static final class Failure extends RuntimeException {
        public Failure(String code){super(code);}
    }
}
