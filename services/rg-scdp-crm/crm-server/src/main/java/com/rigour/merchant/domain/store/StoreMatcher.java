package com.rigour.merchant.domain.store;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** One immutable CRM snapshot. Never promote a weak signal via its own spelling variants. */
public final class StoreMatcher {
    public record Place(long id,long revision,String city,String district,String name,String address,
                        String status,Long mergedInto,boolean frozen,Double lon,Double lat){
        @Override public String toString(){return "[place]";}
    }
    public record Input(String city,String district,String name,String address,Set<String> phones,
                        Double lon,Double lat,long transaction,boolean regionConflict){
        @Override public String toString(){return "[input]";}
    }
    /** For the authoritative source link reader only. Never accept mappings in the submission body. */
    public record Link(long store,long from,long until,boolean verified,boolean branchProven){}
    public record Hit(long store,long revision,List<String> evidence,Integer meters,int classes){}
    public record Decision(String state,String reason,List<Hit> hits){}
    private static final Pattern INDUSTRY=Pattern.compile("(?:有限责任公司|有限公司|俱乐部|会所|中心|球房|(?:台球|桌球|撞球)(?:运动|休闲|娱乐|棋牌)?[厅室馆城吧]?|体育|中式|自助|无人|24小时|棋牌|娱乐|运动)+$");
    private static final Pattern BRANCH=Pattern.compile("[（(【]([^()（）【】]{1,32})[)）】]$|(?:分店|旗舰店|[一二三四五六七八九0-9]店|路店|街店)$");
    private static final Pattern ROAD=Pattern.compile("([^省市区县镇乡]{2,16}?(?:大道|大街|路|街|巷|弄)(?:[东西南北中]段)?[0-9]{1,5}(?:之[0-9]+)?号)");
    private static final Pattern SPACE=Pattern.compile("[\\p{P}\\p{Z}\\s]+");
    private static final Set<String> GENERIC=Set.of("台球","桌球","自助","中式","智慧","智能","体育","娱乐","棋牌","连锁","国际","旗舰店","台球厅","俱乐部","球房","运动","休闲");
    private final String city,cityName;
    private final Map<Long,Place> places=new HashMap<>();
    private final Map<String,List<Long>> terms=new HashMap<>();

    public StoreMatcher(String city,String cityName){this.city=city;this.cityName=norm(cityName);}
    public static String norm(String s){
        return SPACE.matcher(Normalizer.normalize(Objects.toString(s,""),Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)).replaceAll("");
    }
    private static String road(String address){
        var m=ROAD.matcher(norm(address));
        return m.find()?m.group(1):"";
    }
    private static boolean branch(String name){return BRANCH.matcher(Objects.toString(name,"").strip()).find();}
    private String alias(String name){
        String value=norm(name);
        String prefix=cityName.endsWith("市")?cityName.substring(0,cityName.length()-1):cityName;
        if(value.startsWith(cityName))value=value.substring(cityName.length());
        else if(value.startsWith(prefix) && value.length()>=prefix.length()+3)value=value.substring(prefix.length());
        var m=BRANCH.matcher(Objects.toString(name,"").strip());
        String part=m.find() && m.group(1)!=null?norm(m.group(1)):"";
        if(!part.isEmpty() && value.endsWith(part))value=value.substring(0,value.length()-part.length());
        String stem=INDUSTRY.matcher(value).replaceFirst("");
        if(stem.length()<2 || GENERIC.contains(stem) || stem.chars().allMatch(Character::isDigit))return "";
        return part.isEmpty()?stem:stem+"#"+part;
    }
    private String brand(String name){
        if(!branch(name))return alias(name);
        return alias(BRANCH.matcher(name.strip()).replaceFirst(""));
    }
    private void add(String kind,String value,long id){
        if(!value.isBlank())terms.computeIfAbsent(kind+value,k->new ArrayList<>()).add(id);
    }
    public void index(Place p,Collection<String> aliases,Collection<String> verified){
        places.put(p.id(),p);
        add("NAME",norm(p.name()),p.id());
        for(String phone:verified)add("PHONE",phone,p.id());
        if(!city.equals(p.city()))return;
        add("ALIAS",alias(p.name()),p.id());
        if(branch(p.name()))add("BRAND",brand(p.name()),p.id());
        for(String other:aliases){
            add("EXPLICIT",norm(other),p.id());
            add("ALIAS",alias(other),p.id());
        }
        add("ADDRESS",norm(p.address()),p.id());
        add("ROAD",road(p.address()),p.id());
    }
    private void find(Map<Long,Set<String>> found,String kind,String value){
        if(!value.isEmpty())for(long id:terms.getOrDefault(kind+value,List.of()))
            found.computeIfAbsent(id,k->new TreeSet<>()).add(kind);
    }
    private static boolean any(Set<String> s,String... keys){
        for(var key:keys)if(s.contains(key))return true;
        return false;
    }
    private static Integer meters(Place p,Input in){
        if(p.lon()==null || p.lat()==null || in.lon()==null || in.lat()==null)return null;
        double dx=Math.toRadians(p.lon()-in.lon())*Math.cos(Math.toRadians((p.lat()+in.lat())/2));
        return (int)Math.round(6371000*Math.hypot(dx,Math.toRadians(p.lat()-in.lat())));
    }
    private static final Comparator<Hit> RANK=Comparator.comparingInt(Hit::classes).reversed()
            .thenComparing(h->!h.evidence().contains("NAME"))
            .thenComparing(h->!h.evidence().contains("ADDRESS"))
            .thenComparing(Hit::meters,Comparator.nullsLast(Integer::compare));
    private static Decision review(String why,List<Hit> hits){return new Decision("REVIEW",why,hits);}

