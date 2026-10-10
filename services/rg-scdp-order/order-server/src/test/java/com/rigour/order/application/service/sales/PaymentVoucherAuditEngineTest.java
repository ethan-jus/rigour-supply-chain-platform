package com.rigour.order.application.service.sales;

import com.rigour.order.api.v1.model.PaymentVoucherAuditModels.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class PaymentVoucherAuditEngineTest {
    Evidence e(String key,String amount,String no) {return new Evidence(key,amount==null?null:new BigDecimal(amount),no,"");}
    Payment p(String id,String amount,boolean excluded,String primary,Evidence... e) {
        return new Payment(id,"PAY-"+id,id,"SO-"+id,"客户","销售",new BigDecimal(amount),Instant.parse("2026-09-01T00:00:00Z"),excluded?"CANCELLED":"CHECKED",excluded,primary,Arrays.stream(e).map(Evidence::key).toList(),List.of(e));
    }
    AuditGroup transaction(List<Payment> p,String n) {return PaymentVoucherAuditEngine.scan(p,Map.of()).groups().stream().filter(g->n.equals(g.transactionNo())).findFirst().orElseThrow();}
    @Test void combinedPaymentCountsVoucherOnceAndIgnoresCancelledAndDuplicateImages() {
        var group=transaction(List.of(p("1","702",false,"X",e("a","1625.4","X"),e("b","1625.4","X")),p("2","248.4",false,"X",e("a","1625.4","X")),p("3","216",false,"X",e("a","1625.4","X")),p("4","108",false,"X",e("a","1625.4","X")),p("5","351",false,"X",e("a","1625.4","X")),p("6","900",true,"X",e("a","1625.4","X"))),"X");
        assertThat(group.result()).isEqualTo("BALANCED");assertThat(group.allocatedAmount()).isEqualByComparingTo("1625.4");assertThat(group.voucherAmount()).isEqualByComparingTo("1625.4");
    }
    @Test void repeatedFullReceiptExceedsPaymentEvenAcrossDates() {
        var group=transaction(List.of(p("1","300",false,"X",e("a","300","X")),p("2","300",false,"X",e("a","300","X")),p("3","300",false,"X",e("a","300","X"))),"X");
        assertThat(group.result()).isEqualTo("EXCESS");assertThat(group.excessAmount()).isEqualByComparingTo("600");
    }
    @Test void splitsMultipleVouchersAndDoesNotCopyParentAmountToEachTransaction() {
        var payments=List.of(p("1","500",false,"A",e("a","200","A"),e("b","300","B")));
        assertThat(transaction(payments,"A").allocatedAmount()).isEqualByComparingTo("200");
        assertThat(transaction(payments,"B").result()).isEqualTo("BALANCED");
        var example=transaction(List.of(p("2","444.60",false,"C",e("c","148.20","C"),e("d","296.40",null))),"C");
        assertThat(example.allocatedAmount()).isEqualByComparingTo("148.20"); assertThat(example.result()).isEqualTo("BALANCED");
    }
    @Test void ambiguousSplitAndAmountConflictRemainPending() {
        var g=transaction(List.of(p("1","500",false,"A",e("a","800","A"),e("b","300","B"))),"A");
        assertThat(g.result()).isEqualTo("PENDING_ALLOCATION");assertThat(g.unresolvedPayments()).isEqualTo(1);
        assertThat(transaction(List.of(p("1","300",false,"A",e("a","300","A")),p("2","300",false,"A",e("b","301","A"))),"A").result()).isEqualTo("CONFLICT");
    }
    @Test void singlePaymentDifferenceIsNotLabeledRepeatedReceipt() {
        var g=transaction(List.of(p("1","78",false,"X",e("a","77.94","X"))),"X");
        assertThat(g.result()).isEqualTo("TOLERATED"); assertThat(g.excessAmount()).isEqualByComparingTo("0.06");
    }
    @Test void missingNumberAndReusedImageWithDifferentNumbersAreNotMissed() {
        var scan=PaymentVoucherAuditEngine.scan(List.of(p("1","300",false,"A",e("same","300","A")),p("2","300",false,"B",e("same","300","B")),p("3","40",false,null,e("none",null,null))),Map.of());
        assertThat(scan.groups()).anyMatch(g->g.kind().equals("IMAGE")&&g.result().equals("EXCESS"));
        assertThat(scan.groups()).anyMatch(g->g.kind().equals("PAYMENT")&&g.result().equals("PENDING_RECOGNITION"));
    }
    @Test void reviewBecomesStaleWhenEvidenceChangesAndHiddenPaymentReviewIsNotLeaked() {
        var old=transaction(List.of(p("1","300",false,"A",e("a","300","A"))),"A");
        var r=new Review("r",old.fingerprint(),"NORMAL_COMBINED","已核对","u",Instant.now(),List.of("1"));
        var newer=PaymentVoucherAuditEngine.scan(List.of(p("1","301",false,"A",e("a","300","A"))),Map.of(old.key(),List.of(r))).groups().get(0);
        assertThat(newer.reviewStale()).isTrue();
        var hidden=new Review("h",old.fingerprint(),"NORMAL_COMBINED","secret","u",Instant.now(),List.of("1","hidden"));
        assertThat(PaymentVoucherAuditEngine.scan(old.payments(),Map.of(old.key(),List.of(hidden))).groups().get(0).reviews()).isEmpty();
    }
    @Test void toleranceIncludesFiveYuanInBothDirectionsButNotFiveYuanOneCent() {
        for(String paid:List.of("95","105")) {
            var g=transaction(List.of(p("1",paid,false,"X",e("a","100","X"))),"X");
            assertThat(g.result()).isEqualTo("TOLERATED");
            assertThat(g.allocatedAmount()).isEqualByComparingTo(paid);
        }
        assertThat(transaction(List.of(p("1","105.01",false,"X",e("a","100","X"))),"X").result()).isEqualTo("AMOUNT_MISMATCH");
        assertThat(transaction(List.of(p("1","94.99",false,"X",e("a","100","X"))),"X").result()).isEqualTo("UNALLOCATED");
        assertThat(transaction(List.of(p("1","50",false,"X",e("a","100","X")),p("2","55",false,"X",e("a","100","X"))),"X").result()).isEqualTo("TOLERATED");
    }
    @Test void toleranceDoesNotHideUnresolvedSplitsOrMismatchingTransactionNumbers() {
        assertThat(transaction(List.of(p("1","100",false,"A",e("a","100","A"),e("b","2","B"))),"A").result()).isEqualTo("PENDING_ALLOCATION");
        var scan=PaymentVoucherAuditEngine.scan(List.of(p("1","50",false,"A",e("same","100","A")),p("2","50",false,"B",e("same","100","B"))),Map.of());
        assertThat(scan.groups()).anyMatch(g->g.result().equals("IMAGE_REUSE"));
    }
    @Test void currentNormalReviewOverridesFindingsAndCountsButLatestConclusionWins() {
        var initial=transaction(List.of(p("1","300",false,"X",e("a","100","X"))),"X");
        for(String conclusion:List.of("NORMAL","NORMAL_COMBINED")) {
            var review=new Review("r",initial.fingerprint(),conclusion,"核对正常","u",Instant.now(),List.of("1"));
            var scan=PaymentVoucherAuditEngine.scan(initial.payments(),Map.of(initial.key(),List.of(review)));
            assertThat(scan.groups().getFirst().result()).isEqualTo("REVIEWED_NORMAL");
            assertThat(scan.counts().get("REVIEWED_NORMAL")).isEqualTo(1);
            assertThat(scan.counts().get("AMOUNT_MISMATCH")).isZero();
            var newer=new Review("n",initial.fingerprint(),"CONFIRMED_DUPLICATE","重新确认异常","u",Instant.now(),List.of("1"));
            assertThat(PaymentVoucherAuditEngine.scan(initial.payments(),Map.of(initial.key(),List.of(newer,review))).groups().getFirst().result()).isEqualTo("CONFIRMED_DUPLICATE");
        }
    }
    @Test void changedEvidenceReopensReviewEvenWhenAmountNowBalances() {
        var initial=transaction(List.of(p("1","300",false,"X",e("a","100","X"))),"X");
        var review=new Review("r",initial.fingerprint(),"NORMAL","核对正常","u",Instant.now(),List.of("1"));
        var scan=PaymentVoucherAuditEngine.scan(List.of(p("1","100",false,"X",e("a","100","X"))),Map.of(initial.key(),List.of(review)));
        assertThat(scan.groups().getFirst().result()).isEqualTo("REVIEW_REQUIRED");
        assertThat(scan.groups().getFirst().reviewStale()).isTrue();
    }

    @Test void reviewedCombinedPaymentResolvesItsMissingNumberRowsButNotOtherConflictingEvidence() {
        var ps=List.of(p("1","50",false,null,e("same","100",null)),p("2","50",false,null,e("same","100",null)));
        var initial=PaymentVoucherAuditEngine.scan(ps,Map.of()).groups().stream().filter(g->g.kind().equals("IMAGE")).findFirst().orElseThrow();
        var review=new Review("r",initial.fingerprint(),"NORMAL_COMBINED","同图合并付款已核实","u",Instant.now(),List.of("1","2"));
        var scan=PaymentVoucherAuditEngine.scan(ps,Map.of(initial.key(),List.of(review)));
        assertThat(scan.groups()).hasSize(3).allMatch(g->g.result().equals("REVIEWED_NORMAL"));
        var changed=PaymentVoucherAuditEngine.scan(List.of(ps.getFirst(),p("2","60",false,null,e("same","100",null))),Map.of(initial.key(),List.of(review)));
        assertThat(changed.groups()).noneMatch(g->g.result().equals("REVIEWED_NORMAL"));
    }

    @Test void existingImagesAreNotReportedAsMissingVouchers() {
        var scan=PaymentVoucherAuditEngine.scan(List.of(
            p("1","189",false,null,e("original",null,null)),
            p("2","100",false,null),
            p("3","100",false,null,e("no-number","100",null)),
            p("4","189",false,null,e("standard","189","4500000266202608037148295716"))),Map.of());
        assertThat(scan.groups()).anyMatch(g->g.payments().getFirst().id().equals("1")&&g.result().equals("PENDING_RECOGNITION"));
        assertThat(scan.groups()).anyMatch(g->g.payments().getFirst().id().equals("2")&&g.result().equals("MISSING_EVIDENCE"));
        assertThat(scan.groups()).anyMatch(g->g.payments().getFirst().id().equals("3")&&g.result().equals("MISSING_TRANSACTION"));
        assertThat(scan.groups()).anyMatch(g->g.payments().getFirst().id().equals("4")&&g.result().equals("BALANCED"));
    }

    @Test void displayCityAndProofTimePreserveExistingReviewFingerprint() {
        var old=p("1","300",false,"A",e("a","300","A"));
        var initial=transaction(List.of(old),"A");
        var updated=new Payment(old.id(),old.paymentNo(),old.orderId(),old.orderNo(),old.customer(),old.salesperson(),old.amount(),old.time(),old.status(),old.excluded(),old.primaryTransaction(),old.attachmentKeys(),
            List.of(new Evidence("a",new BigDecimal("300"),"A","",Instant.parse("2026-08-03T08:45:00Z"),"MINUTE")),"430100","长沙市");
        var review=new Review("r",initial.fingerprint(),"NORMAL","已核对","u",Instant.now(),List.of("1"));
        var scan=PaymentVoucherAuditEngine.scan(List.of(updated),Map.of(initial.key(),List.of(review)));
        assertThat(scan.groups().getFirst().fingerprint()).isEqualTo(initial.fingerprint());
        assertThat(scan.groups().getFirst().result()).isEqualTo("REVIEWED_NORMAL");
    }

}
