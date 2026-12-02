package com.rigour.hr.application.service;

import com.rigour.hr.api.v1.model.PayrollDetailView;
import com.rigour.hr.application.port.out.HrAttendanceStore;
import com.rigour.hr.application.port.out.HrPayrollComponentLifecycleStore;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** A confirmed salary does not authorize payment after attendance has been reopened. */
@Service
public class PayrollAttendanceGate {
    private static final String UNCONFIRMED = "该员工当月考勤尚未确认，请先确认考勤后再确认工资、登记发放";
    private static final String UNAVAILABLE = "该员工当月考勤无法核验，请先核对人员范围和考勤后再确认工资、登记发放";
    private static final String RULE_REVIEW = "该员工当月考勤存在规则变更待复核，请先处理后再发薪";
    private static final String REOPENED = "该员工考勤已撤销重核，原工资结果需重新核算；已确认工资请先撤回确认，再核算确认后发放";

    record Probe(String id, String month, String employeeCode, String status, Instant updatedTime,
            boolean exemptAttendance) {
        static Probe from(PayrollDetailView payroll) {
            var calculation = payroll.calculation();
            return new Probe(payroll.id(), payroll.month(), payroll.employeeCode(), payroll.statusCode(),
                    payroll.updatedTime(), calculation != null && Boolean.TRUE.equals(calculation.formerSettlement())
                            && HrPayrollService.hasSettlementEvidence(calculation));
        }
    }

    private final HrAttendanceStore attendance;
    private final HrPayrollComponentLifecycleStore reviews;

    public PayrollAttendanceGate(
            HrAttendanceStore attendance, HrPayrollComponentLifecycleStore reviews) {
        this.attendance = attendance;
        this.reviews = reviews;
    }

    public String blockReason(String tenant, PayrollDetailView payroll, String action) {
        if ("PAID".equals(payroll.statusCode())) return null;
        var calculation = payroll.calculation();
        if (calculation != null && Boolean.TRUE.equals(calculation.formerSettlement())
                && HrPayrollService.hasSettlementEvidence(calculation)) return null;
        var employee =
                attendance.employee(
                        tenant, YearMonth.parse(payroll.month()), payroll.employeeCode(), action);
        if (employee == null
                || employee.confirmation() == null
                || !"CONFIRMED".equals(employee.confirmation().attendanceStatus()))
            return UNCONFIRMED;
        if (reviews.reviews(tenant, "ATTENDANCE", payroll.month()).stream()
                .anyMatch(review -> payroll.employeeCode().equals(review.employeeCode())))
            return RULE_REVIEW;
        if (attendance.reopenedSince(
                tenant,
                YearMonth.parse(payroll.month()),
                payroll.employeeCode(),
                payroll.updatedTime())) return REOPENED;
        return null;
    }

    Map<String, String> blockReasons(String tenant, List<Probe> payroll, String action) {
        var result = new LinkedHashMap<String, String>();
        var byMonth = payroll.stream().filter(row -> !"PAID".equals(row.status()) && !row.exemptAttendance())
                .collect(Collectors.groupingBy(Probe::month));
        byMonth.forEach((value, rows) -> {
            var month = YearMonth.parse(value);
            // Historical payroll can remain visible when the current attendance roster excludes an employee.
            var selection = attendance.confirmationsInScope(tenant, month,
                    rows.stream().map(Probe::employeeCode).toList(), action);
            var confirmedRows = rows.stream().filter(row -> {
                if (!selection.authorizedEmployeeCodes().contains(row.employeeCode())) {
                    result.put(row.id(), UNAVAILABLE);
                    return false;
                }
                var snapshot = selection.confirmations().get(row.employeeCode());
                if (snapshot != null && "CONFIRMED".equals(snapshot.attendanceStatus())) return true;
                result.put(row.id(), UNCONFIRMED);
                return false;
            }).toList();
            if (confirmedRows.isEmpty()) return;
            var pendingReviews = reviews.pendingReviewEmployees(tenant, "ATTENDANCE", value,
                    confirmedRows.stream().map(Probe::employeeCode).toList());
            var remaining = confirmedRows.stream().filter(row -> {
                if (!pendingReviews.contains(row.employeeCode())) return true;
                result.put(row.id(), RULE_REVIEW);
                return false;
            }).toList();
            var updates = new LinkedHashMap<String, Instant>();
            remaining.forEach(row -> updates.put(row.employeeCode(), row.updatedTime()));
            var reopened = attendance.reopenedSince(tenant, month, updates);
            for (var row : remaining) {
                if (reopened.contains(row.employeeCode())) result.put(row.id(), REOPENED);
            }
        });
        return Map.copyOf(result);
    }

    public void require(String tenant, PayrollDetailView payroll, String action) {
        var reason = blockReason(tenant, payroll, action);
        if (reason != null) throw HrPayrollService.bad(reason);
    }
}
