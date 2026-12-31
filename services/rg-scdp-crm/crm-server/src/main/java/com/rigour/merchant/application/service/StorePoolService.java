package com.rigour.merchant.application.service;

import com.rigour.merchant.api.v1.model.NearbyModels;

import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.merchant.application.port.out.*;
import com.rigour.shared.context.AuthorizationDeniedException;
import com.rigour.shared.core.exception.RequestValidationException;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class StorePoolService {
    @org.springframework.beans.factory.annotation.Value("${crm.contact-roles.read-enabled:false}")
    private boolean readRoles;
    @org.springframework.beans.factory.annotation.Value("${crm.contact-roles.write-enabled:false}")
    private boolean writeRoles;
    private final StoreReferenceClient references;
    private final CrmEmployeeClient employees;
    private final StorePoolStore store;
    private final StorePoiClient pois;
    private final StoreLifecycleService lifecycle;
    private final StorefrontRecognition storefronts;
    private final StoreCandidateTickets tickets;
    public StorePoolService(StoreReferenceClient references, CrmEmployeeClient employees, StorePoolStore store, StorePoiClient pois, StoreLifecycleService lifecycle, StorefrontRecognition storefronts) {
        this(references,employees,store,pois,lifecycle,storefronts,null);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public StorePoolService(StoreReferenceClient references, CrmEmployeeClient employees, StorePoolStore store,
            StorePoiClient pois, StoreLifecycleService lifecycle, StorefrontRecognition storefronts, StoreCandidateTickets tickets) {
        this.tickets=tickets;
        this.storefronts=storefronts;
        this.references=references;this.employees=employees;this.store=store;this.pois=pois;this.lifecycle=lifecycle;
    }
    public static String action(String view) {
        return switch(view) {case "PUBLIC"->"crm:pool:public-read";case "MINE"->"crm:pool:private-read";case "TEAM"->"crm:pool:team-read";case "COOPERATED"->"crm:store:cooperation-read";case "ALL"->"crm:store:library-read";case "LEADS"->"crm:lead:read";case "COVERAGE"->"crm:coverage:read";default->throw new RequestValidationException("门店视图无效");};
    }
    public StoreScope scope(String action) {
        var access=references.access(action); var catalog=references.divisions(); var members=new HashMap<String,List<String>>();
        for(var grant:access.grants()) if("DEPARTMENT".equals(grant.ownerScope()))
            for(String department:grant.departmentIds()) members.computeIfAbsent(department+":"+grant.descendants(),d->employees.departmentMembers(access.tenantId(),List.of(department),grant.descendants()));
        return new StoreScope(access,catalog,members);
    }
    public StoreScope scopeForStore(String action,String id) {
        var scope=scope(action);store.detail(scope,id);return scope;
    }
    Row visibleStore(StoreScope scope,String id) {
        return store.detail(scope,id);
    }
    public com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Policy poolPolicy() {
        return store.currentPolicy(references.access("crm:store:manage").tenantId());
    }
    public List<com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Policy> poolPolicyHistory() {
        return store.policyHistory(references.access("crm:store:manage").tenantId());
    }
    public com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Policy publishPoolPolicy(com.rigour.merchant.api.v1.model.StorePoolPolicyModels.Publish c) {
        if(c==null)throw new RequestValidationException("请填写客户保护规则");
        request(c.requestId());required(c.description(),500,"修改说明");
        if(c.expectedVersion()<0 || c.firstVisitHours()<1 || c.firstVisitHours()>65535
                || c.followupDays()<1 || c.followupDays()>65535 || c.cooperatingDays()<1 || c.cooperatingDays()>65535
                || c.returnCooldownHours()<1 || c.returnCooldownHours()>65535
                || c.activityDays()<1 || c.activityDays()>65535 || c.dueSoonHours()<1 || c.dueSoonHours()>65535)
            throw new RequestValidationException("各期限须为 1–65535 的整数");
        return store.publishPolicy(scope("crm:store:manage"),c);
    }
    public Context maintenanceContext(String id){id(id);return scopeForStore("crm:store:manage",id).context();}
    public List<Event> events(String id,String view){
        return history(id,view,s->store.events(s,id).stream().map(e->StoreDetailRead.event(e,view)).toList());
    }
    public void update(String id,Update c){
        id(id);request(c.requestId());
        if (c.amapPoiId()!=null && !c.amapPoiId().matches("[A-Za-z0-9]{1,64}")) throw new RequestValidationException("高德门店编码无效");
        required(c.name(),200,"门店名称");required(c.address(),500,"门店地址");required(c.reason(),500,"修改原因");
        if(c.publicPhone()!=null&&c.publicPhone().length()>50)throw new RequestValidationException("电话过长");
        if(c.storeTypeCode()!=null&&!c.storeTypeCode().isBlank()&&!c.storeTypeCode().matches("[A-Z][A-Z0-9_]{0,31}"))throw new RequestValidationException("门店类型编码无效");
        var access=scope("crm:store:manage");
        store.detail(access,id);
        if(c.businessStatus()!=null)validateBusinessStatus(access,c.businessStatus().status(),c.businessStatus().reason());
        if(c.location()!=null) {
            maintenanceArea(access,c.location().areaCode());
            var l=c.location();
            if((l.longitude()==null)!=(l.latitude()==null)||(l.longitude()==null&&l.coordinateSystem()!=null)||l.longitude()!=null&&
                    (l.longitude().abs().doubleValue()>180||l.latitude().abs().doubleValue()>90||
                    !Set.of("GCJ02","WGS84").contains(Objects.toString(l.coordinateSystem(),""))))
                throw new RequestValidationException("请填写成对的有效经纬度并选择坐标系");
        }
        if(c.amapPoiId()!=null) {
            if(!c.amapPoiId().matches("[A-Za-z0-9]{1,64}"))throw new RequestValidationException("POI 编码无效");
            var poi=pois.detail(access.access().tenantId(),c.amapPoiId());
            if(poi==null||!c.amapPoiId().equals(poi.id())||!usablePoi(access,poi))
                throw new RequestValidationException("该 POI 无法核验或不在可维护地区范围");
            var l=c.location();
            if(l==null||!poi.areaCode().equals(l.areaCode())||!"GCJ02".equals(l.coordinateSystem())||
                    l.longitude()==null||l.latitude()==null||poi.longitude().compareTo(l.longitude())!=0||poi.latitude().compareTo(l.latitude())!=0)
                throw new RequestValidationException("所选 POI 的地区或坐标已变化，请重新查询并选择");
        }
        if(c.storeTypeCode()!=null&&!c.storeTypeCode().isBlank()&&!references.storeTypeCodes(access.access().tenantId()).contains(c.storeTypeCode()))throw new RequestValidationException("请选择字典中启用的门店类型");
        store.update(access,id,c);
    }
    public List<Poi> poiCandidates(String id,String keyword,String areaCode) {
        id(id);required(keyword,200,"门店名称");
        var scope=scopeForStore("crm:store:manage",id);
        maintenanceArea(scope,areaCode);
        return pois.search(scope.access().tenantId(),keyword.strip(),areaCode).stream()
                .filter(p->usablePoi(scope,p)&&areaCode.equals(p.areaCode())).toList();
    }
    private static boolean usablePoi(StoreScope scope,Poi poi) {
        return poi!=null&&poi.areaCode()!=null&&scope.permitsArea(poi.areaCode())&&poi.longitude()!=null&&poi.latitude()!=null
                &&poi.longitude().abs().doubleValue()<=180&&poi.latitude().abs().doubleValue()<=90
                &&(poi.longitude().signum()!=0 || poi.latitude().signum()!=0);
    }
    private static void maintenanceArea(StoreScope scope,String code) {
        var node=scope.nodes().get(code);
        if(node==null||!scope.permitsArea(code))throw new AuthorizationDeniedException("store-area");
        boolean leaf="PREFECTURE".equals(node.level())&&scope.catalog().nodes().stream().noneMatch(n->code.equals(n.parentCode()));
        if(!"COUNTY".equals(node.level())&&!leaf)throw new RequestValidationException("请选择区县或合法的无县级建制城市");
    }
    void refreshPrivateList(StoreScope scope) {
        if ("crm:pool:private-read".equals(scope.access().action())) lifecycle.refreshDueForOwner(scope.access().tenantId(),scope.access().employeeId());
    }
    public Context context(String view) {
        var context=scope(action(view)).context(readRoles && writeRoles);
        if (!"LEADS".equals(view) || !context.permissions().contains("crm:lead:review")) return context;
        var reviewer=references.access("crm:lead:review");
        if (reviewer.grants().stream().anyMatch(g -> "ALL".equals(g.ownerScope()) ||
                ("DEPARTMENT".equals(g.ownerScope()) && !g.departmentIds().isEmpty()))) return context;
        var permissions=new TreeSet<>(context.permissions());
        permissions.remove("crm:lead:review"); permissions.remove("crm:lead:revoke");
        return new Context(context.areaVersion(),context.scopeLabel(),context.national(),context.areas(),
                permissions,context.employeeId(),context.emptyScopeReason());
    }
    public Page list(Query query) {
        listView(query.view());validate(query);var scope=scope(action(query.view()));
        refreshPrivateList(scope);
        var types=typeCodes(scope,query);
        if ("ownerName".equals(query.sortBy())) {
            var codes=store.listOwnerCodes(scope,query,types);
            return store.list(scope,query,types,employees.names(scope.access().tenantId(),codes));
        }
        return store.list(scope,query,types);
    }
    public FollowupEvidencePage followupEvidence(String view, java.time.LocalDate from,
            java.time.LocalDate through, String ownerCode, String cursor, int size) {
        var today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        if (!Set.of("MINE", "TEAM").contains(view) || from.isAfter(through)
                || !java.time.YearMonth.from(from).equals(java.time.YearMonth.from(through))
                || through.isAfter(today) || size < 1 || size > 100
                || (ownerCode != null && (ownerCode.isBlank() || ownerCode.length() > 50)))
            throw new RequestValidationException("请选择有效的跟进月份、员工与分页范围");
        var query = new Query(view, null, null, null, null, null, null, null, null, null, cursor, size);
        validate(query);
        return store.followupEvidence(scope(action(view)), query, ownerCode, from, through);
    }
    public NearbyModels.Page<Row> nearby(Query query,NearbyModels.Query near) {
        if(!Set.of("PUBLIC","MINE").contains(query.view()))throw new RequestValidationException("此门店视图不支持附近排序");
        validate(query);var scope=scope(action(query.view()));
        var origin=nearbyOrigin(scope,near);
        refreshPrivateList(scope);
        return store.nearby(scope,query,typeCodes(scope,query),origin,near.nearCursor());
    }
    public NearbyModels.Origin nearbyOrigin(String view,NearbyModels.Query near) {
        if(!Set.of("PUBLIC","MINE").contains(view))throw new RequestValidationException("门店视图无效");
        return nearbyOrigin(scope(action(view)),near);
    }
    public NearbyModels.Origin nearbyOrigin(StoreScope scope,NearbyModels.Query near) {
        if(near==null||near.nearLongitude()==null||near.nearLatitude()==null||!Double.isFinite(near.nearLongitude())||!Double.isFinite(near.nearLatitude())
                ||Math.abs(near.nearLongitude())>180||Math.abs(near.nearLatitude())>90||!"WGS84".equals(near.nearCoordinateSystem())
                ||near.nearCursor()!=null&&near.nearCursor().length()>512)throw new RequestValidationException("请提供有效的设备 WGS84 定位");
        var point=pois.convertGps(scope.access().tenantId(),near.nearLongitude(),near.nearLatitude());
        if(point==null||!"GCJ02".equals(point.coordinateSystem())||!Double.isFinite(point.longitude())||!Double.isFinite(point.latitude())
                ||Math.abs(point.longitude())>180||Math.abs(point.latitude())>90)throw new RequestValidationException("坐标转换未完成，请重新定位");
        return new NearbyModels.Origin(near.nearLongitude(),near.nearLatitude(),point.longitude(),point.latitude());
    }
    long count(StoreScope scope,Query query) {
        listView(query.view());validate(query);
        if(!action(query.view()).equals(scope.access().action()))throw new AuthorizationDeniedException("store-count-scope");
        return store.count(scope,query,typeCodes(scope,query));
    }
    public MapResult map(Query query,MapWindow window) {
        listView(query.view());validate(query);validateWindow(window,false);
        var scope=scope(action(query.view()));
        return store.map(scope,query,typeCodes(scope,query),window);
    }
    public Page mapStores(Query query,MapWindow window,String coordinateSystem) {
        listView(query.view());validate(query);validateWindow(window,true);
        if(!Set.of("GCJ02","WGS84").contains(coordinateSystem))throw new RequestValidationException("坐标系无效");
        var scope=scope(action(query.view()));
        return store.mapStores(scope,query,typeCodes(scope,query),window,coordinateSystem);
    }
    private Set<String> typeCodes(StoreScope scope,Query query) {
        String selected=query.storeType();
        if(selected==null||selected.isBlank()||"__UNCLASSIFIED__".equals(selected))return Set.of();
        var items=references.storeTypes(scope.access().tenantId());
        Set<String> codes=new LinkedHashSet<>();codes.add(selected);
        // 停用项仍可查询历史门店；父级包含全部后代及指向这些项的历史别名。
        boolean changed;
        do {
            changed=false;
            for(var item:items)if(codes.contains(item.parentDictionaryItemCode())||codes.contains(item.canonicalItemCode()))
                changed|=codes.add(item.dictionaryItemCode());
        }while(changed);
        return codes;
    }
    private static void validateWindow(MapWindow window,boolean required) {
        var bounds=Arrays.asList(window.west(),window.south(),window.east(),window.north());
        long supplied=bounds.stream().filter(Objects::nonNull).count();
        if((required&&supplied!=4)||(supplied!=0&&supplied!=4))throw new RequestValidationException("地图范围需要完整的四个边界");
        if(supplied==4&&(bounds.stream().anyMatch(n->!Double.isFinite(n))
                ||window.west() < -180||window.east()>180||window.south() < -90||window.north()>90
                ||window.west()>window.east()||window.south()>window.north()))throw new RequestValidationException("地图范围无效");
        if(window.zoom()!=null&&(!Double.isFinite(window.zoom())||window.zoom()<2||window.zoom()>20))throw new RequestValidationException("地图缩放级别无效");
    }
    @org.springframework.beans.factory.annotation.Value("${crm.store-detail.read-enabled:false}")
    private boolean profileEnabled;
    @org.springframework.beans.factory.annotation.Value("${crm.store-detail.sources-enabled:false}")
    private boolean sourcesEnabled;

    public Row detail(String id,String view) {
        id(id);listView(view);
        var s=scope(action(view));
        if("TEAM".equals(view) && !s.access().permissions().contains("crm:pool:private-read"))
            throw new AuthorizationDeniedException("store-not-visible");
        var row=store.detail(s,id);
        if("MINE".equals(view) && lifecycle.refreshIfDue(s.access().tenantId(),row))
            return store.detail(s,id);
        return row;
    }
    public StoreProfile profile(String id,String view){
        if(!profileEnabled)throw new AuthorizationDeniedException("store-not-visible");
        id(id);listView(view);
        return new StoreDetailRead(store,this::scope,id,view).profile();
    }
    @org.springframework.beans.factory.annotation.Autowired
    private SourceDirectory directory;

    public StoreSources sources(String id,String view){
        if(!profileEnabled || !sourcesEnabled)throw new AuthorizationDeniedException("store-not-visible");
        id(id);listView(view);
        // 既要能打开当前视图的门店，也要有全库和来源的对应数据范围。
        var read = "ALL".equals(view)
                ? new StoreDetailRead(store,this::scope,id,view,"crm:store:source-read")
                : new StoreDetailRead(store,this::scope,id,view,"crm:store:library-read","crm:store:source-read");
        return read.read(scope -> directory == null || !directory.national(scope.access().tenantId()) && !scope.ancestry(read.areaCode()).stream()
                .anyMatch(node -> "610100".equals(node.code())) ? new StoreSources(id,"NOT_CONNECTED")
                : directory.sources(scope,id));
    }
    <T> T contactRead(String id,String view,java.util.function.Function<StoreScope,T> query){
        id(id);
        return new StoreDetailRead(store,this::scope,id,view).read(query);
    }
    <T> T evidence(String id,java.util.function.Function<StoreScope,T> query){
        id(id);
        // Select the scope before loading any evidence. A failed read or recheck is terminal.
        return StoreDetailRead.evidence(store,this::scope,id).read(query);
    }
    <T> T history(String id,String view,java.util.function.Function<StoreScope,T> query){
        id(id);listView(view);
        return new StoreDetailRead(store,this::scope,id,view,"crm:store:history-read").read(query);
    }
    public List<Ownership> ownerships(String id,String view) {
        return history(id,view,s->store.ownerships(s,id).stream().map(o->StoreDetailRead.ownership(o,view)).toList());
    }
    public void claim(String id,Claim command) {
        id(id);request(command.requestId());if(command.revision()<1)throw new RequestValidationException("记录版本无效");
        var scope=scope("crm:pool:claim");employee(scope);store.claim(scope,id,command);
    }
    public void release(String id,Release command) {
        id(id);request(command.requestId());required(command.reason(),500,"释放原因");
        var scope=scope("crm:pool:release");employee(scope);store.release(scope,id,command);
    }
    public LeadPage leads(boolean review,int page,int size,String keyword,String status) {
        if(page<1||size<1||size>100)throw new RequestValidationException("页码从1开始，每页需要1至100条");
        if(keyword!=null&&keyword.length()>100)throw new RequestValidationException("查询关键词不能超过100个字符");
        oneOf(status,Set.of("PENDING_REVIEW","APPROVED","REJECTED"));
        if(review&&status!=null&&!status.isBlank()&&!"PENDING_REVIEW".equals(status))
            throw new RequestValidationException("待我审核仅支持待审核状态");
        return store.leads(scope(review?"crm:lead:review":"crm:lead:read"),review,page,size,
                keyword==null?null:keyword.strip(),status==null||status.isBlank()?null:status);
    }
    public Context intakeContext(){
        var c = scope("crm:lead:create").context();
        return new Context(c.areaVersion(),c.scopeLabel(),c.national(),c.areas(),c.permissions(),
                c.employeeId(),c.emptyScopeReason(),c.contactMultiRole(),true,true);
    }
    private void searchArea(StoreScope scope,String code) {
        var node=scope.nodes().get(code);
        if(node==null||scope.context().areas().stream().noneMatch(a->code.equals(a.code())))throw new AuthorizationDeniedException("store-area");
    }
    public List<SearchMatch> similarStores(String name,String areaCode) {
        required(name,200,"门店名称");
        var access=scope("crm:lead:create");
        maintenanceArea(access,areaCode);
        var term=SimilarStoreName.of(name);
        if (term.original().isBlank()) return List.of();
        return store.similarStores(access,areaCode,term.sqlTerms()).stream()
                .filter(r -> areaCode.equals(r.areaCode()) && "PUBLIC".equals(r.state()) && term.rank(r.name())!=Integer.MAX_VALUE)
                .sorted(Comparator.comparingInt(r -> term.rank(r.name()))).limit(20).toList();
    }

    public IntakeResult similarMap(String name,String areaCode) {
        required(name,200,"门店名称");
        var access=scope("crm:lead:create");
        maintenanceArea(access,areaCode);
        var term=SimilarStoreName.of(name);
        if (!term.distinctive()) return new IntakeResult(List.of(),"GCJ02");
        return mapResults(access,term.keyword(),areaCode,null,null,null,false,true,term);
    }

    public List<StoreMatch> lookup(String keyword,String areaCode) {
        required(keyword,100,"门店名称");var access=scope("crm:lead:create");searchArea(access,areaCode);
        return store.lookup(access,keyword.strip(),areaCode);
    }
    public List<StoreMatch> reviewLookup(String keyword,String areaCode) {
        required(keyword,100,"门店名称");var access=scope("crm:lead:review");searchArea(access,areaCode);
        return store.lookup(access,keyword.strip(),areaCode);
    }
    public List<Poi> intakeCandidates(String keyword,String areaCode) {
        return intakeCandidates(keyword,areaCode,false);
    }
    public List<Poi> intakeCandidates(String keyword,String areaCode,boolean allowBackup) {
        required(keyword,100,"门店名称");
        if (allowBackup) {
            var result=discover(new IntakeQuery(keyword,areaCode,null,null,null,null),false,true);
            return result.items().stream().filter(c->c.poi().ticket()!=null).map(IntakeCandidate::poi).toList();
        }
        var access=scope("crm:lead:create");searchArea(access,areaCode);
        return pois.search(access.access().tenantId(),keyword.strip(),areaCode).stream()
                .filter(p->usablePoi(access,p)&&access.ancestry(p.areaCode()).stream().anyMatch(a->areaCode.equals(a.code())))
                .limit(20).toList();
    }
    public List<com.rigour.settings.api.v1.model.DictItemView> intakeTypes() {
        return references.storeTypes(scope("crm:lead:create").access().tenantId()).stream().filter(t->!Boolean.FALSE.equals(t.enabled())).toList();
    }
    public Lead lead(String recordId) {
        id(recordId);
        var access=scope("crm:lead:read");
        return withDuplicateOwner(access,store.lead(access,recordId));
    }

    private Lead withDuplicateOwner(StoreScope reader, Lead lead) {
        // Only return the current name after a fresh store-read grant check. Never store it on the proposal.
        if (!"STORE_AUTO_REVIEW".equals(lead.reviewerUserId()) || !"REJECTED".equals(lead.status())) return lead;
        String duplicate = store.duplicateStoreForSubmitter(reader,lead.id());
        if (duplicate != null) {
            for (String view : List.of("PUBLIC","MINE")) {
                String action = action(view);
                if (!reader.access().permissions().contains(action)) continue;
                try {
                    var row = store.detail(scope(action),duplicate);
                    if ("ACTIVE".equals(row.recordStatus()) && Set.of("UNKNOWN","OPEN").contains(row.businessStatus()))
                        return lead.withExistingStore(duplicate,view);
                } catch (AuthorizationDeniedException hidden) { /* Check the next permitted pool. */ }
            }
        }
        if (lead.reviewReason()==null || !lead.reviewReason().contains("其他业务员认领")) return lead;
        try {
            for (String action : List.of("crm:pool:team-read","crm:store:library-read")) {
                if (!reader.access().permissions().contains(action)) continue;
                String code=store.visibleDuplicateOwnerCode(scope(action),lead.id());
                if (code==null) continue;
                var owner=employees.owner(reader.access().tenantId(),code);
                if (owner!=null && owner.name()!=null && !owner.name().isBlank())
                    return lead.withReviewReason("该门店已经存在，当前在"+owner.name()+"的私海，其他业务员不可作业。");
            }
        } catch (RuntimeException unavailable) {
            org.slf4j.LoggerFactory.getLogger(StorePoolService.class).debug("Duplicate owner display unavailable",unavailable);
        }
        return lead;
    }
    public IntakeLocation intakeLocation(double longitude,double latitude,String system) {
        return intakeLocation(longitude,latitude,system,false);
    }
    public IntakeLocation intakeLocation(double longitude,double latitude,String system,boolean allowBackup) {
        var access=scope("crm:lead:create");
        if(!Double.isFinite(longitude)||!Double.isFinite(latitude)||Math.abs(longitude)>180||Math.abs(latitude)>90||(longitude==0 && latitude==0)||!Set.of("WGS84","GCJ02").contains(Objects.toString(system,"")))throw new RequestValidationException("位置无效");
        var point=allowBackup ? pois.discoverLocation(access.access().tenantId(),longitude,latitude,system)
                : pois.resolve(access.access().tenantId(),longitude,latitude,system);
        if(point==null||!"RESOLVED".equals(point.status())||point.amapLongitude()==null||point.amapLatitude()==null)throw new com.rigour.shared.core.exception.BusinessException(
                com.rigour.shared.core.api.ErrorCode.SERVICE_UNAVAILABLE,"地址解析暂不可用，请重试",List.of());
        maintenanceArea(access,point.adcode());return point;
    }
    public List<SearchMatch> companySearch(String term, String areaCode, int page, String view) {
        return companySearch(term,areaCode,page,view,false);
    }
    public List<SearchMatch> companySearch(String term, String areaCode, int page, String view, boolean recent) {
        if (!recent || !"PUBLIC".equals(view) || !term.isBlank()) required(term,100,"门店名称或地址");
        if (page < 1 || !Set.of("PUBLIC","INTAKE").contains(view)) throw new RequestValidationException("查询条件无效");
        var access = scope("PUBLIC".equals(view) ? "crm:pool:public-read" : "crm:lead:create");
        if (!areaCode.isBlank()) searchArea(access, areaCode);
        var names=new HashMap<String,String>();
        return (recent ? store.companySearch(access,term.strip(),areaCode,page,true) : store.companySearch(access, term.strip(), areaCode, page)).stream().map(m -> new SearchMatch(
                m.name(),m.address(),m.areaCode(),m.state(),m.storeId(),m.poiId(),
                resolveOwnership(access.access().tenantId(),m.ownership(),names),m.releasedAt(),m.creationSource(),m.location(),m.publicCard())).toList();
    }

    private PrivateOwnership resolveOwnership(String tenant,PrivateOwnership ownership,Map<String,String> names) {
        if (ownership==null || ownership.ownerCode()==null || ownership.ownerCode().isBlank()) return ownership;
        String name=names.computeIfAbsent(ownership.ownerCode(),code -> {
            try {
                var employee=employees.owner(tenant,code);
                return employee==null ? "" : Objects.toString(employee.name(),"");
            } catch (org.springframework.web.server.ResponseStatusException unavailable) {
                return "";
            }
        });
        return new PrivateOwnership(ownership.ownerCode(),name,ownership.deadlineAt(),ownership.holdReason());
    }

    public IntakeResult discover(IntakeQuery q) { return discover(q,false); }
    public IntakeResult discover(IntakeQuery q,boolean ownership) { return discover(q,ownership,false); }
    public IntakeResult discover(IntakeQuery q,boolean ownership,boolean allowBackup) {
        var access=scope("crm:lead:create");String keyword=Objects.toString(q.keyword(),"").strip();
        if(keyword.length()>200)throw new RequestValidationException("门店关键词不能超过200字");
        boolean located=q.longitude()!=null||q.latitude()!=null;
        String area=Objects.toString(q.areaCode(),"").strip();
        if (!area.isEmpty()) searchArea(access,area);
        int radius=q.radiusMeters()==null?3000:q.radiusMeters();
        double lng=0,lat=0;
        if(located) {
            if(q.longitude()==null||q.latitude()==null||!Double.isFinite(q.longitude())||!Double.isFinite(q.latitude())
                    ||Math.abs(q.longitude())>180||Math.abs(q.latitude())>90||(q.longitude()==0 && q.latitude()==0)
                    ||!Set.of("WGS84","GCJ02").contains(Objects.toString(q.coordinateSystem(),"")))
                throw new RequestValidationException("请提供有效定位与坐标系");
            if(radius<100||radius>20000)throw new RequestValidationException("搜索半径须在100至20000米内");
            lng=q.longitude();lat=q.latitude();
            if("WGS84".equals(q.coordinateSystem())) {
                var origin=nearbyOrigin(access,new NearbyModels.Query(lng,lat,"WGS84",null));lng=origin.gcjLongitude();lat=origin.gcjLatitude();
            }
        } else {
            if (area.isEmpty() || q.radiusMeters()!=null || !Objects.toString(q.coordinateSystem(),"").isBlank())
                throw new RequestValidationException("按地区搜索须选择地区，周边搜索须提供定位");
            required(keyword,200,"门店名称");
        }
        return mapResults(access,keyword,area,located ? lng : null,located ? lat : null,
                located ? radius : null,ownership,allowBackup,null);
    }

    private IntakeResult mapResults(StoreScope access,String keyword,String area,Double centerLng,Double centerLat,
                                    Integer radius,boolean ownership,boolean allowBackup,SimilarStoreName similar) {
        boolean located=centerLng!=null;
        String tenant=access.access().tenantId();
        var found=allowBackup ? pois.discover(tenant,keyword,area,centerLng,centerLat,radius)
                : located ? pois.around(tenant,keyword,centerLng,centerLat,radius) : pois.search(tenant,keyword,area);
        var search=StoreSearchTerm.of(keyword);
        var candidates=filtered(access,found,area,centerLng,centerLat,radius,allowBackup,search,similar);
        // 集成服务已处理高德报错或空列表。只有高德返回非空且全部不符合条件时才单独补查天地图。
        if (allowBackup && !keyword.isBlank() && candidates.isEmpty() && !found.isEmpty()
                && found.stream().allMatch(p -> p!=null && "AMAP".equals(p.provider()))) {
            var backup=pois.afterMiss(tenant,keyword,area,centerLng,centerLat,radius);
            candidates=filtered(access,backup,area,centerLng,centerLat,radius,true,search,similar);
        }
        var names=new HashMap<String,String>();
        var matches=store.intakeCandidates(access,candidates);
        return new IntakeResult(matches.stream().map(c -> {
            boolean direct=allowBackup && "NEW".equals(c.state());
            return new IntakeCandidate(direct ? tickets.issue(access,canonical(c.poi())) : c.poi(),
                direct ? "NEW" : !ownership && "HELD".equals(c.state()) ? "UNAVAILABLE" : c.state(),c.storeId(),
                located ? distance(centerLng,centerLat,c.poi().longitude().doubleValue(),c.poi().latitude().doubleValue()) : null,
                ownership ? resolveOwnership(access.access().tenantId(),c.ownership(),names) : null,
                c.storeId() == null ? null : c.creationSource());
        }).toList(),"GCJ02");
    }
    private static List<Poi> filtered(StoreScope access,List<Poi> found,String area,Double lng,Double lat,Integer radius,
                                      boolean direct,StoreSearchTerm search,SimilarStoreName similar) {
        var candidates=new ArrayList<Poi>();
        var seen=new HashSet<String>();
        for (Poi p:found) {
            if (!usablePoi(access,p) || p.id()==null || p.id().isBlank() || p.name()==null || p.name().isBlank()
                    || p.address()==null || p.address().isBlank()) continue;
            if (similar!=null) {
                if (!area.equals(p.areaCode()) || similar.rank(p.name())==Integer.MAX_VALUE) continue;
            } else {
                boolean match=lng==null ? search.matches(p.name(),p.address()) : search.matchesNearby(p);
                if (!match) continue;
                if (!area.isEmpty() && access.ancestry(p.areaCode()).stream().noneMatch(a->area.equals(a.code()))) continue;
            }
            // 上游周边候选可能命中相邻缓存网格，必须按本次实际中心再次检查半径。
            if (lng!=null && distance(lng,lat,p.longitude().doubleValue(),p.latitude().doubleValue())>radius) continue;
            if (direct && !eligible(access,p)) continue;
            if (seen.add(p.provider()+":"+p.id())) candidates.add(p.withoutSearchMetadata());
            if (lng==null && candidates.size()==20) break;
        }
        // 天地图视野检索按相关性返回。先过滤范围、归属权限和重复项，避免在第 20 条截掉近店。
        if (lng!=null) {
            candidates.sort(Comparator.comparingDouble(p -> distance(lng,lat,p.longitude().doubleValue(),p.latitude().doubleValue())));
            if (candidates.size()>20) candidates.subList(20,candidates.size()).clear();
        }
        if (similar!=null) candidates.sort(Comparator.comparingInt(p -> similar.rank(p.name())));
        return candidates;
    }

    static double distance(double lng,double lat,double toLng,double toLat) {
        double a=Math.sin(Math.toRadians(lat-toLat)/2),b=Math.sin(Math.toRadians(lng-toLng)/2);
        return 12742017.6*Math.asin(Math.min(1,Math.sqrt(a*a+Math.cos(Math.toRadians(lat))*Math.cos(Math.toRadians(toLat))*b*b)));
    }
    private static boolean eligible(StoreScope access,Poi poi) {
        boolean validId = "AMAP".equals(poi.provider()) ? poi.id().matches("[A-Za-z0-9]{1,64}")
                : "TIANDITU".equals(poi.provider()) && poi.id().matches("[A-Za-z0-9_-]{1,128}");
        if (!validId || poi.name().length()>200 || poi.address().length()>500) return false;
        var node=access.nodes().get(poi.areaCode());
        return node!=null && ("COUNTY".equals(node.level()) || "PREFECTURE".equals(node.level())
                && access.catalog().nodes().stream().noneMatch(n->poi.areaCode().equals(n.parentCode())));
    }
    private static Poi canonical(Poi p) {
        String phone=p.publicPhone();
        if (phone!=null && (phone.isBlank() || phone.length()>50)) phone=null;
        String type=p.typeCode();
        if (!"AMAP".equals(p.provider()) || type!=null && type.length()>128) type=null;
        return new Poi(p.id(),p.name().strip(),p.address().strip(),phone,type,p.areaCode(),
                p.longitude(),p.latitude(),p.provider());
    }

    public Admission admitMap(MapAdmission c) {
        request(c.requestId());
        var access=scope("crm:lead:create");
        var receipt=tickets.verify(access,c.ticket());
        var poi=receipt.poi();
        maintenanceArea(access,poi.areaCode());
        var command=new AmapAdmission(c.requestId(),poi.id(),poi.provider());
        var previous=store.findAdmittedByRequest(access,command);
        if (previous.isPresent()) return previous.get();
        tickets.requireFresh(receipt);
        if (!usablePoi(access,poi) || !eligible(access,poi)) throw new RequestValidationException("门店信息已变更，请重新搜索");
        return admitVerified(access,command,poi);
    }

    private Admission admitVerified(StoreScope access, AmapAdmission command, Poi poi) {
        String type=null;
        if ("AMAP".equals(poi.provider()) && poi.typeCode()!=null) {
            var codes=references.storeTypeCodes(access.access().tenantId());
            type=Arrays.stream(poi.typeCode().split("[;|]")).map(String::strip)
                    .map(code->"POI_"+code).filter(codes::contains).findFirst().orElse(null);
        }
        // 仅保存能够确切映射的分类。天地图分类不属于高德行业字典。
        return store.admitCandidate(access,command,poi,type);
    }

    public Admission admit(AmapAdmission c) {
        request(c.requestId());
        if (!"AMAP".equals(c.provider())) throw new RequestValidationException("请通过地图搜索结果加入公海");
        if(c.poiId()==null||!c.poiId().matches("[A-Za-z0-9]{1,64}"))throw new RequestValidationException("POI 编码无效");
        var access=scope("crm:lead:create");
        var replayed = store.findAdmittedByRequest(access, c);
        if (replayed.isPresent()) return replayed.get();
        // Only the provider detail is authoritative; the client submits no writable POI fields.
        var poi=pois.detail(access.access().tenantId(),c.poiId());
        if(poi==null||!c.poiId().equals(poi.id())||!usablePoi(access,poi))throw new RequestValidationException("POI 无法核验或不在新增权限地区内");
        maintenanceArea(access,poi.areaCode());required(poi.name(),200,"门店名称");required(poi.address(),500,"门店地址");
        // 老版本只上传高德 ID。服务端已按 ID 确认门店，无需追加一次可能被分页截断的关键词搜索。
        if (!"AMAP".equals(poi.provider()) || !eligible(access,poi)) throw new RequestValidationException("门店信息已变更，请重新搜索");
        return admitVerified(access,c,canonical(poi));
    }
    private StoreScope validateLead(LeadCommand c) {
        request(c.requestId());
        if (c.amapPoiId()!=null && !c.amapPoiId().matches("[A-Za-z0-9]{1,64}")) throw new RequestValidationException("高德门店编码无效");
        required(c.name(),200,"门店名称");required(c.address(),500,"门店地址");
        if(c.longitude()==null||c.latitude()==null||c.longitude().abs().doubleValue()>180||c.latitude().abs().doubleValue()>90
                ||(c.longitude().signum()==0 && c.latitude().signum()==0)
                ||!Set.of("GCJ02","WGS84").contains(Objects.toString(c.coordinateSystem(),"")))
            throw new RequestValidationException("请定位门店并选择正确的坐标系");
        if (c.locationPending() && (c.amapPoiId() != null || !"GCJ02".equals(c.coordinateSystem()))) {
            throw new RequestValidationException("待核验提报须提供有效地图坐标，不能绑定未核验的地图门店");
        }
        if(c.publicPhone()!=null&&c.publicPhone().length()>50)throw new RequestValidationException("公开电话过长");
        var access=scope("crm:lead:create");maintenanceArea(access,c.areaCode());
        if(c.storeTypeCode()==null||!references.storeTypeCodes(access.access().tenantId()).contains(c.storeTypeCode()))throw new RequestValidationException("请选择启用的门店分类");
        return access;
    }
    public StorefrontPhoto storefrontPhoto(String recordId, boolean review) {
        id(recordId);
        return store.storefrontPhoto(scope(review ? "crm:lead:review" : "crm:lead:read"), recordId);
    }
    private LeadMapCheck checkMap(StoreScope scope, LeadCommand c) {
        String tenant = scope.access().tenantId();
        var path = scope.ancestry(c.areaCode()).reversed().stream().map(n -> n.name()).toList();
        String targetName = LeadMapCheck.normalized(c.name());
        try {
            // 仅查首页，不逐页消耗高德额度；只要上游结果被截断（包括恰好满 20 条），就不能作为唯一性充分证据，必须转人工核验。
            var batch = pois.searchPage(tenant,c.name().strip(),c.areaCode(),1);
            if (batch == null || batch.items() == null)
                return new LeadMapCheck(null,"地图查重未完成，待人工核验",true);
            var items = batch.items();
            boolean truncated = batch.total() != items.size();
            boolean malformed = items.size() > 20
                    || truncated
                    || items.stream().anyMatch(p ->
                            p == null || p.id() == null || !p.id().matches("[A-Za-z0-9]{1,64}")
                                    || p.name() == null || p.name().isBlank()
                                    || (targetName.equals(LeadMapCheck.normalized(p.name()))
                                            && (p.areaCode() == null || p.areaCode().isBlank()
                                                    || p.longitude() == null || p.latitude() == null)))
                    || items.stream().map(Poi::id).distinct().count() != items.size();
            if (malformed)
                return new LeadMapCheck(null,"高德未返回完整的店名搜索结果，暂无法自动确认唯一性，转人工核验",true);
            return LeadMapCheck.evaluate(c,items,path);
        } catch (com.rigour.shared.core.exception.BusinessException unavailable) {
            if (unavailable.getErrorCode() != com.rigour.shared.core.api.ErrorCode.SERVICE_UNAVAILABLE) throw unavailable;
            return new LeadMapCheck(null,"地图查重暂不可用，已转人工审核",true);
        }
    }

    private LeadMapCheck proposalCheck(StoreScope scope,LeadCommand c,String leadId,StorefrontRecognition.Result sign) {
        // 旧版可能没有待核验标志。未选地图门店的手工资料也直接交人工审核，不按输入的店名外查。
        if (c.locationPending() || c.amapPoiId()==null)
            return new LeadMapCheck(null,"手动新增门店",true);
        // 仅兼容旧版选取高德 POI 后通过提报接口补证的单据，保留原有严格校验。
        if (sign==null || sign.decision()==null ||
                (sign.decision()!=StorefrontRecognition.Decision.MATCH && sign.decision()!=StorefrontRecognition.Decision.UNREADABLE)
                || store.mapCheckRedundant(scope,c,leadId))
            return new LeadMapCheck(null,"待人工核验",true);
        return checkMap(scope,c);
    }
    public Lead submit(LeadCommand command, byte[] image) {
        var scope = validateLead(command);
        var photo = StorefrontPhoto.fromUpload(image);
        var sign = storefronts.recognize(command.name(), photo);
        return withDuplicateOwner(scope,store.submit(scope,command,photo,sign,proposalCheck(scope,command,null,sign)));
    }
    public Lead submit(LeadCommand c) {
        var scope = validateLead(c);
        return store.submit(scope,c,null,StorefrontRecognition.Result.missingPhoto(),new LeadMapCheck(null,"缺少门头照片",true));
    }
    public Lead resubmit(String id,Resubmit c) {
        var scope = validateResubmission(id,c);
        var retained = store.storefrontPhoto(scope,id);
        var sign = retained==null ? StorefrontRecognition.Result.missingPhoto() : storefronts.recognize(c.proposal().name(),retained);
        var map = retained==null ? LeadMapCheck.missing() : proposalCheck(scope,c.proposal(),id,sign);
        return withDuplicateOwner(scope,store.resubmit(scope,id,c,null,false,sign,map));
    }
    public Lead resubmit(String id, Resubmit command, byte[] image) {
        var scope = validateResubmission(id,command);
        var photo = StorefrontPhoto.fromUpload(image);
        var sign = storefronts.recognize(command.proposal().name(),photo);
        return withDuplicateOwner(scope,store.resubmit(scope,id,command,photo,false,sign,proposalCheck(scope,command.proposal(),id,sign)));
    }
    public Lead resubmitWithoutPhoto(String id, Resubmit command) {
        var scope = validateResubmission(id,command);
        return store.resubmit(scope,id,command,null,true,StorefrontRecognition.Result.missingPhoto(),LeadMapCheck.missing());
    }
    private StoreScope validateResubmission(String id, Resubmit c) {
        id(id);if(c.revision()<1||c.proposal()==null)throw new RequestValidationException("提报版本无效");
        return validateLead(c.proposal());
    }
    public Lead requestStorefrontReview(String id, StorefrontReviewRequest command) {
        id(id);
        request(command.requestId());
        if (command.revision() < 1) throw new RequestValidationException("提报版本无效");
        return store.requestStorefrontReview(scope("crm:lead:create"), id, command);
    }
    public ReviewHistory reviewHistory(ReviewFilter filter) {
        if (filter.page()<1 || filter.size()<1 || filter.size()>100)
            throw new RequestValidationException("页码或每页数量无效");
        if (filter.from()!=null && filter.through()!=null && filter.from().isAfter(filter.through()))
            throw new RequestValidationException("结束日期早于开始日期");
        if (filter.keyword()!=null && filter.keyword().length()>100) throw new RequestValidationException("查询关键词过长");
        oneOf(filter.status(),Set.of("APPROVED","REJECTED","APPROVAL_REVOKED"));
        return store.reviewHistory(scope("crm:lead:review"),filter);
    }
    public List<Event> leadEvents(String id,boolean review) {
        id(id);return store.leadEvents(scope(review?"crm:lead:review":"crm:lead:read"),id);
    }
    private void validateCorrection(String id,Correction c) {
        id(id);request(c.requestId());required(c.reason(),500,"操作原因");
        if(c.revision()<1)throw new RequestValidationException("记录版本无效");
    }
    public void revokeReview(String id,String eventId,Correction c) {
        validateCorrection(id,c);id(eventId);
        var reviewer=scope("crm:lead:review");
        if (!reviewer.access().permissions().contains("crm:lead:revoke")) throw new AuthorizationDeniedException("crm:lead:revoke");
        store.revokeReview(reviewer,id,eventId,c);
    }
    private StoreScope archiveScope() {
        var access=scope("crm:store:manage");
        if(!access.access().permissions().contains("crm:store:archive"))throw new AuthorizationDeniedException("crm:store:archive");
        return access;
    }
    public StoreImpact storeImpact(String id) {
        id(id);return store.storeImpact(archiveScope(),id);
    }
    public void archive(String id,boolean restore,Correction c) {
        validateCorrection(id,c);store.archive(archiveScope(),id,restore,c);
    }
    public Lead review(String id,Review c) {
        id(id);request(c.requestId());required(c.reason(),1000,"审核说明");
        if(c.existingStoreId()!=null)id(c.existingStoreId());
        return store.review(scope("crm:lead:review"),id,c);
    }
    public void businessStatus(String id,BusinessStatusChange c) {
        id(id);request(c.requestId());
        if(c.revision()<1)throw new RequestValidationException("记录版本无效");
        var access=scope(c.management()?"crm:store:manage":"crm:store:status-write");
        validateBusinessStatus(access,c.status(),c.reason());
        store.businessStatus(access,id,c);
    }
    private void validateBusinessStatus(StoreScope scope,String status,String reason) {
        required(reason,500,"经营状态核实依据");
        if(!Set.of("UNKNOWN","OPEN","TEMP_CLOSED","CLOSED").contains(Objects.toString(status,"")))throw new RequestValidationException("经营状态无效");
        if(!references.businessStatusCodes(scope.access().tenantId()).contains(status))throw new RequestValidationException("请选择字典中启用的经营状态");
    }
    public Coverage coverage(Query q) {validate(q);var scope=scope("crm:coverage:read");return store.coverage(scope,q,typeCodes(scope,q));}
    private static void listView(String view){if(view==null || !Set.of("PUBLIC","MINE","TEAM","COOPERATED","ALL").contains(view))throw new RequestValidationException("门店列表视图无效");}
    private static void employee(StoreScope s) {if(s.access().employeeId()==null)throw new RequestValidationException("当前账号未关联有效员工，不能进行销售作业");}
    private static void id(String s) {if(s==null||!s.matches("[1-9][0-9]{0,18}"))throw new RequestValidationException("门店或记录ID无效");}
    private static void request(String s) {if(s==null||!s.matches("[A-Za-z0-9_-]{16,64}"))throw new RequestValidationException("请求标识无效");}
    private static void required(String s,int max,String label) {if(s==null||s.isBlank()||s.length()>max)throw new RequestValidationException(label+"不能为空且长度不能超过"+max);}
    public static void validate(Query q) {
        action(q.view());if(q.size()<1||q.size()>100)throw new RequestValidationException("每页需要1至100条");
        if(q.keyword()!=null&&q.keyword().length()>100)throw new RequestValidationException("查询关键词过长");
        if(q.storeType()!=null&&!q.storeType().isBlank()&&!"__UNCLASSIFIED__".equals(q.storeType())&&!q.storeType().matches("[A-Z][A-Z0-9_]{0,31}"))throw new RequestValidationException("门店类型编码无效");
        for(String code:Arrays.asList(q.province(),q.city(),q.county()))if(code!=null&&!code.isBlank()&&!code.matches("[0-9]{6}"))throw new RequestValidationException("行政编码无效");
        if(q.cursor()!=null&&!q.cursor().isBlank())id(q.cursor());
        if(q.sortBy()!=null || q.sortDirection()!=null) {
            if(!Set.of("ALL","COOPERATED").contains(q.view()) || q.sortBy()==null || q.sortDirection()==null
                    || !Set.of("name","province","city","county","ownerName","createdAt","updatedAt").contains(q.sortBy())
                    || !Set.of("asc","desc").contains(q.sortDirection()))
                throw new RequestValidationException("门店名录排序参数无效");
        }
        oneOf(q.region(),Set.of("NORTH","NORTHEAST","EAST","CENTRAL","SOUTH","SOUTHWEST","NORTHWEST"));
        oneOf(q.cooperation(),Set.of("NEVER","COOPERATED"));oneOf(q.tier(),Set.of("A","B","C","UNRATED"));
        oneOf(q.activity(),Set.of("UNKNOWN","NEVER_ORDERED","ACTIVE","DORMANT"));oneOf(q.potential(),Set.of("UNKNOWN","HIGH","MEDIUM","LOW"));
        oneOf(q.pool(),Set.of("PUBLIC","PRIVATE"));
        oneOf(q.businessStatus(),Set.of("UNKNOWN","OPEN","TEMP_CLOSED","CLOSED"));
        oneOf(q.recordStatus(),Set.of("ACTIVE","SUSPENDED","CLOSED","MERGED","DELETED"));
        if(q.recordStatus()!=null&&!q.recordStatus().isBlank()&&!"ALL".equals(q.view()))
            throw new RequestValidationException("档案状态筛选仅供商家库管理使用");
        oneOf(q.phase(),Set.of("FIRST_VISIT","FOLLOW_UP","COOPERATING"));
        oneOf(q.followup(),Set.of("VISITED_NO_ORDER"));
        oneOf(q.protection(),Set.of("DUE_SOON","OVERDUE","HELD"));
    }
    private static void oneOf(String value,Set<String> allowed) {if(value!=null&&!value.isBlank()&&!allowed.contains(value))throw new RequestValidationException("筛选编码无效");}

    public void handover(String id, Release command) {
        id(id); request(command.requestId()); required(command.reason(),500,"交接原因");
        var scope=scope("crm:pool:team-read");
        if (!scope.access().permissions().contains("crm:store:manage")) throw new AuthorizationDeniedException("crm:store:manage");
        store.release(scope,id,command);
    }
    public void alias(String id, Release command) {
        id(id); request(command.requestId()); required(command.reason(),100,"门店别名");
        store.alias(scope("crm:store:manage"),id,command);
    }

    public void offer(String id,Transfer command) {
        id(id);request(command.requestId());
        var from=scope("crm:pool:release");employee(from);
        if(command.targetCode()!=null) {
            required(command.targetCode(),50,"接收人工号");
            var to=employees.owner(from.access().tenantId(),command.targetCode());
            if(!to.usable() || to.code().equals(from.access().employeeCode()))
                throw new RequestValidationException("请选择其他在职销售");
        }
        store.offer(from,id,command);
    }
    public List<Offer> offers() {
        var target=scope("crm:pool:claim");employee(target);
        return store.offers(target);
    }
    public void accept(String id,Claim command) {
        id(id);request(command.requestId());
        var target=scope("crm:pool:claim");employee(target);
        if(!employees.owner(target.access().tenantId(),target.access().employeeCode()).usable())
            throw new RequestValidationException("请确认本人在职状态");
        store.accept(target,id,command);
    }
}
