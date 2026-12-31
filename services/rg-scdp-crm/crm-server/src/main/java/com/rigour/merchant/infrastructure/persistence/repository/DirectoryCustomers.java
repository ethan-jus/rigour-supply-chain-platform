package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.infrastructure.persistence.repository.WecomDirectory.*;
import static com.rigour.merchant.api.v1.model.WecomCustomer.*;
import com.rigour.merchant.api.v1.model.WecomStatus;
import com.rigour.merchant.application.port.out.CrmEmployeeClient;
import com.rigour.merchant.application.port.out.WecomCustomerStore;
import com.rigour.merchant.application.service.DirectoryPaging;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.StateConflictException;
import com.rigour.shared.core.sync.RecordEnvelope;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Repository;

@Repository
@Primary
@ConditionalOnProperty("crm.directory.inbox")
public class DirectoryCustomers implements WecomCustomerStore {
    private final JdbcTemplate db;
    private final NamedParameterJdbcTemplate sql;
    private final String secret;
    private final CrmEmployeeClient hrClient;

    public DirectoryCustomers(JdbcTemplate db, @Value("${CRM_DIRECTORY_KEY}") String secret) {
        this(db, secret, null);
    }

    @Autowired
    public DirectoryCustomers(JdbcTemplate db, @Value("${CRM_DIRECTORY_KEY}") String secret,
                              @Autowired(required = false) CrmEmployeeClient hrClient) {
        this.db = db;
        this.sql = new NamedParameterJdbcTemplate(db);
        this.secret = secret;
        this.hrClient = hrClient;
    }
    public boolean directory(){return true;}
    static boolean permits(StoreScope s,Account a){
        return !s.access().personalLimitEnabled() && s.access().grants().stream().anyMatch(g->g.national() &&
                ("ALL".equals(g.ownerScope()) || a!=null && a.employee()!=null && "DEPARTMENT".equals(g.ownerScope())
                && g.departmentIds().stream().anyMatch(d->s.departmentMembers().getOrDefault(d+":"+g.descendants(),List.of()).contains(a.code()))));
    }
    private static boolean right(Access access,String name,Account user,boolean mine){
        var s=access.rights().get(name);
        return s!=null && (mine || permits(s,user));
    }
    static boolean visible(Access a,Account u,boolean mine){
        if(mine)return u!=null && u.employee()!=null && u.employee().equals(a.self()) && u.code().equals(a.page().access().employeeCode());
        return permits(a.page(),u) && permits(a.base(),u) && right(a,"status",u,false) && right(a,"identity",u,false);
    }
    private static Timestamp day(String date){
        return Timestamp.from(LocalDate.parse(date).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant());
    }
    private static final String RELATIONS="""
        (SELECT identity_id,employee_id,employee_name,added_at,ended_at,lost_reason,lost_at,source_type kind,NULL handover_uid,
                NULL handover_name,NULL handover_dept_id,NULL handover_dept_name
         FROM crm_wecom_relation
         WHERE tenant_id=:tenant AND scope_key=:source AND active=1 AND source_type IN ('DIRECTORY_SALES','DIRECTORY_OTHER')
         AND employee_id IN (:allowed)
         UNION ALL
         SELECT identity_id,NULL,NULL,dimission_time,NULL,NULL,NULL,'UNASSIGNED',handover_userid,
                handover_name,handover_department_id,handover_department_name
         FROM crm_wecom_unassigned
         WHERE tenant_id=:tenant AND resolved IS NULL AND :enterprise=1
           AND (:handoverUid IS NULL OR handover_userid=:handoverUid)
           AND (:deptScoped=0 OR handover_department_id IN (:deptIds))) r
        """;

    private static final String LOST_RELATIONS="""
        (SELECT identity_id,employee_id,employee_name,added_at,ended_at,lost_reason,lost_at,
                COALESCE(lost_at, ended_at, observed_at) AS event_at,
                source_type kind
         FROM crm_wecom_relation
         WHERE tenant_id=:tenant AND scope_key=:source
           AND (active=0 OR lost_reason='CUSTOMER_DELETED')
           AND source_type IN ('DIRECTORY_SALES','DIRECTORY_OTHER')
           AND (:lostUnrestricted=1 OR employee_id IN (:allowed))) r
        """;

