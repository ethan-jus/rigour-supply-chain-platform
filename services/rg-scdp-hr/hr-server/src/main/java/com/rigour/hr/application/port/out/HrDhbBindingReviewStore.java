package com.rigour.hr.application.port.out;
import com.rigour.hr.api.v1.model.*;
import java.util.List;
public interface HrDhbBindingReviewStore {
    record Unmatched(long id, String staffId, String name, String account, String department,
                     String mobile, String reason, Long candidateId, String candidateName, String candidateDepartment) {}
    record Decision(Long employeeId, boolean ignore, String reason) {}
    List<Unmatched> unmatched(String tenant);
    void decide(String tenant, long id, Decision decision, String actor);
    List<DhbBindingReviewView> pending(String tenant);
    void confirm(String tenant, long bindingId, DhbBindingReviewCommand command, String actor);
    List<DhbEmployeeBindingBatch.Outcome> reconcile(String tenant, DhbEmployeeBindingBatch batch, String actor);
}