    public Decision decide(Input in,List<Link> links){
        if(!city.equals(in.city()))throw new IllegalArgumentException("城市版本不符");
        var valid=links.stream().filter(l->l.verified() && l.from()<=in.transaction() && in.transaction()<l.until()).toList();
        // Once the exact source and branch were checked, a second shop sharing only a name is not a new match.
        if(valid.size()==1 && valid.getFirst().branchProven() && !in.regionConflict()){
            var verified=places.get(valid.getFirst().store());
            if(verified!=null && !verified.frozen() && "ACTIVE".equals(verified.status()) && city.equals(verified.city())
                    && (in.district()==null || in.district().equals(verified.district())))
                return new Decision("REUSE","VERIFIED_LINK",List.of(new Hit(verified.id(),verified.revision(),
                        List.of("LINK"),null,0)));
        }
        String name=norm(in.name()),variant=alias(in.name());
        Map<Long,Set<String>> found=new HashMap<>();
        find(found,"NAME",name);
        find(found,"ALIAS",variant);
        // A bare brand can recall branches for review, never establish branch identity.
        if(!branch(in.name()))find(found,"BRAND",variant);
        else find(found,"ALIAS",brand(in.name()));
        find(found,"EXPLICIT",name);
        find(found,"ADDRESS",norm(in.address()));
        find(found,"ROAD",road(in.address()));
        boolean shared=false;
        for(String phone:in.phones()){
            find(found,"PHONE",phone);
            shared|=terms.getOrDefault("PHONE"+phone,List.of()).stream().distinct().limit(2).count()>1;
        }
        for(var link:valid)found.computeIfAbsent(link.store(),k->new TreeSet<>()).add("LINK");
        if(found.isEmpty() && in.regionConflict())return review("SOURCE_REGION",List.of());
        if(found.isEmpty())return new Decision("UNMATCHED","NO_HIT",List.of());
        // Follow redirects before ranking, preserving every original store for permission checks.
        Map<Long,Set<String>> resolved=new HashMap<>();
        Set<Long> originals=new HashSet<>();
        boolean broken=false,cycle=false,redirected=false;
        for(var entry:found.entrySet()){
            Place p=places.get(entry.getKey());
            var seen=new HashSet<Long>();
            while(p!=null && "MERGED".equals(p.status())){
                redirected=true;
                if(!seen.add(p.id())){cycle=true;p=null;break;}
                originals.add(p.id());
                p=places.get(p.mergedInto());
            }
            if(p==null){broken=true;continue;}
            resolved.computeIfAbsent(p.id(),k->new TreeSet<>()).addAll(entry.getValue());
        }
        List<Hit> hits=new ArrayList<>();
        boolean foreignName=false,localName=false,blocked=false,branchGap=false,districtConflict=false;
        int phoneCount=0;
        for(var entry:resolved.entrySet()){
            Place p=places.get(entry.getKey());
            var e=entry.getValue();
            boolean same=city.equals(p.city());
            if(e.contains("NAME")){localName|=same;foreignName|=!same;}
            if(e.contains("PHONE"))phoneCount++;
            if(!same)e.add("OTHER_CITY");
            if(in.district()!=null && p.district()!=null){
                if(in.district().equals(p.district()))e.add("DISTRICT");
                else if(same)districtConflict=true;
            }
            if(p.frozen() || !"ACTIVE".equals(p.status())){e.add("FROZEN");blocked=true;}
            if(branch(p.name())!=branch(in.name()) || (branch(p.name()) || branch(in.name())) && !norm(p.name()).equals(name)
                    && (variant.isEmpty() || !variant.equals(alias(p.name()))))branchGap=true;
            int classes=(any(e,"NAME","ALIAS","EXPLICIT")?1:0)+(any(e,"ADDRESS","ROAD")?1:0)+(e.contains("PHONE")?1:0);
            hits.add(new Hit(p.id(),p.revision(),List.copyOf(e),meters(p,in),classes));
        }
        hits.sort(RANK.thenComparingLong(Hit::store));
        var local=hits.stream().filter(h->!h.evidence().contains("OTHER_CITY")).toList();
        for(long id:originals.stream().sorted().toList())
            hits.add(new Hit(id,places.get(id).revision(),List.of("MERGED_FROM"),null,0));
        if(cycle || broken)return review(cycle?"MERGE_CYCLE":"BROKEN_LINK",hits);
        if(in.regionConflict())return review("SOURCE_REGION",hits);
        if(valid.size()>1)return review("LINK_OVERLAP",hits);
        if(blocked)return review("FROZEN",hits);
        if(shared || phoneCount>1)return review("SHARED_PHONE",hits);
        if(foreignName && localName)return review("MULTI_CITY",hits);
        if(foreignName && !localName && !local.isEmpty())return review("FOREIGN_EXACT",hits);
        if(local.isEmpty() || hits.stream().anyMatch(h->h.evidence().contains("OTHER_CITY") && h.evidence().contains("PHONE")))
            return review("OTHER_CITY",hits);
        if(districtConflict)return review("DISTRICT_CONFLICT",hits);
        if(local.size()>1 && local.stream().anyMatch(h->branch(places.get(h.store()).name())))return review("MULTI_BRANCH",hits);
        if(branchGap || valid.size()==1 && !valid.getFirst().branchProven())return review("BRANCH_UNPROVEN",hits);
        if(local.size()>1){
            if(RANK.compare(local.get(0),local.get(1))==0)return review("TIE",hits);
            return review("MULTIPLE_STORES",hits);
        }
        var best=local.getFirst();
        if(!valid.isEmpty()){
            if(!best.evidence().contains("LINK") || resolved.size()!=1)return review("LINK_CONFLICT",hits);
            return new Decision("REUSE","VERIFIED_LINK",hits);
        }
        if(redirected)return review("MERGED",hits);
        if(best.classes()==1){
            var e=best.evidence();
            if(e.contains("PHONE"))return review("PHONE_ONLY",hits);
            if(e.contains("ROAD") && !e.contains("ADDRESS"))return review("ROAD_ONLY",hits);
            if(!e.contains("NAME") && !e.contains("ADDRESS") && (variant.length()<=2 || name.length()<=2))
                return review("SHORT_ALIAS",hits);
            if(e.contains("NAME") && (GENERIC.contains(name) || variant.isEmpty()))return review("GENERIC_NAME",hits);
        }
        return new Decision("RECOMMEND",best.classes()>1?"MULTIPLE_SIGNALS":"ONE_SIGNAL",hits);
    }
}