    private List<DepartmentNode> visibleDepartments(String tenant, Collection<Account> accounts) {
        var leafIds = new LinkedHashSet<String>();
        var fallbackNames = new LinkedHashMap<String, String>();
        for (var u : accounts) {
            if (u.employee() != null && u.department() != null && !u.department().isBlank()) {
                leafIds.add(u.department());
                if (u.team() != null && !u.team().isBlank()) fallbackNames.putIfAbsent(u.department(), u.team());
            }
        }
        if (leafIds.isEmpty()) return List.of();
        var raw = hrClient == null ? List.<CrmEmployeeClient.Department>of() : hrClient.salesDepartments(tenant);
        if (raw.isEmpty()) {
            return fallbackNames.entrySet().stream()
                    .sorted(Map.Entry.comparingByValue())
                    .map(e -> new DepartmentNode(e.getKey(), null, e.getValue()))
                    .toList();
        }
        var byId = new LinkedHashMap<String, CrmEmployeeClient.Department>();
        for (var d : raw) byId.put(d.id(), d);
        var keep = new HashSet<String>();
        for (var leaf : leafIds) {
            String cur = leaf;
            var guard = new HashSet<String>();
            while (cur != null && guard.add(cur)) {
                var node = byId.get(cur);
                if (node == null) break;
                keep.add(cur);
                cur = node.parentId();
            }
        }
        var result = new ArrayList<DepartmentNode>();
        for (var d : raw) {
            if (!keep.contains(d.id())) continue;
            String parent = d.parentId() != null && keep.contains(d.parentId()) ? d.parentId() : null;
            result.add(new DepartmentNode(d.id(), parent, d.name()));
        }
        for (var leaf : leafIds) {
            if (!keep.contains(leaf)) {
                result.add(new DepartmentNode(leaf, null, fallbackNames.getOrDefault(leaf, leaf)));
            }
        }
        return List.copyOf(result);
    }

    private static Set<String> subtreeIds(List<DepartmentNode> nodes, String rootId) {
        var children = new HashMap<String, List<String>>();
        for (var n : nodes) {
            if (n.parentId() != null) children.computeIfAbsent(n.parentId(), k -> new ArrayList<>()).add(n.id());
        }
        var result = new HashSet<String>();
        var queue = new ArrayDeque<String>();
        result.add(rootId);
        queue.add(rootId);
        while (!queue.isEmpty()) {
            for (var child : children.getOrDefault(queue.poll(), List.of())) {
                if (result.add(child)) queue.add(child);
            }
        }
        return result;
    }

    private static boolean matchesState(String relationState, String kind) {
        return switch (relationState) {
            case "SALES" -> "DIRECTORY_SALES".equals(kind);
            case "OTHER" -> "DIRECTORY_OTHER".equals(kind);
            case "UNASSIGNED" -> "UNASSIGNED".equals(kind);
            case "ACTIVE", "ANY" -> true;
            default -> false;
        };
    }

    private static Map<String, Integer> buildSummary(Set<Long> salesIds, Set<Long> otherIds, Set<Long> pendingIds,
                                                     int salesPairs, int otherPairs, int pendingPairs, int departed) {
        var current = new HashSet<>(salesIds);
        current.addAll(otherIds);
        var all = new HashSet<>(current);
        all.addAll(pendingIds);
        return Map.of(
                "enterprise", all.size(),
                "sales", salesIds.size(),
                "other", otherIds.size(),
                "otherNet", current.size() - salesIds.size(),
                "pending", pendingIds.size(),
                "pendingNet", all.size() - current.size(),
                "departed", departed,
                "salesPairs", salesPairs,
                "otherPairs", otherPairs,
                "pendingPairs", pendingPairs);
    }

