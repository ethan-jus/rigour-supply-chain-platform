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
    public record Member(String id, String name, String departmentId, String department, String city, List<String> options, List<String> path) {}
    public record Directory(Map<String,String> cities, Map<String,String> departments, Map<String,String> parents,
                            Map<String,List<String>> parentDepartments, List<String> tradingDepartments, List<Member> members,
                            List<String> unmatched) {}
    public record Quality(java.time.Instant syncedAt, boolean ordersIncomplete, boolean paymentsIncomplete) {}
    public record Report(Plan plan, Directory directory, boolean configured, Counts counts, Quality quality, Map<String,Integer> reconciliation) {
        Report(Plan plan, Directory directory, boolean configured, Counts counts) {
            this(plan, directory, configured, counts, null,null);
        }
    }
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
        // HR 的 JSON_ARRAYAGG 不保证顺序。按祖先数量恢复从自身到销售根的路径。
        var depth=new HashMap<String,Integer>();
        for (var dept:departments) {
            names.put(dept.id(),dept.name());
            depth.put(dept.id(),dept.path().size());
        }
        var parents=new LinkedHashMap<String,String>();
        var paths=new HashMap<String,List<String>>();
        var parentDepartments=new LinkedHashMap<String,List<String>>();
        var tradingDepartments=new ArrayList<String>();
        var ordered=departments.stream().sorted(Comparator.comparingInt(d->depth.get(d.id()))).toList();
        for (var dept:ordered) {
            var path=dept.path().stream().filter(names::containsKey).distinct()
                    .sorted(Comparator.<String>comparingInt(depth::get).reversed()).toList();
            paths.put(dept.id(),path);
            var ancestors=path.stream().filter(a->!dept.id().equals(a)).toList();
            var nearest=ancestors.stream().map(options::get).filter(Objects::nonNull)
                    .filter(c->!c.isEmpty()).findFirst().orElse(List.of());
            String[] parts=dept.name().split("[/／]",-1);
            var codes=new ArrayList<String>();
            for (String part:parts) {
                String name=shortName(part);
                String code=byName.get(name);
                if (code==null || code.isBlank()) continue;
                cities.put(code,name);
                codes.add(code);
            }
            if (codes.size()==parts.length) {
                tradingDepartments.add(dept.name());
                for (String city:codes) {
                    if (nearest.size()==1 && !nearest.contains(city)) parents.put(city,nearest.getFirst());
                }
            } else if (parts.length==1 && !nearest.isEmpty()) {
                // 西安战区下的“销售一队”继承西安，部门本身仍参与统计。
                codes.addAll(nearest);
            } else {
                unmatched.add(dept.name());
            }
            options.put(dept.id(),codes);
            for (String parent:ancestors) {
                parentDepartments.put(parent,options.getOrDefault(parent,List.of()));
            }
        }
        var members=new ArrayList<Member>();
        for (var employee : staff) {
            var choices=options.getOrDefault(employee.departmentId(),List.of());
            String code=choices.size()==1 ? choices.getFirst() : byName.get(shortName(employee.city()));
            members.add(new Member(employee.id(),employee.name(),employee.departmentId(),names.get(employee.departmentId()),
                    code!=null && choices.contains(code) ? code : null,choices,paths.get(employee.departmentId())));
        }
        return new Directory(cities,names,parents,parentDepartments,tradingDepartments,members,unmatched);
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
            String choice=plan.assignments().get(m.id());
            // 同组的合并部门保留原部门口径，不伪造单城归属。
            if (choice==null && m.options().size()>1
                    && plan.groups().stream().anyMatch(g->g.cities().containsAll(m.options()))) continue;
            manual++;
            if (choice==null || !m.options().contains(choice)) return false;
        }
        return manual==plan.assignments().size();
    }

    private List<Staff> sales(UUID tenant, Optional<RegionalSource.Snapshot> feed) {
        var staff = store.staff(tenant.toString());
        String testCode = feed.filter(f -> tenant.equals(f.tenant())).map(RegionalSource.Snapshot::excludedTestCode)
                .filter(code -> !code.isBlank()).orElse(null);
        if (testCode == null) return staff;
        return staff.stream().filter(s -> !(testCode.equals(s.code()) && "测试打卡号".equals(s.name()))).toList();
    }

    public boolean save(UUID tenant, String actor, Plan plan) {
        organization.refreshOrganization(tenant);
        String id=tenant.toString();
        return valid(plan,directory(tenant,sales(tenant,source.snapshot(tenant)))) && store.save(id,actor,plan,clock.instant());
    }

    public Report report(String tenant, java.time.Instant start, java.time.Instant end) {
        UUID id=UUID.fromString(tenant);
        organization.refreshOrganization(id);
        var feed=source.snapshot(id);
        var staff=sales(id,feed);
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
            int group=indices.get(city==null ? m.options().getFirst() : city);
            sellers.put(m.id(),new Seller(codes.get(m.id()),city==null ? "dept:"+m.departmentId() : city,group,m.path()));
        }
        Counts counts=Counts.waiting();
        if (!sellers.isEmpty()) {
            try {
                var request=new Request(sellers,start,end);
                var result=feed.isPresent() ? WecomPeople.counts(id,feed.get(),request,clock) : source.reach(id,request);
                if (result!=null && result.observedAt()!=null && result.expiresAt()!=null && result.expiresAt()>clock.millis())
                    counts=includeVacancies(result,directory,sellers.values());
            } catch (org.springframework.web.client.RestClientException unavailable) {
                org.slf4j.LoggerFactory.getLogger(RegionalCoverage.class).warn("企微汇总服务暂不可用");
            }
        }
        return new Report(plan,directory,true,counts,null,feed.map(RegionalSource.Snapshot::reconciliation).orElse(null));
    }

    // 有效租约下，只有组织中没有在岗销售的范围才补零。未覆盖销售所在的范围仍然缺数。
    private static Counts includeVacancies(Counts result, Directory directory, Collection<Seller> roster) {
        var emptyCities=new HashSet<>(directory.cities().keySet());
        var emptyGroups=new HashSet<>(Set.of(0,1,2,3,4));
        var emptyDepartments=new HashSet<>(directory.departments().keySet());
        var combinedKeys=new HashSet<String>();
        for (var seller:roster) {
            if (seller.city().startsWith("dept:")) combinedKeys.add(seller.city());
            emptyCities.remove(seller.city());
            emptyGroups.remove(seller.group());
            emptyDepartments.removeAll(seller.departments());
        }
        var combined=new HashSet<String>();
        for (var member:directory.members()) {
            if (combinedKeys.contains("dept:"+member.departmentId())) combined.addAll(member.options());
        }
        var cities=new HashMap<>(result.cities());
        var groups=new HashMap<>(result.groups());
        var departments=new HashMap<>(result.departments());
        emptyCities.forEach(k->cities.put(k,0));
        emptyGroups.forEach(k->groups.put(k,0));
        emptyDepartments.forEach(k->departments.put(k,0));
        combined.forEach(cities::remove);
        Stores stores=result.stores();
        if (stores!=null && !Boolean.TRUE.equals(stores.firstOnly())) stores=null; // 旧版 CRM 的期间添加数不可当首次建联数
        if (stores!=null) {
            var byCity=new HashMap<>(stores.cities());
            var byGroup=new HashMap<>(stores.groups());
            var byDept=new HashMap<>(stores.departments());
            emptyCities.forEach(k->byCity.put(k,0));
            emptyGroups.forEach(k->byGroup.put(k,0));
            emptyDepartments.forEach(k->byDept.put(k,0));
            combined.forEach(byCity::remove);
            stores=new Stores(stores.sales(),byCity,byGroup,byDept,stores.national(),stores.unlinkedCustomers(),true);
        }
        return new Counts(result.sales(),cities,groups,departments,result.national(),result.observedAt(),
                result.expiresAt(),result.firstAdded(),stores);
    }

    public static List<Caption> captions(Report report) {
        var d=report.directory();
        return report.plan().groups().stream().map(g->new Caption(g.name(),g.leader(),
                g.cities().stream().map(d.cities()::get).toList())).toList();
    }
}
