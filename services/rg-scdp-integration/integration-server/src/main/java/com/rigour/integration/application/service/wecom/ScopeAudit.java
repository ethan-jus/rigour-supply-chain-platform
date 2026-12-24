package com.rigour.integration.application.service.wecom;

import static com.rigour.integration.application.service.wecom.ScopeModels.*;
import static com.rigour.integration.application.service.wecom.ScopeConfig.*;
import com.rigour.hr.api.v1.model.WecomStaff.*;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class ScopeAudit {
    private final ScopeSources sources;
    public ScopeAudit(ScopeSources sources) { this.sources=sources; }

    StaffList staff(Domain d) {
        var all=new ArrayList<Staff>();
        var seen=new HashSet<String>();
        String cursor="0";
        Long version=null;
        for (int i=0;i<100;i++) {
            var page=sources.staff(d,cursor,version);
            if (version!=null && page.version()!=version || page.items().size()>100) throw new Failure("HR_DRIFT");
            version=page.version();
            for (var p:page.items()) {
                if (!d.departmentId().equals(p.departmentId()) || !number(p.employeeId()) || !seen.add(p.employeeId()))
                    throw new Failure("HR_DRIFT");
                all.add(p);
            }
            if (page.complete()) {
                if (all.isEmpty() || page.next()!=null) throw new Failure("HR_EMPTY");
                return new StaffList(version,List.copyOf(all));
            }
            if (page.items().isEmpty() || !page.items().getLast().employeeId().equals(page.next())
                    || Long.parseLong(page.next())<=Long.parseLong(cursor)) throw new Failure("HR_PAGE");
            cursor=page.next();
        }
        throw new Failure("HR_PAGE");
    }

    Evidence scan(Domain d,UUID run,Map<String,Binding> bindings) {
        var staff=staff(d);
        var directory=sources.directory(d);
        var roster=directory.roster();
        if (!roster.enabled() || roster.members().isEmpty()) throw new Failure("EMPTY_DIRECTORY");
        Map<String,String> candidates=new HashMap<>();
        Map<String,String> owners=new HashMap<>();
        bindings.forEach((employee,b)->owners.put(b.userid(),employee));
        var pending=staff.people().stream().filter(p->p.assigned() && !bindings.containsKey(p.employeeId())).toList();
        for (int start=0;start<pending.size();start+=100) {
            Map<String,Long> revisions=new HashMap<>();
            pending.subList(start,Math.min(start+100,pending.size())).forEach(p->revisions.put(p.employeeId(),p.revision()));
            var values=sources.numbers(d,new Verify(run,d.departmentId(),staff.version(),Instant.now().plusSeconds(30),revisions)).values();
            if (!revisions.keySet().equals(values.keySet())) throw new Failure("HR_DRIFT");
            for (var entry:values.entrySet()) {
                if (entry.getValue()!=null && entry.getValue().matches("1[3-9][0-9]{9}")) {
                    String id=directory.lookup(entry.getValue());
                    if (id!=null && roster.members().contains(id)) {
                        candidates.put(entry.getKey(),id);
                        owners.merge(id,entry.getKey(),(a,b)->"CONFLICT");
                    }
                }
            }
        }
        var rows=new ArrayList<Member>();
        var extras=new TreeSet<>(roster.members());
        for (var p:staff.people()) {
            var binding=bindings.get(p.employeeId());
            String id=binding==null?candidates.get(p.employeeId()):binding.userid();
            boolean visible=id!=null && roster.visible().contains(id);
            boolean follows=id!=null && roster.followers().contains(id);
            User u=visible ? directory.user(id) : null;
            boolean active=u!=null && u.active();
            if (id!=null) extras.remove(id);
            String reason=!p.assigned()?"ASSIGNMENT_UNKNOWN":id==null?"UNMAPPED":
                    !p.employeeId().equals(owners.get(id))?"CONFLICT":!visible?"NOT_VISIBLE":
                    !active?"INACTIVE":!matches(p,u)?"CONFLICT":!follows?"NO_CONTACT":
                    binding==null?"CANDIDATE":"ALIGNED";
            rows.add(new Member(p.employeeId(),p.code(),p.name(),p.departmentId(),p.department(),p.revision(),
                    id,binding==null?0:binding.revision(),visible,active,follows,reason));
        }
        // Do not list an account assigned to someone outside the current HR department.
        extras.removeAll(owners.keySet());
        for (var id:extras) rows.add(new Member(null,null,null,d.departmentId(),null,0,id,0,
                roster.visible().contains(id),false,roster.followers().contains(id),"EXTRA"));
        if (!staff.equals(staff(d)) || !roster.equals(directory.roster())) throw new Failure("SOURCE_DRIFT");
        return new Evidence(staff.version(),hash(rows),rows);
    }

    static boolean matches(Staff staff,User user) {
        String name=user.name().strip();
        return user.inDepartment() && (name.equals(staff.name()) || name.endsWith(" "+staff.name()));
    }

    long recheck(Domain d,Confirm c) {
        var snapshot=staff(d);
        var p=snapshot.people().stream().filter(e->e.employeeId().equals(c.employeeId()) && e.assigned()
                && e.revision()==c.employeeRevision()).findFirst().orElseThrow(()->new Failure("HR_DRIFT"));
        var dir=sources.directory(d);
        var roster=dir.roster();
        if (!roster.enabled() || !roster.visible().contains(c.userid()) || !roster.followers().contains(c.userid()))
            throw new Failure("REVOKED");
        var user=dir.user(c.userid());
        if (!user.active() || !matches(p,user)) throw new Failure("REVOKED");
        return snapshot.version();
    }
}
