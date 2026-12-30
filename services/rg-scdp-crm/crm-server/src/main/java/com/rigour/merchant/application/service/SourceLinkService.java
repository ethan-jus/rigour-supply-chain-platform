package com.rigour.merchant.application.service;

import static com.rigour.merchant.api.v1.model.SourceLink.*;
import static com.rigour.merchant.api.v1.model.StoreMatch.READ;
import com.rigour.merchant.application.port.out.SourceLinkStore;
import com.rigour.merchant.api.v1.model.StoreMatch.Ref;
import java.util.stream.Collectors;
import com.rigour.shared.context.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class SourceLinkService {
    private final StorePoolService pools;
    private final SourceLinkStore links;
    private final SourceDirectory directory;

    private static final List<String> WRITE = List.of(READ, LIBRARY, SOURCE_READ, MANAGE, CORRECT);
    private final StoreMatchService matches;

    public SourceLinkService(StorePoolService pools, SourceLinkStore links, SourceDirectory directory,
                             StoreMatchService matches) {
        this.matches = matches;
        this.pools = pools;
        this.links = links;
        this.directory = directory;
    }

    private static void require(boolean valid) {
        if (!valid) throw new RequestValidationException("请核对来源、版本、候选门店及操作原因");
    }

    private List<StoreScope> scopes(List<String> actions) {
        var caller = AuthorizationContext.requireCurrent();
        if (!"TENANT".equals(caller.principalScope()) || caller.userId() == null || caller.tenantId() == null
                || !directory.enabled(caller.tenantId().toString(), "read")
                || !actions.stream().allMatch(AuthorizationContext::hasPermission))
            throw new AuthorizationDeniedException(SOURCE_READ);
        var result = PersonLinkService.readScopes(pools, actions);
        StoreMatchService.requireCity(result, CITY);
        return result;
    }

    private boolean writable(String tenant) {
        return directory.enabled(tenant, "approve") && AuthorizationContext.hasPermission(MANAGE)
                && AuthorizationContext.hasPermission(CORRECT);
    }

    private List<StoreScope> lookupScopes() {
        var caller = AuthorizationContext.requireCurrent();
        if (caller.tenantId() == null || !directory.national(caller.tenantId().toString()))
            return scopes(List.of(LIBRARY, SOURCE_READ));
        if (!"TENANT".equals(caller.principalScope()) || caller.userId() == null
                || !AuthorizationContext.hasPermission(LIBRARY) || !AuthorizationContext.hasPermission(SOURCE_READ))
            throw new AuthorizationDeniedException(SOURCE_READ);
        return PersonLinkService.readScopes(pools,List.of(LIBRARY,SOURCE_READ));
    }

    public record Capabilities(boolean enabled, boolean generate, boolean linked) {
        public Capabilities(boolean enabled, boolean generate) { this(enabled,generate,enabled); }
    }
    private boolean generator(List<StoreScope> access) {
        return directory.enabled(access.getFirst().access().tenantId(), "generate")
                && AuthorizationContext.hasPermission(LEDGER) && access.stream().allMatch(StoreScope::unrestricted);
    }

    public Capabilities capabilities() {
        try {
            var access = lookupScopes();
            if (directory.national(access.getFirst().access().tenantId())) {
                try { access = scopes(List.of(LIBRARY, SOURCE_READ)); }
                catch (AuthorizationDeniedException disabled) { return new Capabilities(false,false,true); }
            }
            if (generator(access) && WRITE.stream().allMatch(AuthorizationContext::hasPermission)) {
                try { return new Capabilities(true, generator(scopes(WRITE))); }
                catch (AuthorizationDeniedException denied) { return new Capabilities(true,false); }
            }
            return new Capabilities(true,false);
        } catch (AuthorizationDeniedException disabled) {
            return new Capabilities(false,false);
        }
    }

    public int generate() {
        var access = scopes(WRITE);
        if (!generator(access)) throw new AuthorizationDeniedException(CORRECT);
        var scope = access.getFirst();
        String tenant = scope.access().tenantId();
        var bindings = links.bindings(tenant);
        require(!bindings.isEmpty() && bindings.size() <= 5000);
        var history = directory.history(tenant).stream().collect(Collectors.groupingBy(History::customerId));
        var counts = bindings.stream().collect(Collectors.groupingBy(SourceLinkStore.Binding::customerId, Collectors.counting()));
        var districts = new HashMap<String,String>();
        scope.nodes().values().stream().filter(n -> CITY.equals(n.parentCode()) && "COUNTY".equals(n.level()))
                .forEach(n -> districts.put("陕西省-西安市-" + n.name(), n.code()));
        long now = System.currentTimeMillis();
        var refs = new ArrayList<Ref>();
        for (var source : bindings) {
            // Never attribute a shared account's history to each of its source numbers.
            var rows = counts.get(source.customerId()) == 1 ? history.getOrDefault(source.customerId(),List.of())
                    : List.<History>of();
            long from = Math.min(now, rows.stream().mapToLong(History::transactionMs).min().orElse(now));
            refs.add(new Ref(source.id(),source.revision(),source.hash(),districts.get(source.location()),
                    from,253402300799999L,now,rows.size(),null,null));
        }
        return matches.generateXian(refs,scope.catalog().version());
    }

    public Directory directory() {
        return links.directory(scopes(List.of(READ, LIBRARY, SOURCE_READ)));
    }

    public Map<String,Preview> previews(List<UUID> ids) {
        require(ids != null && !ids.isEmpty() && ids.size() <= 100 && ids.stream().noneMatch(Objects::isNull));
        var access = scopes(List.of(READ, LIBRARY, SOURCE_READ));
        Set<String> selected = new LinkedHashSet<>();
        ids.forEach(id -> selected.add(id.toString()));
        var result = links.previews(access, selected, false);
        if (result.isEmpty() || !writable(access.getFirst().access().tenantId())) return result;
        try {
            var editable = links.previews(scopes(WRITE),result.keySet(),true);
            var merged = new HashMap<>(result);
            merged.putAll(editable);
            return merged;
        } catch (AuthorizationDeniedException denied) { return result; }
    }

    private static boolean validId(String id) {
        return id != null && id.matches("[1-9][0-9]{0,18}")
                && (id.length() < 19 || id.compareTo(Long.toString(Long.MAX_VALUE)) <= 0);
    }

    public void decide(Decision command, boolean revoke) {
        require(command != null && command.sourceId() != null && command.version() != null
                && command.version().matches("[0-9a-f]{64}") && command.revision() >= 0
                && validId(command.storeId())
                && (command.linkId() != null) == revoke
                && command.reason() != null && !command.reason().isBlank() && command.reason().length() <= 240);
        var access = scopes(WRITE);
        var tenant = access.getFirst().access().tenantId();
        if (!writable(tenant)) throw new AuthorizationDeniedException(CORRECT);
        links.decide(access, command, revoke ? List.of() : directory.history(tenant));
    }

    public List<Target> lookup(String code, String sourceCode, List<String> customers) {
        require((code == null ? 0 : 1) + (sourceCode == null ? 0 : 1) + (customers == null ? 0 : 1) == 1);
        require(code == null || !code.isBlank() && code.length() <= 50);
        require(sourceCode == null || !sourceCode.isBlank() && sourceCode.length() <= 191);
        require(customers == null || !customers.isEmpty() && customers.size() <= 200
                && customers.stream().allMatch(SourceLinkService::validId));
        if (customers != null) AuthorizationContext.requirePermission("crm:customer:read");
        var access = lookupScopes();
        var tenant = access.getFirst().access().tenantId();
        return links.lookup(access, code, sourceCode, customers == null ? Set.of() : Set.copyOf(customers),
                code == null ? List.of() : directory.linkedHistory(tenant, null, code));
    }
}
