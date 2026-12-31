package com.rigour.merchant.infrastructure.persistence.repository;

import static com.rigour.merchant.api.v1.model.SourceLink.*;
import com.rigour.merchant.api.v1.model.StoreMatch;
import com.rigour.merchant.application.port.out.SourceLinkStore;
import com.rigour.merchant.application.service.StoreScope;
import com.rigour.merchant.domain.store.StoreMatcher;
import com.rigour.shared.core.exception.StateConflictException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Repository
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class JdbcSourceLinkStore implements SourceLinkStore {
    private final JdbcTemplate db;
    private final ObjectMapper json = new ObjectMapper();

    public JdbcSourceLinkStore(JdbcTemplate db) { this.db = db; }

    private static void check(boolean ok) {
        if (!ok) throw new StateConflictException("来源、候选或有效期已变化，请刷新后重新核实");
    }

    public String region(String tenant) {
        var codes = db.queryForList("""
                SELECT area_code FROM crm_customer_area
                WHERE tenant_id=UUID_TO_BIN(?) AND deleted=0 AND status='ACTIVE' AND area_name='西安市'
                """, String.class, tenant);
        check(codes.size() == 1 && !codes.getFirst().isBlank());
        return codes.getFirst();
    }

    private static final String VALID_SOURCE = """
            b.source_system='DINGHUOBAO' AND b.source_object_type='CUSTOMER' AND b.deleted=0
            AND b.binding_status='RESOLVED' AND b.source_presence='PRESENT' AND b.target_type='PARTY'
            """;
    public List<Binding> bindings(String tenant) {
        return db.query("""
                SELECT BIN_TO_UUID(b.id),b.revision,b.source_payload_hash,b.source_fields_json->>'$.clientCity',c.id
                FROM crm_customer c JOIN crm_source_binding b ON b.tenant_id=UUID_TO_BIN(c.tenant_id)
                    AND b.target_id=c.party_id
                WHERE c.tenant_id=? AND c.region_code=? AND c.deleted=0 AND c.status_code='ACTIVE' AND
                """ + VALID_SOURCE + " ORDER BY b.id LIMIT 5001",
                (r,i) -> new Binding(UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),r.getString(5)),
                tenant,region(tenant));
    }

    private static final String ACTIVE = """
            FROM crm_source_store_link l
            JOIN crm_customer c ON c.tenant_id=l.tenant_id COLLATE utf8mb4_0900_ai_ci AND c.id=l.customer_id AND c.deleted=0
            JOIN crm_source_binding p ON p.tenant_id=UUID_TO_BIN(l.tenant_id) AND p.id=l.binding_id
                AND p.target_id=c.party_id AND p.connector_id=l.connector_id AND BINARY p.source_object_id=BINARY l.source_object_id
                AND p.source_system='DINGHUOBAO' AND p.source_object_type='CUSTOMER' AND p.target_type='PARTY'
                AND p.deleted=0 AND p.binding_status='RESOLVED' AND p.source_presence='PRESENT'
            JOIN crm_source_binding b ON b.tenant_id=p.tenant_id AND b.target_type='PARTY'
                AND b.target_id=p.target_id AND b.connector_id=p.connector_id
                AND (b.id=p.id OR (l.match_source_id IS NULL AND p.primary_customer_source_id IS NULL
                    AND BINARY b.primary_customer_source_id=BINARY p.source_object_id AND b.source_status IN ('A','T')
                    AND BINARY b.source_object_id=BINARY COALESCE(b.source_fields_json->>'$.clientGUID',b.source_fields_json->>'$.clientGuid')))
            JOIN crm_store_master s ON s.tenant_id=l.tenant_id AND s.id=l.store_id
            JOIN crm_store_summary q ON q.tenant_id=s.tenant_id AND q.store_id=s.id
                AND q.admin_area_code=s.admin_area_code AND q.admin_area_version=s.admin_area_version
            WHERE l.tenant_id=? AND l.status='ACTIVE' AND (l.match_source_id IS NULL OR q.city_code='610100')
                AND s.record_status='ACTIVE' AND q.record_status='ACTIVE' AND q.pool_type IN ('PUBLIC','PRIVATE')
                AND
            """ + VALID_SOURCE;

    static List<StoreMatcher.Link> verified(JdbcTemplate db, String tenant, StoreMatch.Ref ref) {
        return db.query("""
                SELECT l.store_id,l.effective_from,l.effective_to,l.branch_key
                """ + ACTIVE + """
                AND q.city_code='610100' AND b.id=UUID_TO_BIN(?) AND l.effective_from<=? AND l.effective_to>?
                AND (l.branch_key='' OR ?='' OR l.branch_key=?)
                """, (r,i) -> new StoreMatcher.Link(r.getLong(1),r.getLong(2),r.getLong(3),true,
                        r.getString(4).isEmpty() || r.getString(4).equals(ref.branch())),
                tenant,ref.binding().toString(),ref.transactionMs(),ref.transactionMs(),ref.branch(),ref.branch());
    }

    private record Link(String customerId, String code, String originalCode, String number, String originalNumber,
                        Target target, Interval interval, Long synced, String sourceObjectId) {}

    private List<Link> visible(String tenant, List<StoreScope> scopes, String storeId, boolean includeAccounts) {
        var args = new ArrayList<Object>();
        args.add(tenant);
        var filter = new StringBuilder();
        // 订单历史和权限目录按主关联计数，只有来源展示和按订货宝编号检索需要展开其他账号。
        if (!includeAccounts) filter.append(" AND b.id=l.binding_id");
        if (storeId != null) {
            filter.append(" AND l.store_id=?");
            args.add(storeId);
        }
        for (var scope : scopes) {
            var predicate = StoreScopeSql.compile(scope);
            filter.append(" AND q.admin_area_version=? AND (").append(predicate.sql()).append(")");
            args.add(scope.catalog().version());
            args.addAll(predicate.args());
        }
        return db.query("""
                SELECT l.customer_id,c.customer_code,l.customer_code,b.source_code,IF(b.id=l.binding_id,l.source_code,b.source_code),
                       s.id,s.name,s.address,l.effective_from,l.effective_to,l.branch_key,b.synced_at,b.source_object_id
                """ + ACTIVE + filter + " ORDER BY l.customer_id,b.source_code,l.effective_from,l.id,b.id",
                (r,i) -> new Link(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5),
                        new Target(r.getString(1), r.getString(6), r.getString(7), r.getString(8)),
                        new Interval(r.getString(6), r.getLong(9), r.getLong(10), r.getString(11)),
                        r.getObject(12,LocalDateTime.class).toInstant(ZoneOffset.UTC).toEpochMilli(), r.getString(13)), args.toArray());
    }

    private static List<String> historical(List<History> history, Link link) {
        var codes = new TreeSet<String>();
        codes.add(link.originalCode());
        for (var row : history) {
            if (link.customerId().equals(row.customerId()) && row.code() != null && !row.code().isBlank()
                    && row.transactionMs() >= link.interval().fromMs() && row.transactionMs() < link.interval().untilMs())
                codes.add(row.code());
        }
        codes.remove(link.code());
        return List.copyOf(codes);
    }

    public List<Entry> sources(String tenant, String storeId, List<History> history) {
        return visible(tenant, List.of(), storeId,true).stream().map(l ->
                new Entry("订货宝", l.number(), l.code(), historical(history,l), l.interval().branch(), "ACTIVE",
                        l.interval().fromMs(), l.interval().untilMs(), l.synced(),l.sourceObjectId())).toList();
    }

    public List<Target> lookup(List<StoreScope> scopes, String code, String sourceCode, Set<String> customers,
                               List<History> history) {
        String tenant = scopes.getFirst().access().tenantId();
        return visible(tenant,scopes,null,sourceCode!=null).stream().filter(l ->
                customers.contains(l.customerId()) || code != null && (code.equals(l.code()) || historical(history,l).contains(code))
                || sourceCode != null && (sourceCode.equals(l.number()) || sourceCode.equals(l.originalNumber())))
                .map(Link::target).distinct().toList();
    }

    public Directory directory(List<StoreScope> scopes) {
        String tenant = scopes.getFirst().access().tenantId();
        String region = region(tenant);
        boolean all = scopes.stream().allMatch(StoreScope::unrestricted);
        var intervals = new HashMap<String,List<Interval>>();
        for (var l : visible(tenant,scopes,null,false))
            intervals.computeIfAbsent(l.customerId(), ignored -> new ArrayList<>()).add(l.interval());
        var accounts = new HashMap<String,Account>();
        db.query("""
                SELECT c.id,c.customer_code,COUNT(b.id),(
                    SELECT COUNT(*) FROM crm_source_store_link l WHERE l.tenant_id=? AND l.customer_id=c.id AND l.status='ACTIVE')
                FROM crm_customer c LEFT JOIN crm_source_binding b
                ON b.tenant_id=UUID_TO_BIN(c.tenant_id) AND b.target_id=c.party_id AND
                """ + VALID_SOURCE + """
                WHERE c.tenant_id=? AND c.region_code=? AND c.deleted=0
                GROUP BY c.id,c.customer_code
                """, (RowCallbackHandler) r -> {
            String id = r.getString(1);
            var links = intervals.getOrDefault(id,List.of());
            if (all || !links.isEmpty() && links.size() == r.getInt(4))
                accounts.put(id, new Account(r.getString(2), r.getInt(3), links));
        },tenant,tenant,region);
        return new Directory(region,all,accounts);
    }

    private List<StoreMatch.Row> matches(List<StoreScope> scopes, Set<String> ids) {
        var reader = new MatchPageReader(db,scopes.subList(2, scopes.size()));
        return reader.read(scopes.get(0),scopes.get(1),CITY,"ALL",1,100,ids).items();
    }

    private static final String APPROVABLE = """
                AND b.source_status IN ('A','T')
                AND NULLIF(TRIM(b.source_code),'') IS NOT NULL AND NULLIF(TRIM(b.source_object_id),'') IS NOT NULL
                AND BINARY b.source_object_id=BINARY COALESCE(b.source_fields_json->>'$.clientGUID',b.source_fields_json->>'$.clientGuid')
                AND s.record_status='ACTIVE' AND q.record_status='ACTIVE' AND s.business_status IN ('OPEN','UNKNOWN')
                AND q.business_status=s.business_status AND q.city_code='610100' AND q.county_code=s.admin_area_code
                AND x.area_code=q.county_code
                AND (b.source_fields_json->>'$.clientCity'='西安市'
                    OR b.source_fields_json->>'$.clientCity' LIKE '陕西省-西安市-%')
                AND ((q.pool_type='PUBLIC' AND q.owner_employee_id IS NULL AND q.current_ownership_id IS NULL)
                    OR (q.pool_type='PRIVATE' AND o.owner_employee_id=q.owner_employee_id AND o.ended_at IS NULL
                        AND o.hold_reason IS NULL AND o.started_at<=UTC_TIMESTAMP(6) AND o.deadline_at>UTC_TIMESTAMP(6)
                        AND q.deadline_at>UTC_TIMESTAMP(6)))
                AND x.reason NOT IN ('SOURCE_REGION','MERGE_CYCLE','BROKEN_LINK','LINK_OVERLAP','FROZEN')
                """;

    private Map<String,List<String>> eligible(String tenant, Set<String> ids) {
        var result = new HashMap<String,List<String>>();
        var args = new ArrayList<Object>();
        args.add(tenant);
        args.addAll(ids);
        db.query("""
                SELECT x.id,k.store_id FROM crm_match_source x
                JOIN crm_match_candidate k ON k.tenant_id=x.tenant_id AND k.source_id=x.id
                JOIN crm_source_binding b ON b.tenant_id=UUID_TO_BIN(x.tenant_id) AND b.id=x.binding_id
                JOIN crm_store_master s ON s.tenant_id=k.tenant_id AND s.id=k.store_id
                JOIN crm_store_summary q ON q.tenant_id=s.tenant_id AND q.store_id=s.id
                LEFT JOIN crm_store_ownership o ON o.tenant_id=q.tenant_id AND o.id=q.current_ownership_id AND o.store_id=q.store_id
                WHERE x.tenant_id=? AND x.id IN (%s)
                """.formatted(String.join(",",Collections.nCopies(ids.size(),"?"))) + APPROVABLE + """
                AND NOT EXISTS (SELECT 1 FROM crm_source_store_link l
                    WHERE l.tenant_id=x.tenant_id AND l.status='ACTIVE'
                    AND (l.binding_id=x.binding_id OR (l.match_source_id IS NULL AND l.connector_id=b.connector_id
                        AND BINARY l.source_object_id=BINARY b.primary_customer_source_id))
                    AND (l.branch_key='' OR x.branch_key='' OR l.branch_key=x.branch_key)
                    AND l.effective_from<x.until_ms AND l.effective_to>x.from_ms)
                """, (RowCallbackHandler) r -> result.computeIfAbsent(r.getString(1),ignored -> new ArrayList<>())
                .add(r.getString(2)), args.toArray());
        return result;
    }

    private record Source(String id, String binding, String customerId, String customerCode, String sourceCode,
                          String branch, long from, long until, String run, String version, long epoch,
                          UUID linkId, long revision, String linkedStore, String customerName) {
        Preview preview(boolean writable, List<String> stores) {
            return new Preview(customerId, customerCode, sourceCode, branch, linkId,
                    linkId == null ? epoch : revision, linkedStore, writable, customerName, from, until, stores);
        }
    }

    private List<Source> sources(String tenant, Set<String> ids) {
        var args = new ArrayList<Object>();
        args.add(region(tenant));
        args.add(tenant);
        args.addAll(ids);
        return db.query("""
                SELECT x.id,BIN_TO_UUID(x.binding_id),c.id,c.customer_code,b.source_code,x.branch_key,
                    COALESCE(l.effective_from,x.from_ms),COALESCE(l.effective_to,x.until_ms),x.run_id,x.evidence_version,
                    (SELECT COALESCE(SUM(a.revision),0) FROM crm_source_store_link a
                     WHERE a.tenant_id=x.tenant_id AND a.binding_id=x.binding_id),
                    l.id,l.revision,l.store_id,c.customer_name
                FROM crm_match_source x
                JOIN crm_source_binding b ON b.tenant_id=UUID_TO_BIN(x.tenant_id) AND b.id=x.binding_id
                JOIN crm_customer c ON c.tenant_id=x.tenant_id COLLATE utf8mb4_0900_ai_ci
                    AND c.party_id=b.target_id AND c.deleted=0 AND c.region_code=?
                LEFT JOIN crm_source_store_link l ON l.tenant_id=x.tenant_id AND l.binding_id=x.binding_id
                    AND l.customer_id=c.id AND l.status='ACTIVE' AND l.branch_key=x.branch_key
                    AND l.effective_from<=x.transaction_ms AND l.effective_to>x.transaction_ms
                WHERE x.tenant_id=? AND x.id IN (%s) AND %s AND %s
                """.formatted(String.join(",",Collections.nCopies(ids.size(),"?")), VALID_SOURCE, JdbcStoreMatchStore.CURRENT),
                (r,i) -> new Source(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),
                        r.getString(6),r.getLong(7),r.getLong(8),r.getString(9),r.getString(10),r.getLong(11),
                        r.getString(12) == null ? null : UUID.fromString(r.getString(12)),r.getLong(13),r.getString(14),r.getString(15)),
                args.toArray());
    }

    private static boolean hasTarget(StoreMatch.Row row, String id) {
        return row.candidates().stream().anyMatch(c -> c.storeId().equals(id) && c.version().equals(row.version())
                && !c.reasons().contains("OTHER_CITY") && !c.reasons().contains("MERGED_FROM"));
    }

    public Map<String, Preview> previews(List<StoreScope> scopes, Set<String> ids, boolean writable) {
        var allowed = new HashMap<String,StoreMatch.Row>();
        for (var row : matches(scopes,ids)) {
            if (row.version() != null && !row.candidates().isEmpty()) allowed.put(row.id(),row);
        }
        if (allowed.isEmpty()) return Map.of();
        var result = new HashMap<String,Preview>();
        var seen = new HashSet<String>();
        String tenant = scopes.getFirst().access().tenantId();
        var eligible = writable ? eligible(tenant,allowed.keySet()) : Map.<String,List<String>>of();
        for (var source : sources(tenant, allowed.keySet())) {
            var row = allowed.get(source.id());
            if (!seen.add(source.id())) {
                result.remove(source.id());
                continue;
            }
            if (source.linkId() == null || hasTarget(row,source.linkedStore()))
                result.put(source.id(), source.preview(writable,eligible.getOrDefault(source.id(),List.of())));
        }
        return result;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void decide(List<StoreScope> scopes, Decision command, List<History> history) {
        var actor = scopes.getFirst().access();
        String tenant = actor.tenantId();
        String sourceId = command.sourceId().toString();
        // The binding exists even on first approval. Locking it serialises empty-range checks and revocations.
        var locked = db.queryForList("""
                SELECT b.id FROM crm_match_source x
                JOIN crm_source_binding b ON b.tenant_id=UUID_TO_BIN(x.tenant_id) AND b.id=x.binding_id
                JOIN crm_match_candidate k ON k.tenant_id=x.tenant_id AND k.source_id=x.id AND k.store_id=?
                JOIN crm_store_master s ON s.tenant_id=k.tenant_id AND s.id=k.store_id AND s.revision=k.store_revision
                JOIN crm_store_summary q ON q.tenant_id=s.tenant_id AND q.store_id=s.id
                WHERE x.tenant_id=? AND x.id=? AND x.evidence_version=? AND q.city_code='610100'
                FOR UPDATE
                """,command.storeId(),tenant,sourceId,command.version());
        check(locked.size() == 1);
        var selected = Set.of(sourceId);
        var rows = matches(scopes,selected);
        check(rows.size() == 1 && command.version().equals(rows.getFirst().version())
                && hasTarget(rows.getFirst(),command.storeId()));
        var records = sources(tenant,selected);
        check(records.size() == 1);
        var source = records.getFirst();
        var before = source.preview(true,List.of());
        check(Objects.equals(before.linkId(),command.linkId()) && before.revision() == command.revision());
        if (command.linkId() == null) approve(tenant,actor.userId(),source,command,history);
        else revoke(tenant,actor.userId(),source,command);
    }

    private void approve(String tenant, String actor, Source source, Decision command, List<History> history) {
        Integer overlaps = db.queryForObject("""
                SELECT COUNT(*) FROM crm_source_store_link l
                JOIN crm_source_binding b ON b.tenant_id=UUID_TO_BIN(l.tenant_id)
                WHERE l.tenant_id=? AND l.status='ACTIVE' AND b.id=UUID_TO_BIN(?)
                AND (l.binding_id=b.id OR (l.match_source_id IS NULL AND l.connector_id=b.connector_id
                    AND BINARY l.source_object_id=BINARY b.primary_customer_source_id))
                AND (l.branch_key='' OR ?='' OR l.branch_key=?) AND l.effective_from<? AND l.effective_to>?
                """, Integer.class,tenant,source.binding(),source.branch(),source.branch(),source.until(),source.from());
        check(Objects.equals(overlaps,0));
        String link = UUID.randomUUID().toString();
        var codes = history.stream().filter(h -> source.customerId().equals(h.customerId())
                && h.transactionMs() >= source.from() && h.transactionMs() < source.until())
                .map(History::code).filter(Objects::nonNull).distinct().sorted().toList();
        int count = db.update("""
                INSERT INTO crm_source_store_link(tenant_id,id,connector_id,source_system,binding_id,source_object_id,
                    source_code,customer_id,customer_code,historical_codes,store_id,branch_key,run_id,match_source_id,
                    evidence_version,effective_from,effective_to,status,revision,approved_by,approved_at,approval_reason)
                SELECT x.tenant_id,?,b.connector_id,b.source_system,b.id,b.source_object_id,b.source_code,c.id,
                    c.customer_code,?,s.id,x.branch_key,x.run_id,x.id,x.evidence_version,x.from_ms,x.until_ms,
                    'ACTIVE',1,?,UTC_TIMESTAMP(6),?
                FROM crm_match_source x
                JOIN crm_source_binding b ON b.tenant_id=UUID_TO_BIN(x.tenant_id) AND b.id=x.binding_id
                JOIN crm_customer c ON c.tenant_id=x.tenant_id COLLATE utf8mb4_0900_ai_ci
                    AND c.id=? AND c.party_id=b.target_id AND c.deleted=0 AND c.status_code='ACTIVE' AND c.region_code=?
                JOIN crm_store_master s ON s.tenant_id=x.tenant_id AND s.id=?
                JOIN crm_store_summary q ON q.tenant_id=s.tenant_id AND q.store_id=s.id
                LEFT JOIN crm_store_ownership o ON o.tenant_id=q.tenant_id AND o.store_id=q.store_id AND o.id=q.current_ownership_id
                WHERE x.tenant_id=? AND x.id=? AND x.evidence_version=?
                """ + APPROVABLE,link,json.writeValueAsString(codes),actor,command.reason().strip(),source.customerId(),region(tenant),
                command.storeId(),tenant,source.id(),source.version());
        check(count == 1);
        audit(tenant,link,actor,command.reason().strip(),null);
    }

    private void revoke(String tenant, String actor, Source source, Decision command) {
        String id = command.linkId().toString();
        check(command.storeId().equals(source.linkedStore()));
        // Only the original approval is reversible here. Later revisions need their own review.
        var before = db.queryForList("""
                SELECT a.after_value FROM crm_source_store_change a
                JOIN crm_source_store_link l ON l.tenant_id=a.tenant_id AND l.id=a.link_id AND l.revision=a.revision
                WHERE a.tenant_id=? AND a.link_id=? AND a.revision=1 AND l.status='ACTIVE' AND l.match_source_id IS NOT NULL
                AND l.binding_id=UUID_TO_BIN(?) AND l.store_id=? AND l.customer_id=?
                FOR UPDATE
                """,String.class,tenant,id,source.binding(),command.storeId(),source.customerId());
        check(before.size() == 1);
        check(db.update("""
                UPDATE crm_source_store_link SET status='REVOKED',revision=revision+1,revoked_by=?,
                    revoked_at=UTC_TIMESTAMP(6),revoke_reason=?
                WHERE tenant_id=? AND id=? AND revision=? AND status='ACTIVE'
                """,actor,command.reason().strip(),tenant,id,command.revision()) == 1);
        audit(tenant,id,actor,command.reason().strip(),before.getFirst());
    }

    private void audit(String tenant, String id, String actor, String reason, String before) {
        check(db.update("""
                INSERT INTO crm_source_store_change(tenant_id,link_id,revision,before_value,after_value,actor_id,reason,occurred_at)
                SELECT tenant_id,id,revision,?,JSON_OBJECT('status',status,'revision',revision,'store',CAST(store_id AS CHAR),
                    'customer',CAST(customer_id AS CHAR),'binding',BIN_TO_UUID(binding_id),'branch',branch_key,
                    'from',effective_from,'until',effective_to,'evidence',evidence_version),?,?,UTC_TIMESTAMP(6)
                FROM crm_source_store_link WHERE tenant_id=? AND id=?
                """,before,actor,reason,tenant,id) == 1);
    }
}
