package com.rigour.analytics.application.service;

import com.rigour.analytics.application.port.out.*;
import com.rigour.analytics.application.port.out.RegionalDisplayStore.*;
import com.rigour.merchant.api.v1.model.RegionalReach.*;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import java.time.Clock;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class RegionalCoverage {
    public record Member(String id, String name, String department, String city, List<String> options, List<String> path) {}
    public record Directory(Map<String,String> cities, Map<String,String> departments, Map<String,String> parents, List<Member> members,
                            List<String> unmatched) {}
    public record Report(Plan plan, Directory directory, boolean configured, Counts counts) {}
    public record Caption(String name, String leader, List<String> cities) {}

    private final RegionalDisplayStore store;
    private final RegionalSource source;
    private final RegionalOrganization organization;
    private final Clock clock;

    public RegionalCoverage(RegionalDisplayStore store, RegionalSource source, RegionalOrganization organization, Clock clock) {
        this.store=store;
        this.source=source;
        this.organization=organization;
        this.clock=clock;
    }

    private static String shortName(String name) {
        return name == null ? "" : name.strip().replaceFirst("(市|战区)$","");
    }

    // 只用区划目录校准开通城市。直辖市使用省级编码，不读取地理大区。
    private static Map<String,String> cityCodes(AdminDivisionCatalog catalog) {
        var byName=new HashMap<String,String>();
        for (var node: catalog.nodes()) {
            if ("PREFECTURE".equals(node.level()) && !"市辖区".equals(node.name())
                    || Set.of("110000","120000","310000","500000").contains(node.code())) {
                byName.merge(shortName(node.name()),node.code(),(a,b)->"");
            }
        }
        return byName;
    }

    private Directory directory(UUID tenant, List<Staff> staff) {
        var byName=cityCodes(source.catalog(tenant));
        var cities=new LinkedHashMap<String,String>();
        var options=new HashMap<String,List<String>>();
        var unmatched=new ArrayList<String>();
        var departments=store.departments(tenant.toString());
        var names=new LinkedHashMap<String,String>();
        for (var dept : departments) {
            String department=dept.name();
            names.put(dept.id(),department);
            var codes=new ArrayList<String>();
            for (String part : department.split("[/／]")) {
                String name=shortName(part);
                String code=byName.get(name);
                if (code==null || code.isBlank()) {
                    unmatched.add(part);
                    continue;
                }
                cities.put(code,name);
                codes.add(code);
            }
            options.put(dept.id(),codes);
        }
        var parents=new LinkedHashMap<String,String>();
        var paths=new HashMap<String,List<String>>();
        for (var dept:departments) {
            var path=dept.path().stream().filter(names::containsKey).toList();
            paths.put(dept.id(),path);
            for (String ancestor:path) {
                if (ancestor.equals(dept.id())) continue;
                var parent=options.get(ancestor);
                if (parent.size()!=1) continue;
                for (String code:options.get(dept.id())) {
                    if (!code.equals(parent.getFirst())) parents.put(code,parent.getFirst());
                }
            }
        }
        var members=new ArrayList<Member>();
        for (var employee : staff) {
            var choices=options.getOrDefault(employee.departmentId(),List.of());
            String code=choices.size()==1 ? choices.getFirst() : byName.get(shortName(employee.city()));
            members.add(new Member(employee.id(),employee.name(),names.get(employee.departmentId()),
                    code!=null && choices.contains(code) ? code : null,choices,paths.get(employee.departmentId())));
        }
        return new Directory(cities,names,parents,members,unmatched);
    }

    private static boolean valid(Plan plan, Directory d) {
        if (plan==null || plan.groups()==null || plan.groups().size()!=5 || plan.assignments()==null
                || !d.unmatched().isEmpty()) return false;
        var assigned=new HashSet<String>();
        var names=new HashSet<String>();
        for (var g:plan.groups()) {
            if (g==null || g.name()==null || g.name().isBlank() || !g.name().equals(g.name().strip())
                    || g.name().length()>8 || !names.add(g.name()) || g.leader()==null || g.leader().isBlank() || g.leader().length()>12
                    || g.cities()==null || g.cities().isEmpty()) return false;
            for (var city:g.cities()) {
                if (!assigned.add(city)) return false;
                if (d.parents().containsKey(city) && !g.cities().contains(d.parents().get(city))) return false;
            }
        }
        if (!assigned.equals(d.cities().keySet())) return false;
        int manual=0;
        for (var m:d.members()) {
            if (m.city()!=null) continue;
            manual++;
            String choice=plan.assignments().get(m.id());
            if (choice==null || !m.options().contains(choice)) return false;
        }
        return manual==plan.assignments().size();
    }

    public boolean save(UUID tenant, String actor, Plan plan) {
        organization.refreshOrganization(tenant);
        String id=tenant.toString();
        return valid(plan,directory(tenant,store.staff(id))) && store.save(id,actor,plan,clock.instant());
    }

    public Report report(String tenant, java.time.Instant start, java.time.Instant end) {
        UUID id=UUID.fromString(tenant);
        organization.refreshOrganization(id);
        var staff=store.staff(tenant);
        var directory=directory(id,staff);
        var plan=store.plan(tenant);
        if (!valid(plan,directory)) return new Report(plan,directory,false,Counts.waiting());
        var indices=new HashMap<String,Integer>();
        for (int i=0;i<5;i++) for (var city:plan.groups().get(i).cities()) indices.put(city,i);
        var sellers=new HashMap<String,Seller>();
        var codes=new HashMap<String,String>();
        staff.forEach(e->codes.put(e.id(),e.code()));
        for (var m:directory.members()) {
            String city=m.city()==null ? plan.assignments().get(m.id()) : m.city();
            sellers.put(m.id(),new Seller(codes.get(m.id()),city,indices.get(city),m.path()));
        }
        Counts counts=Counts.waiting();
        if (!sellers.isEmpty()) {
            try {
                var result=source.reach(id,new Request(sellers,start,end));
                if (result!=null && result.expiresAt()!=null && result.expiresAt()>clock.millis()) counts=result;
            } catch (org.springframework.web.client.RestClientException unavailable) {
                org.slf4j.LoggerFactory.getLogger(RegionalCoverage.class).warn("企微汇总服务暂不可用");
            }
        }
        return new Report(plan,directory,true,counts);
    }

    public static List<Caption> captions(Report report) {
        var d=report.directory();
        return report.plan().groups().stream().map(g->new Caption(g.name(),g.leader(),
                g.cities().stream().map(d.cities()::get).toList())).toList();
    }
}