    private Contact openContact(String tenant,long id,Account u,long added,byte[] bytes){
        if(bytes==null || u==null)return null;
        return openContactByKey(tenant, id, u.key(), added, bytes);
    }
    private Contact openContactByKey(String tenant,long id,String employeeKey,long added,byte[] bytes){
        if(bytes==null || employeeKey==null || employeeKey.isBlank())return null;
        try {
            return JSON.readValue(RecordEnvelope.open(secret,context(tenant,id,employeeKey,added/1000),bytes),Contact.class);
        } catch (RuntimeException ignored) {
            return null;
        }
    }
    private static String trimNote(String value){
        if(value==null || value.isBlank())return null;
        return value.length()<=40?value:value.substring(0,40);
    }
    private static String accountTeam(Account u){
        if(u==null)return null;
        if(u.employee()==null)return u.enabled()?"其他账号":"已停用账号";
        return u.team()!=null && !u.team().isBlank()?u.team():null;
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ,readOnly=true)
    public Result read(Access a,Query q,String identity,String after,long now){
        Head h=head(db,a.tenant(),false);
        if(h==null || now/1000<h.generation() || now/1000>=h.generation()+TTL)
            return new Result(List.of(),null,null,"empty",h==null?"SYNCING":"STALE",h==null?null:h.generation()*1000,
                    now+60000,Map.of(),null,null,null,List.of());
        boolean mine="MINE".equals(q.view()), full=visible(a,null,mine);
        var accounts=Arrays.stream(h.accounts()).filter(u->visible(a,u,mine)).collect(Collectors.toMap(Account::key,u->u));
        if(!full && Set.of("UNASSIGNED","OTHER").contains(q.relationState()))throw new AuthorizationDeniedException(READ);
        var departments=visibleDepartments(a.tenant(),accounts.values());
        var teams=accounts.values().stream().filter(u->u.employee()!=null && u.team()!=null && !u.team().isBlank())
                .map(Account::team).distinct().sorted().toList();
        var targetDeptIds=q.departmentId()==null?null:subtreeIds(departments,q.departmentId());
        var filteredAccounts=accounts.values().stream()
                .filter(u->targetDeptIds==null || (u.department()!=null && targetDeptIds.contains(u.department())))
                .filter(u->q.team()==null || q.team().equals(u.team()))
                .collect(Collectors.toMap(Account::key,u->u));
        boolean scopedDept=q.departmentId()!=null || q.team()!=null;
        boolean hasFilter=q.keyword()!=null || scopedDept || q.employeeId()!=null || q.handoverUserid()!=null
                || q.addedFrom()!=null || q.addedTo()!=null || q.addWay()!=null || q.tag()!=null;
        var params=new HashMap<String,Object>();
        params.put("source",JdbcWecomDeltaStore.hash("directory/"+h.company()));
        params.put("tenant",a.tenant());
        params.put("enterprise",full && q.employeeId()==null && q.team()==null?1:0);
        params.put("handoverUid",q.handoverUserid()==null?null:q.handoverUserid().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        params.put("deptScoped",targetDeptIds!=null?1:0);
        params.put("deptIds",targetDeptIds==null || targetDeptIds.isEmpty()?List.of("-"):targetDeptIds);
        params.put("allowed",q.handoverUserid()!=null || filteredAccounts.isEmpty()?List.of("-"):filteredAccounts.keySet());
        boolean lostView="LOST".equals(q.relationState());
        params.put("lostUnrestricted",full && !scopedDept && q.employeeId()==null && q.handoverUserid()==null?1:0);
        String baseFrom=" FROM "+RELATIONS+" JOIN crm_wecom_identity i ON i.tenant_id=:tenant AND i.id=r.identity_id WHERE 1=1 ";
        String lostBaseFrom=" FROM "+LOST_RELATIONS+" JOIN crm_wecom_identity i ON i.tenant_id=:tenant AND i.id=r.identity_id WHERE 1=1 ";
        if(identity!=null){
            baseFrom+=" AND i.id=:id";
            lostBaseFrom+=" AND i.id=:id";
            params.put("id",Long.parseLong(identity));
        }
        // Search only the already-visible, masked prefix of this employee's own note. Other views keep
        // their nickname-only index path. A match must never reveal a hidden number or another owner's text.
        boolean mineNotes=mine && identity==null && q.keyword()!=null && "SALES".equals(q.relationState())
                && a.rights().containsKey("notes");
        if(q.keyword()!=null && !mineNotes){
            baseFrom+=" AND LOCATE(:name,i.display_name)>0";
            lostBaseFrom+=" AND LOCATE(:name,i.display_name)>0";
            params.put("name",q.keyword());
        }
        if(q.employeeId()!=null){
            var empKeys=filteredAccounts.values().stream()
                    .filter(u->q.employeeId().equals(u.employee())).map(Account::key).toList();
            baseFrom+=" AND r.employee_id IN (:empKeys)";
            lostBaseFrom+=" AND r.employee_id IN (:empKeys)";
            params.put("empKeys",empKeys.isEmpty()?List.of("-"):empKeys);
        }
        if(q.addedFrom()!=null){
            baseFrom+=" AND r.kind<>'UNASSIGNED' AND r.added_at>=:start";
            lostBaseFrom+=" AND r.event_at>=:start";
            params.put("start",day(q.addedFrom()));
        }
        if(q.addedTo()!=null){
            baseFrom+=" AND r.kind<>'UNASSIGNED' AND r.added_at<:end";
            lostBaseFrom+=" AND r.event_at<:end";
            params.put("end",day(q.addedTo()));
        }
        if(mine && q.linkState()!=null){
            if(!a.links())throw new AuthorizationDeniedException(READ);
            baseFrom+=switch(q.linkState()){
                case "LINKED" -> " AND "+JdbcWecomStore.LINKED;
                case "PENDING" -> " AND NOT "+JdbcWecomStore.LINKED;
                case "UNBOUND" -> " AND i.contact_id IS NULL";
                case "NO_STORE" -> " AND i.contact_id IS NOT NULL AND NOT "+JdbcWecomStore.LINKED;
                default -> throw new AuthorizationDeniedException(READ);
            };
        }
        String from=baseFrom+switch(q.relationState()){
            case "SALES" -> " AND r.kind='DIRECTORY_SALES'";
            case "OTHER" -> " AND r.kind='DIRECTORY_OTHER'";
            case "UNASSIGNED" -> " AND r.kind='UNASSIGNED'";
            case "ACTIVE","ANY" -> "";
            default -> " AND 1=0";
        };
        long offset=after==null?DirectoryPaging.offset(q.page(),q.size()):Long.parseLong(after);
        boolean detailFilter=identity==null && !lostView && (mineNotes || q.addWay()!=null || q.tag()!=null);
        long count;
        List<Long> ids;
        var tagOptions=new TreeSet<String>();
        Map<String,Integer> dynamicSummary=null;
        if(lostView){
            count=sql.queryForObject("SELECT COUNT(DISTINCT i.id)"+lostBaseFrom,params,Long.class);
            ids=sql.queryForList("SELECT i.id"+lostBaseFrom+" GROUP BY i.id ORDER BY MAX(r.event_at) DESC,i.id DESC LIMIT "+
                    q.size()+" OFFSET "+offset,params,Long.class);
            if(full && hasFilter && identity==null){
                var salesIds=new HashSet<Long>();
                var otherIds=new HashSet<Long>();
                var pendingIds=new HashSet<Long>();
                var departedSet=new HashSet<String>();
                int[] pairs=new int[3];
                sql.query("SELECT r.kind,i.id,r.handover_uid"+baseFrom,params,r->{
                    String kind=r.getString(1);
                    long id=r.getLong(2);
                    if("DIRECTORY_SALES".equals(kind)){salesIds.add(id);pairs[0]++;}
                    else if("DIRECTORY_OTHER".equals(kind)){otherIds.add(id);pairs[1]++;}
                    else if("UNASSIGNED".equals(kind)){
                        pendingIds.add(id);pairs[2]++;
                        byte[] hBytes=r.getBytes(3);
                        if(hBytes!=null)departedSet.add(Base64.getEncoder().encodeToString(hBytes));
                    }
                });
                dynamicSummary=buildSummary(salesIds,otherIds,pendingIds,pairs[0],pairs[1],pairs[2],departedSet.size());
            }
        } else if(!detailFilter){
            count=sql.queryForObject("SELECT COUNT(DISTINCT i.id)"+from,params,Long.class);
            ids=sql.queryForList("SELECT i.id"+from+" GROUP BY i.id ORDER BY MAX(r.added_at) DESC,i.id DESC LIMIT "+
                    q.size()+" OFFSET "+offset,params,Long.class);
            if(identity!=null && ids.isEmpty() && "ANY".equals(q.relationState())){
                count=sql.queryForObject("SELECT COUNT(DISTINCT i.id)"+lostBaseFrom,params,Long.class);
                ids=sql.queryForList("SELECT i.id"+lostBaseFrom+" GROUP BY i.id ORDER BY MAX(r.event_at) DESC,i.id DESC LIMIT 1",params,Long.class);
                if(!ids.isEmpty())lostView=true;
            }
            if(full && hasFilter && identity==null){
                var salesIds=new HashSet<Long>();
                var otherIds=new HashSet<Long>();
                var pendingIds=new HashSet<Long>();
                var departedSet=new HashSet<String>();
                int[] pairs=new int[3];
                sql.query("SELECT r.kind,i.id,r.handover_uid"+baseFrom,params,r->{
                    String kind=r.getString(1);
                    long id=r.getLong(2);
                    if("DIRECTORY_SALES".equals(kind)){salesIds.add(id);pairs[0]++;}
                    else if("DIRECTORY_OTHER".equals(kind)){otherIds.add(id);pairs[1]++;}
                    else if("UNASSIGNED".equals(kind)){
                        pendingIds.add(id);pairs[2]++;
                        byte[] hBytes=r.getBytes(3);
                        if(hBytes!=null)departedSet.add(Base64.getEncoder().encodeToString(hBytes));
                    }
                });
                dynamicSummary=buildSummary(salesIds,otherIds,pendingIds,pairs[0],pairs[1],pairs[2],departedSet.size());
            }
        } else {
            String tagNeedle=q.tag()==null?null:q.tag().toLowerCase(Locale.ROOT);
            var matched=new HashMap<Long,Long>();
            var salesIds=new HashSet<Long>();
            var otherIds=new HashSet<Long>();
            int[] pairs=new int[2];
            String queryFrom=mineNotes?from:baseFrom;
            String needle=mineNotes?q.keyword().toLowerCase(Locale.ROOT):null;
            sql.query("SELECT i.id,r.employee_id,r.added_at,r.kind,d.ciphertext,i.display_name"+queryFrom.replace(" WHERE 1=1 ",
                    " LEFT JOIN crm_wecom_relation_detail d ON d.tenant_id=i.tenant_id AND d.identity_id=i.id"
                            +" AND d.employee_id=r.employee_id AND d.added_at=r.added_at AND d.key_version='dir1' WHERE 1=1 "),
                    params,r->{
                long id=r.getLong(1),added=r.getTimestamp(3).getTime();
                String kind=r.getString(4);
                var u=accounts.get(r.getString(2));
                if(u==null || !right(a,"notes",u,mine))return;
                var c=openContact(a.tenant(),id,u,added,r.getBytes(5));
                if(mineNotes){
                    String note=c==null?null:trimNote(JdbcWecomReadStore.mask(c.remark()));
                    if(!Objects.toString(r.getString(6),"").toLowerCase(Locale.ROOT).contains(needle)
                            && !Objects.toString(note,"").toLowerCase(Locale.ROOT).contains(needle))return;
                }
                if(c==null && (!mineNotes || tagNeedle!=null || q.addWay()!=null))return;
                var maskedTags=c==null || c.tags()==null?List.<String>of():c.tags().stream()
                        .map(JdbcWecomReadStore::mask).filter(t->t!=null && !t.isBlank()).toList();
                tagOptions.addAll(maskedTags);
                if(q.addWay()!=null && !Objects.equals(q.addWay(),c.channel()))return;
                if(tagNeedle!=null && maskedTags.stream().noneMatch(t->t.toLowerCase(Locale.ROOT).contains(tagNeedle)))return;
                if("DIRECTORY_SALES".equals(kind)){salesIds.add(id);pairs[0]++;}
                else if("DIRECTORY_OTHER".equals(kind)){otherIds.add(id);pairs[1]++;}
                if(matchesState(q.relationState(),kind))matched.merge(id,added,Math::max);
            });
            count=matched.size();
            ids=matched.entrySet().stream()
                    .sorted(Comparator.<Map.Entry<Long,Long>>comparingLong(Map.Entry::getValue).reversed()
                            .thenComparing(Map.Entry.<Long,Long>comparingByKey().reversed()))
                    .skip(offset).limit(q.size()).map(Map.Entry::getKey).toList();
            if(full){
                dynamicSummary=buildSummary(salesIds,otherIds,Set.of(),pairs[0],pairs[1],0,0);
            }
        }
        var rows=new ArrayList<Row>();
        if(!ids.isEmpty()){
            var pageParams=new HashMap<String,Object>();
            pageParams.put("source",params.get("source"));
            pageParams.put("tenant",a.tenant());
            pageParams.put("enterprise",full?1:0);
            pageParams.put("handoverUid",null);
            pageParams.put("deptScoped",0);
            pageParams.put("deptIds",List.of("-"));
            pageParams.put("allowed",accounts.isEmpty()?List.of("-"):accounts.keySet());
            pageParams.put("lostUnrestricted",full?1:0);
            pageParams.put("page",ids);
            var intervals=new HashMap<Long,List<Interval>>();
            var profiles=new HashMap<Long,WecomStatus.Profile>();
            var myNotes=new HashMap<Long,String>();
            if(lostView){
                boolean allowFullNotes=full && right(a,"notes",null,false);
                sql.query("""
                    SELECT i.id,i.display_name,i.avatar_url,i.external_userid,r.employee_id,r.employee_name,
                           r.added_at,r.ended_at,r.lost_reason,r.lost_at,r.kind,d.ciphertext
                    FROM """+" "+LOST_RELATIONS+"""
                     JOIN crm_wecom_identity i ON i.tenant_id=:tenant AND i.id=r.identity_id
                     LEFT JOIN crm_wecom_relation_detail d ON d.tenant_id=i.tenant_id AND d.identity_id=i.id
                     AND d.employee_id=r.employee_id AND d.added_at=r.added_at AND d.key_version='dir1'
                     WHERE i.id IN (:page) ORDER BY r.event_at DESC,r.employee_id
                    """,pageParams,r->{
                    long id=r.getLong(1),added=r.getTimestamp(7).getTime();
                    String empKey=r.getString(5);
                    String storedEmpName=r.getString(6);
                    var u=accounts.get(empKey);
                    String external=r.getString(4);
                    boolean copy=identity!=null && (u!=null ? right(a,"copy",u,mine) : (full && right(a,"copy",null,false)));
                    profiles.putIfAbsent(id,new WecomStatus.Profile(r.getString(2),r.getString(3),
                            "••••"+external.substring(Math.max(0,external.length()-4)),copy?external:null,copy));
                    boolean self=u!=null && u.employee()!=null && u.employee().equals(a.self());
                    Timestamp endedTs=r.getTimestamp(8);
                    String lostReason=r.getString(9);
                    Timestamp lostTs=r.getTimestamp(10);
                    Long effectiveLostAt=lostTs!=null?lostTs.getTime():(endedTs!=null?endedTs.getTime():null);
                    WecomStatus.Follow fields=null;
                    Integer addWay=null;
                    List<String> maskedTags=List.of();
                    String remarkSummary=null;
                    if((u!=null && right(a,"notes",u,mine)) || allowFullNotes){
                        var c=openContactByKey(a.tenant(),id,empKey,added,r.getBytes(12));
                        if(c!=null){
                            String maskedRemark=JdbcWecomReadStore.mask(c.remark());
                            remarkSummary=trimNote(maskedRemark);
                            addWay=c.channel();
                            maskedTags=c.tags()==null?List.of():c.tags().stream()
                                    .map(JdbcWecomReadStore::mask).filter(t->t!=null && !t.isBlank()).toList();
                            if(self && remarkSummary!=null)myNotes.putIfAbsent(id,remarkSummary);
                            if(identity!=null){
                                String label=u!=null?u.label():(storedEmpName!=null?storedEmpName:"历史跟进成员");
                                String uid=u!=null && right(a,"account",u,mine)?u.uid():null;
                                fields=new WecomStatus.Follow(self,label,uid,
                                        maskedRemark,JdbcWecomReadStore.mask(c.description()),List.of(),
                                        maskedTags,added,c.channel());
                            }
                        }
                    }
                    String displayOwner=u!=null?u.name():(storedEmpName!=null && !storedEmpName.isBlank()?storedEmpName:"历史成员");
                    String displayTeam=u!=null?accountTeam(u):"历史关系";
                    String state="CUSTOMER_DELETED".equals(lostReason)?"CUSTOMER_DELETED":"RELATION_LOST";
                    intervals.computeIfAbsent(id,k->new ArrayList<>()).add(new Interval(self,displayOwner,
                            added,effectiveLostAt,state,fields,displayTeam,addWay,maskedTags,remarkSummary,
                            null,null,null,lostReason!=null?lostReason:"SNAPSHOT_MISSING",effectiveLostAt));
                });
                for(Long id:ids){
                    var list=intervals.get(id);
                    if(list==null)continue;
                    String rowState=list.stream().anyMatch(i->"CUSTOMER_DELETED".equals(i.state()))?"CUSTOMER_DELETED":"LOST";
                    rows.add(new Row(id.toString(),profiles.get(id),myNotes.get(id),list,null,
                            rowState,null,List.of(),identity==null?List.of():list,h.generation()*1000));
                }
            } else {
                var latestTransfer=new HashMap<String,String[]>();
                sql.query("""
                    SELECT identity_id,handover_userid,takeover_status,takeover_name
                    FROM crm_wecom_transfer_item
                    WHERE tenant_id=:tenant AND identity_id IN (:page)
                    ORDER BY created_at DESC,id DESC
                    """,pageParams,r->{
                    String tk=r.getLong(1)+":"+r.getString(2);
                    latestTransfer.putIfAbsent(tk,new String[]{r.getString(3),r.getString(4)});
                });
                // 为离职待分配客户补查离职前留存的历史加密备注/标签/渠道（包含 active=0 历史记录）
                record HistoricalMeta(String remarkSummary, Integer addWay, List<String> tags, String description) {}
                var historicalMeta=new HashMap<Long,HistoricalMeta>();
                if(full && right(a,"notes",null,false)){
                    sql.query("""
                        SELECT r.identity_id,r.employee_id,r.added_at,d.ciphertext
                        FROM crm_wecom_relation r
                        JOIN crm_wecom_relation_detail d ON d.tenant_id=r.tenant_id AND d.identity_id=r.identity_id
                          AND d.employee_id=r.employee_id AND d.added_at=r.added_at AND d.key_version='dir1'
                        WHERE r.tenant_id=:tenant AND r.scope_key=:source AND r.identity_id IN (:page)
                        ORDER BY r.active DESC,r.observed_at DESC,r.added_at DESC
                        """,pageParams,r->{
                        long cid=r.getLong(1);
                        if(historicalMeta.containsKey(cid))return;
                        var c=openContactByKey(a.tenant(),cid,r.getString(2),r.getTimestamp(3).getTime(),r.getBytes(4));
                        if(c==null)return;
                        String remark=trimNote(JdbcWecomReadStore.mask(c.remark()));
                        var tags=c.tags()==null?List.<String>of():c.tags().stream()
                                .map(JdbcWecomReadStore::mask).filter(t->t!=null && !t.isBlank()).toList();
                        historicalMeta.put(cid,new HistoricalMeta(remark,c.channel(),tags,JdbcWecomReadStore.mask(c.description())));
                    });
                }
                sql.query("""
                    SELECT i.id,i.display_name,i.avatar_url,i.external_userid,r.employee_id,r.added_at,r.kind,d.ciphertext,
                           r.handover_uid,r.handover_name,r.handover_dept_name,r.lost_reason,r.lost_at
                    FROM """+" "+RELATIONS+"""
                     JOIN crm_wecom_identity i ON i.tenant_id=:tenant AND i.id=r.identity_id
                     LEFT JOIN crm_wecom_relation_detail d ON d.tenant_id=i.tenant_id AND d.identity_id=i.id
                     AND d.employee_id=r.employee_id AND d.added_at=r.added_at AND d.key_version='dir1'
                     WHERE i.id IN (:page) ORDER BY r.added_at DESC,r.employee_id
                    """,pageParams,r->{
                    long id=r.getLong(1),added=r.getTimestamp(6).getTime();
                    var u=accounts.get(r.getString(5));
                    String external=r.getString(4);
                    boolean copy=identity!=null && right(a,"copy",u,mine);
                    profiles.putIfAbsent(id,new WecomStatus.Profile(r.getString(2),r.getString(3),
                            "••••"+external.substring(Math.max(0,external.length()-4)),copy?external:null,copy));
                    boolean self=u!=null && u.employee()!=null && u.employee().equals(a.self());
                    String kind=r.getString(7);
                    WecomStatus.Follow fields=null;
                    Integer addWay=null;
                    List<String> maskedTags=List.of();
                    String remarkSummary=null;
                    if(u!=null && right(a,"notes",u,mine)){
                        var c=openContact(a.tenant(),id,u,added,r.getBytes(8));
                        if(c!=null){
                            String maskedRemark=JdbcWecomReadStore.mask(c.remark());
                            remarkSummary=trimNote(maskedRemark);
                            addWay=c.channel();
                            maskedTags=c.tags()==null?List.of():c.tags().stream()
                                    .map(JdbcWecomReadStore::mask).filter(t->t!=null && !t.isBlank()).toList();
                            tagOptions.addAll(maskedTags);
                            if(self && remarkSummary!=null)myNotes.putIfAbsent(id,remarkSummary);
                            if(identity!=null){
                                fields=new WecomStatus.Follow(self,u.label(),right(a,"account",u,mine)?u.uid():null,
                                        maskedRemark,JdbcWecomReadStore.mask(c.description()),List.of(),
                                        maskedTags,added,c.channel());
                            }
                        }
                    } else if("UNASSIGNED".equals(kind)){
                        var hm=historicalMeta.get(id);
                        if(hm!=null){
                            remarkSummary=hm.remarkSummary();
                            addWay=hm.addWay();
                            maskedTags=hm.tags();
                            if(identity!=null){
                                fields=new WecomStatus.Follow(false,"离职前留存资料",null,
                                        hm.remarkSummary(),hm.description(),List.of(),hm.tags(),added,hm.addWay());
                            }
                        }
                    }
                    byte[] hUidBytes=r.getBytes(9);
                    String hUid=hUidBytes==null?null:new String(hUidBytes,java.nio.charset.StandardCharsets.UTF_8);
                    String hName=r.getString(10);
                    String hDept=r.getString(11);
                    String lostReason=r.getString(12);
                    Timestamp lostTs=r.getTimestamp(13);
                    Long lostAt=lostTs==null?null:lostTs.getTime();
                    String displayOwner=u!=null?u.name():(hName!=null && !hName.isBlank()?hName:(hUid!=null?hUid:"离职待分配"));
                    String displayTeam=u!=null?accountTeam(u):(hDept!=null && !hDept.isBlank()?hDept:null);
                    String[] transferInfo=hUid==null?null:latestTransfer.get(id+":"+hUid);
                    intervals.computeIfAbsent(id,k->new ArrayList<>()).add(new Interval(self,displayOwner,
                            added,null,kind,fields,displayTeam,addWay,maskedTags,remarkSummary,
                            hUid,transferInfo==null?null:transferInfo[0],transferInfo==null?null:transferInfo[1],
                            lostReason,lostAt));
                });
                for(Long id:ids){
                    var list=intervals.get(id);
                    if(list==null)continue;
                    rows.add(new Row(id.toString(),profiles.get(id),myNotes.get(id),list,null,
                            list.stream().allMatch(i->i.state().equals("UNASSIGNED"))?"UNASSIGNED":"ACTIVE",
                            null,List.of(),identity==null?List.of():list,h.generation()*1000));
                }
            }
        }
        if(identity==null && !detailFilter && a.rights().containsKey("notes") && !accounts.isEmpty() && tagOptions.size()<20){
            var sampleParams=Map.<String,Object>of("source",params.get("source"),"tenant",a.tenant(),
                    "allowed",accounts.keySet());
            sql.query("""
                SELECT r.identity_id,r.employee_id,r.added_at,d.ciphertext
                FROM crm_wecom_relation r
                JOIN crm_wecom_relation_detail d ON d.tenant_id=r.tenant_id AND d.identity_id=r.identity_id
                  AND d.employee_id=r.employee_id AND d.added_at=r.added_at AND d.key_version='dir1'
                WHERE r.tenant_id=:tenant AND r.scope_key=:source AND r.active=1
                  AND r.source_type IN ('DIRECTORY_SALES','DIRECTORY_OTHER') AND r.employee_id IN (:allowed)
                ORDER BY r.added_at DESC LIMIT 80
                """,sampleParams,r->{
                var u=accounts.get(r.getString(2));
                if(u==null || !right(a,"notes",u,mine))return;
                var c=openContact(a.tenant(),r.getLong(1),u,r.getTimestamp(3).getTime(),r.getBytes(4));
                if(c!=null && c.tags()!=null)
                    c.tags().stream().map(JdbcWecomReadStore::mask).filter(t->t!=null && !t.isBlank()).forEach(tagOptions::add);
            });
        }
        var employeeMap=new LinkedHashMap<String,Ref>();
        accounts.values().stream().filter(u->u.employee()!=null)
                .sorted(Comparator.comparing(Account::name).thenComparing(Account::employee))
                .forEach(u->employeeMap.putIfAbsent(u.employee(),new Ref(u.employee(),u.name(),null,u.team(),u.department())));
        var employees=List.copyOf(employeeMap.values());
        String next=offset+ids.size()<count?String.valueOf(offset+ids.size()):null;
        var proof=new UUID(0,h.generation());
        Map<String,Integer> summary=null;
        if(full){
            var baseSummary=dynamicSummary!=null?dynamicSummary:
                    JSON.readValue(h.summary(),new tools.jackson.core.type.TypeReference<Map<String,Integer>>(){});
            var merged=new LinkedHashMap<>(baseSummary);
            int[] lostCounts=new int[3];
            sql.query("""
                SELECT COUNT(DISTINCT i.id),
                       COUNT(DISTINCT CASE WHEN r.lost_reason='CUSTOMER_DELETED' THEN i.id END),
                       COUNT(*)
                """+lostBaseFrom,params,r->{
                lostCounts[0]=r.getInt(1);
                lostCounts[1]=r.getInt(2);
                lostCounts[2]=r.getInt(3);
            });
            merged.put("lost",lostCounts[0]);
            merged.put("deleted",lostCounts[1]);
            merged.put("lostPairs",lostCounts[2]);
            summary=Map.copyOf(merged);
        }
        return new Result(rows,count,next,Long.toString(h.generation()),"READY",h.generation()*1000,
                Math.min(now+900000,(h.generation()+TTL)*1000),Map.of("directory",proof),null,null,null,
                employees,summary,teams,List.copyOf(tagOptions),departments);
    }
    public void recheck(String tenant,Map<String,UUID> proof){
        if(!proof.isEmpty() && proof.get("directory").getLeastSignificantBits()!=db.queryForObject(
                "SELECT generation FROM crm_wecom_directory WHERE tenant_id=?",Long.class,tenant))
            throw new StateConflictException("同步数据已更新，请刷新");
    }
}
