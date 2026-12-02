package com.rigour.hr.api;

import com.rigour.hr.api.v1.HrPayrollSalaryTemplateApi;
import com.rigour.hr.api.v1.model.PayrollSalaryTemplateModels.*;
import com.rigour.hr.application.service.HrPayrollSalaryTemplateService;
import com.rigour.shared.core.api.ApiResponse;

import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class HrPayrollSalaryTemplateController implements HrPayrollSalaryTemplateApi {
    private final HrPayrollSalaryTemplateService service;

    public HrPayrollSalaryTemplateController(HrPayrollSalaryTemplateService service) {
        this.service = service;
    }

    @Override
    public ApiResponse<List<Template>> list(Long departmentId) {
        return ApiResponse.success(service.list(departmentId));
    }

    @Override
    public ApiResponse<Template> save(SaveCommand command) {
        return ApiResponse.success(service.save(command));
    }

    @Override
    public ApiResponse<Preview> preview(String id, PreviewCommand command) {
        return ApiResponse.success(service.preview(id, command));
    }

    @Override
    public ApiResponse<ApplyResult> apply(String id, ApplyCommand command) {
        return ApiResponse.success(service.apply(id, command));
    }
}
