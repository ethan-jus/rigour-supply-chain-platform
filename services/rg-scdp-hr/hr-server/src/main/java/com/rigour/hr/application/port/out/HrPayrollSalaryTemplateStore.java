package com.rigour.hr.application.port.out;

import com.rigour.hr.api.v1.model.PayrollSalaryTemplateModels.ApplyResult;
import com.rigour.hr.api.v1.model.PayrollSalaryTemplateModels.SaveCommand;
import com.rigour.hr.api.v1.model.PayrollSalaryTemplateModels.Template;

import java.util.List;
import java.util.Optional;

public interface HrPayrollSalaryTemplateStore {
    List<Template> list(String tenant, long departmentId);

    Optional<Template> find(String tenant, String id);

    Template save(String tenant, SaveCommand command, String actor);

    record Application(String digest, ApplyResult result) {}

    Optional<Application> findApplication(String tenant, String requestId);

    void saveApplication(
            String tenant, String requestId, String templateId, String month, String digest,
            ApplyResult result, String actor);
}
