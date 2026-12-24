package com.rigour.merchant.infrastructure.persistence.repository;

import com.rigour.merchant.api.v1.model.StoreMatch.Batch;
import com.rigour.merchant.application.port.out.StoreMatchStore.Index;
import com.rigour.merchant.domain.store.StoreMatcher;
import com.rigour.merchant.domain.store.StoreMatcher.Place;
import com.rigour.settings.api.v1.model.AdminDivisionCatalog;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import tools.jackson.databind.ObjectMapper;

/** Page the tenant by store key once. Only exact names and verified phone tokens span cities. */
final class MatchIndexReader {
    private final JdbcTemplate db;
    private final String tenant;
    private final Mac phone;
    private final Map<String,AdminDivisionCatalog.Node> nodes=new HashMap<>();
    private static final Pattern MOBILE=Pattern.compile("(?<![0-9])(?:\\+?86[- ]?)?(1[3-9][0-9][- ]?[0-9]{4}[- ]?[0-9]{4})(?![0-9])");
    MatchIndexReader(JdbcTemplate db,Batch b,AdminDivisionCatalog catalog,String encoded){
        this.db=db;
        tenant=b.tenant().toString();
        catalog.nodes().forEach(n->nodes.put(n.code(),n));
        try{
            var key=Base64.getDecoder().decode(encoded);
            if(key.length<32)throw new IllegalArgumentException();
            phone=Mac.getInstance("HmacSHA256");
            phone.init(new SecretKeySpec(key,"HmacSHA256"));
        }catch(GeneralSecurityException e){throw new IllegalStateException("KEY_UNAVAILABLE");}
    }
    Set<String> tokens(String text){
        var tokens=new TreeSet<String>();
        var m=MOBILE.matcher(Objects.toString(text,""));
        while(m.find()){
            String value=tenant+"/"+m.group(1).replace("-","").replace(" ","");
            tokens.add(HexFormat.of().formatHex(phone.doFinal(value.getBytes(StandardCharsets.UTF_8))));
        }
        return tokens;
    }
    private String city(String area){
        var n=nodes.get(area);
        if(n==null)return null;
        if(!"COUNTY".equals(n.level()))return area;
        var parent=nodes.get(n.parentCode());
        if(parent==null)return null;
        if("PROVINCE".equals(parent.level()) && !Set.of("110000","120000","310000","500000").contains(parent.code()))return area;
        return parent.code();
    }
    boolean conflict(String city,String district,String label,String area){
        return contradicts(city,label,"PREFECTURE") || district!=null && contradicts(district,area,"COUNTY");
    }
    private boolean contradicts(String code,String text,String level){
        if(text==null || text.isBlank() || nodes.get(code).name().equals(text.strip()))return false;
        return nodes.values().stream().anyMatch(n->level.equals(n.level()) && n.name().equals(text.strip()));
    }
    // IDs and optimistic revisions only. Revoking a method or a store role invalidates the preview.
    static String phoneVersion(List<String> revisions){
        return com.rigour.merchant.api.v1.model.StoreMatch.digest(String.join(",",revisions).getBytes(StandardCharsets.UTF_8));
    }
    Index build(Batch b){
        Map<Long,String> versions=new HashMap<>();
        var matcher=new StoreMatcher(b.city(),nodes.get(b.city()).name());
        var json=new ObjectMapper();
        MessageDigest hash;
        try{hash=MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
        hash.update(json.writeValueAsBytes(List.of(b.tenant(),b.areaVersion(),b.city(),b.rule(),tokens("13000000000"))));
        long cursor=0;
        while(true){
            var page=db.query("""
                    SELECT s.id,s.revision,s.name,s.address,s.record_status,s.merged_into_store_id,
                           s.admin_area_code,s.admin_area_version,s.area_resolution,s.longitude,s.latitude,
                           s.coordinate_system,s.business_status,q.store_id,q.county_code,o.hold_reason
                    FROM crm_store_master s
                    LEFT JOIN crm_store_summary q ON q.tenant_id=s.tenant_id AND q.store_id=s.id
                    LEFT JOIN crm_store_ownership o ON o.tenant_id=q.tenant_id AND o.id=q.current_ownership_id
                        AND o.store_id=s.id AND o.ended_at IS NULL
                    WHERE s.tenant_id=? AND s.id>? AND s.record_status<>'DELETED' ORDER BY s.id LIMIT 1000
                    """,(r,i)->{
                String area=r.getString("admin_area_code");
                boolean gcj="GCJ02".equals(r.getString("coordinate_system"));
                boolean blocked=r.getString("hold_reason")!=null || r.getObject("store_id")==null || city(area)==null
                        || !b.areaVersion().equals(r.getString("admin_area_version"))
                        || "PENDING_COUNTY".equals(r.getString("area_resolution")) || "CLOSED".equals(r.getString("business_status"));
                return new Place(r.getLong("id"),r.getLong("revision"),city(area),r.getString("county_code"),
                        r.getString("name"),r.getString("address"),r.getString("record_status"),
                        r.getObject("merged_into_store_id",Long.class),blocked,gcj?r.getObject("longitude",Double.class):null,
                        gcj?r.getObject("latitude",Double.class):null);
            },tenant,cursor);
            if(page.isEmpty())break;
            long last=page.getLast().id();
            var aliases=new HashMap<Long,List<String>>();
            var numbers=new HashMap<Long,Set<String>>();
            var revisions=new HashMap<Long,List<String>>();
            db.query("""
                    SELECT store_id,IF(event_type='SEARCH_ALIAS',reason,before_data->>'$.name')
                    FROM crm_store_event WHERE tenant_id=? AND store_id>? AND store_id<=?
                    AND event_type IN ('SEARCH_ALIAS','PROFILE_UPDATED') ORDER BY store_id,id
                    """,(RowCallbackHandler)r->{
                String alias=r.getString(2);
                if(alias!=null && !"null".equals(alias))aliases.computeIfAbsent(r.getLong(1),k->new ArrayList<>()).add(alias);
            },tenant,cursor,last);
            db.query("""
                    SELECT c.store_id,m.method_value,CONCAT_WS('/',c.contact_id,c.revision,m.id,m.revision) FROM crm_store_contact c
                    JOIN crm_contact_method m ON m.tenant_id=c.tenant_id AND m.contact_id=c.contact_id
                    WHERE c.tenant_id=? AND c.store_id>? AND c.store_id<=? AND c.status_code='ACTIVE'
                    AND m.method_type='PHONE' AND m.status_code='VERIFIED' ORDER BY c.store_id,m.id
                    """,(RowCallbackHandler)r->{
                        numbers.computeIfAbsent(r.getLong(1),k->new TreeSet<>()).addAll(tokens(r.getString(2)));
                        revisions.computeIfAbsent(r.getLong(1),k->new ArrayList<>()).add(r.getString(3));
                    },
                    tenant,cursor,last);
            for(var place:page){
                var names=aliases.getOrDefault(place.id(),List.of());
                var phones=numbers.getOrDefault(place.id(),Set.of());
                matcher.index(place,names,phones);
                var revision=revisions.getOrDefault(place.id(),List.of());
                if(!revision.isEmpty())versions.put(place.id(),phoneVersion(revision));
                hash.update(json.writeValueAsBytes(List.of(place,names,phones,revision)));
            }
            cursor=last;
        }
        return new Index(HexFormat.of().formatHex(hash.digest()),matcher,versions);
    }
}
