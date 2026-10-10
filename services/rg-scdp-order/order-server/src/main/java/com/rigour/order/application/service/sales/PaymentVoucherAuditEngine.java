package com.rigour.order.application.service.sales;

import com.rigour.order.api.v1.model.PaymentVoucherAuditModels.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import tools.jackson.databind.json.JsonMapper;

/** 每个交易只计一次付款上限；只对有依据的分配求和，不按整笔回款套用到多个交易。 */
public final class PaymentVoucherAuditEngine {
    private static final BigDecimal ZERO=BigDecimal.ZERO;
    private static final BigDecimal AMOUNT_TOLERANCE=new BigDecimal("5.00");
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private record FingerprintEvidence(String key,BigDecimal amount,String transactionNo,String note) {}
    private record FingerprintPayment(String id,String paymentNo,String orderId,String orderNo,String customer,String salesperson,
        BigDecimal amount,Instant time,String status,boolean excluded,String primaryTransaction,List<String> attachmentKeys,List<FingerprintEvidence> evidence) {}
    private PaymentVoucherAuditEngine() {}
    private static String number(String x) { return x==null?"":x.trim().toUpperCase(Locale.ROOT); }
    private static String image(String key) {
        // 此导入目录的文件名已验证由原图内容SHA256生成，其他附件仅按相同对象识别。
        if (key.contains("/voucher-audit-20261009/")) {
            String file=key.substring(key.lastIndexOf('/')+1);
            if(file.matches("[a-f0-9]{64}\\.[a-zA-Z]+")) return "sha256:"+file.substring(0,64);
        }
        return "object:"+key;
    }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static List<Evidence> evidence(Payment p) {
        var items=new LinkedHashMap<String,Evidence>();
        for(var e:p.evidence()) items.put(image(e.key()),e);
        for(var key:p.attachmentKeys()) items.putIfAbsent(image(key),new Evidence(key,null,null,"尚未识别"));
        return new ArrayList<>(items.values());
    }
    private static Set<String> numbers(Payment p) {
        var values=evidence(p).stream().map(e->number(e.transactionNo())).filter(s->!s.isEmpty()).collect(Collectors.toCollection(TreeSet::new));
        if(!number(p.primaryTransaction()).isEmpty()) values.add(number(p.primaryTransaction()));
        return values;
    }
    private static BigDecimal allocated(Payment p,String transaction) {
        var ev=evidence(p); var numbers=numbers(p);
        if(numbers.size()==1 && (ev.isEmpty() || ev.stream().allMatch(e->number(e.transactionNo()).equals(transaction)))) return p.amount();
        // 多图必须能逐笔解释整笔回款；相同交易号的重复截图不能重复累加。
        var parts=new LinkedHashMap<String,BigDecimal>();
        for(var e:ev) {
            if(e.amount()==null || e.amount().signum()<=0) return null;
            String key=number(e.transactionNo()).isEmpty()?image(e.key()):"txn:"+number(e.transactionNo());
            BigDecimal old=parts.putIfAbsent(key,e.amount());
            if(old!=null && old.compareTo(e.amount())!=0) return null;
        }
        if(parts.values().stream().reduce(ZERO,BigDecimal::add).compareTo(p.amount())!=0) return null;
        return parts.get("txn:"+transaction);
    }
    public static Scan scan(List<Payment> payments,Map<String,List<Review>> history) {
        var tx=new TreeMap<String,List<Payment>>(); var images=new TreeMap<String,List<Payment>>();
        for(var p:payments) {
            for(var n:numbers(p)) tx.computeIfAbsent(n,k->new ArrayList<>()).add(p);
            for(var e:evidence(p)) images.computeIfAbsent(image(e.key()),k->new ArrayList<>()).add(p);
        }
        var groups=new ArrayList<AuditGroup>();
        for(var entry:tx.entrySet()) groups.add(group("TRANSACTION",entry.getKey(),entry.getValue(),history));
        for(var entry:images.entrySet()) {
            var active=entry.getValue().stream().filter(p->!p.excluded()).toList();
            var ns=active.stream().flatMap(p->numbers(p).stream()).collect(Collectors.toSet());
            // 同图同号已由交易分组处理；不同号/无号复用额外列出图片线索。
            if(active.size()>1 && (ns.size()!=1 || active.stream().anyMatch(p->numbers(p).isEmpty())))
                groups.add(group("IMAGE",entry.getKey(),entry.getValue(),history));
        }
        for(var p:payments) if(!p.excluded() && numbers(p).isEmpty()) {
            groups.add(group("PAYMENT",p.id(),List.of(p),history));
        }
        groups.removeIf(g->g.payments().stream().allMatch(Payment::excluded));
        // 已核实的合并付款也覆盖同一回款的“缺单号”提示；不覆盖其他交易或同图冲突线索。
        var reviewedPayments=new HashMap<String,AuditGroup>();
        for(var g:groups) if("REVIEWED_NORMAL".equals(g.result()))
            for(var p:g.payments()) if(!p.excluded()) reviewedPayments.putIfAbsent(p.id(),g);
        groups.replaceAll(g->{
            if(!"PAYMENT".equals(g.kind()) || !Set.of("MISSING_EVIDENCE","PENDING_RECOGNITION","MISSING_TRANSACTION").contains(g.result()) || !g.reviews().isEmpty()) return g;
            var reviewed=reviewedPayments.get(g.payments().getFirst().id());
            if(reviewed==null) return g;
            return new AuditGroup(g.key(),g.kind(),g.transactionNo(),g.imageKey(),"REVIEWED_NORMAL",
                List.of("该回款已在关联合并付款核查中确认正常："+reviewed.reviews().getFirst().note()),g.voucherAmount(),g.allocatedAmount(),g.excessAmount(),g.unresolvedPayments(),g.payments(),g.fingerprint(),reviewed.reviews(),false);
        });
        List<String> priority=List.of("CONFIRMED_DUPLICATE","EXCESS","AMOUNT_MISMATCH","CONFLICT","REVIEW_REQUIRED","IMAGE_REUSE","PENDING_ALLOCATION","PENDING_RECOGNITION","MISSING_TRANSACTION","MISSING_EVIDENCE","UNALLOCATED","BALANCED","TOLERATED","REVIEWED_NORMAL");
        groups.sort(Comparator.comparingInt((AuditGroup g)->priority.indexOf(g.result())).thenComparing(AuditGroup::key));
        var counts=new LinkedHashMap<String,Long>();
        for(var status:priority) counts.put(status,groups.stream().filter(g->status.equals(g.result())).count());
        return new Scan(Instant.now(),payments.size(),(int)payments.stream().filter(p->!p.attachmentKeys().isEmpty()).count(),counts,groups);
    }
    private static AuditGroup group(String kind,String value,List<Payment> source,Map<String,List<Review>> history) {
        var unique=new TreeMap<String,Payment>(); source.forEach(p->unique.put(p.id(),p));
        var rows=new ArrayList<>(unique.values()); var amounts=new TreeSet<BigDecimal>();
        var reasons=new ArrayList<String>(); BigDecimal total=ZERO; int unresolved=0;
        String firstImage=null;
        for(var p:rows) {
            if(p.excluded()) continue;
            var matched=evidence(p).stream().filter(e->kind.equals("TRANSACTION")?number(e.transactionNo()).equals(value):kind.equals("IMAGE")&&image(e.key()).equals(value)).toList();
            for(var e:matched) { if(firstImage==null) firstImage=e.key(); if(e.amount()!=null&&e.amount().signum()>0)amounts.add(e.amount()); }
            BigDecimal part=kind.equals("TRANSACTION")?allocated(p,value):kind.equals("IMAGE")&&evidence(p).size()==1?p.amount():null;
            if(part==null || part.signum()<=0) unresolved++; else total=total.add(part);
        }
        BigDecimal amount=amounts.size()==1?amounts.first():null;
        BigDecimal excess=amount==null?null:total.subtract(amount).max(ZERO);
        String result;
        if(amounts.size()>1) {result="CONFLICT";reasons.add("同一交易或图片登记了不同的凭证金额，请核对原图和识别结果");}
        else if(excess!=null&&excess.compareTo(AMOUNT_TOLERANCE)>0) {result=rows.stream().filter(p->!p.excluded()).count()>1?"EXCESS":"AMOUNT_MISMATCH";reasons.add("已明确归属到该付款的有效回款合计超出凭证金额；差额也可能来自优惠、抹零或识别偏差，需核对原图");}
        else if(kind.equals("IMAGE")) {result="IMAGE_REUSE";reasons.add("相同原图或附件被多条回款使用，交易单号缺失或不一致");}
        else if(unresolved>0&&rows.stream().anyMatch(p->!p.excluded()&&evidence(p).stream().anyMatch(e->e.amount()==null))) {result="PENDING_RECOGNITION";reasons.add("已有付款凭证尚未完整识别，暂无法核对回款分配");}
        else if(unresolved>0) {result="PENDING_ALLOCATION";reasons.add("多张凭证或多个交易号尚无法完整解释回款分配，不作金额相符判定");}
        else if(amount==null) {result=rows.stream().anyMatch(p->!p.excluded()&&!evidence(p).isEmpty())?"PENDING_RECOGNITION":"MISSING_EVIDENCE";reasons.add(result.equals("PENDING_RECOGNITION")?"已有付款凭证，金额尚未完整识别，需核对原图":"尚未上传付款凭证，无法核对付款金额");}
        else if(amount.subtract(total).compareTo(AMOUNT_TOLERANCE)>0) {result="UNALLOCATED";reasons.add("凭证金额大于当前权限范围内已关联回款，可能存在未分配或其他范围的订单");}
        else if(total.compareTo(amount)!=0) {result="TOLERATED";reasons.add("回款与凭证金额差额不超过5元，按规则忽略；原始金额保持不变");}
        else {result="BALANCED";reasons.add("当前权限范围内回款与凭证金额相符");}
        if(kind.equals("PAYMENT")) {
            var ev=evidence(rows.getFirst());reasons.clear();
            if(ev.isEmpty()) {result="MISSING_EVIDENCE";reasons.add("尚未上传付款凭证");}
            else if(ev.stream().anyMatch(e->e.amount()==null)) {result="PENDING_RECOGNITION";reasons.add("已有付款凭证，金额或交易单号尚未完整识别，需核对原图");}
            else {result="MISSING_TRANSACTION";reasons.add("已登记凭证金额，尚无完整交易单号，跨单查重需补充或人工核查");}
        }
        if(rows.stream().map(Payment::customer).filter(Objects::nonNull).distinct().count()>1) reasons.add("涉及多个客户，请核对是否为代付或合并付款");
        if(rows.stream().map(Payment::salesperson).filter(Objects::nonNull).distinct().count()>1) reasons.add("涉及多个业务员，请核对归属");
        if(rows.stream().anyMatch(Payment::excluded)) reasons.add("已取消、已删除及未收款记录仅供追溯，不计入本次金额");
        String key=kind+":"+hash(value);
        // 新增的城市与凭证时间仅用于展示；保持原金额核查结论的指纹兼容。
        var fingerprintRows=rows.stream().map(p->new FingerprintPayment(p.id(),p.paymentNo(),p.orderId(),p.orderNo(),p.customer(),p.salesperson(),p.amount(),p.time(),p.status(),p.excluded(),p.primaryTransaction(),p.attachmentKeys(),p.evidence().stream().map(e->new FingerprintEvidence(e.key(),e.amount(),e.transactionNo(),e.note())).toList())).toList();
        String fingerprint=hash(JSON.writeValueAsString(fingerprintRows));
        // 不展示包含当前用户不可见回款的历史结论，避免通过备注绕过数据权限。
        var reviews=history.getOrDefault(key,List.of()).stream().filter(r->unique.keySet().containsAll(r.paymentIds())).toList();
        boolean stale=!reviews.isEmpty()&&!reviews.get(0).fingerprint().equals(fingerprint);
        if(stale) {result="REVIEW_REQUIRED";reasons.add(0,"关联回款或凭证已变化，原人工结论需重新核查");}
        else if(!reviews.isEmpty()) {
            String conclusion=reviews.get(0).conclusion();
            if(Set.of("NORMAL","NORMAL_COMBINED").contains(conclusion)) {result="REVIEWED_NORMAL";reasons.clear();reasons.add("已人工核查正常："+reviews.get(0).note());}
            else if("CONFIRMED_DUPLICATE".equals(conclusion)) {result="CONFIRMED_DUPLICATE";reasons.add(0,"已人工确认重复计入："+reviews.get(0).note());}
            else if("NEED_EVIDENCE".equals(conclusion)) {result="MISSING_EVIDENCE";reasons.add(0,"人工核查要求补充凭证："+reviews.get(0).note());}
        }
        return new AuditGroup(key,kind,kind.equals("TRANSACTION")?value:null,firstImage,result,reasons,amount,total,excess,unresolved,rows,
            fingerprint,reviews,stale);
    }
}
