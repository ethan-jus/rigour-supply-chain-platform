package com.rigour.hr.api.v1;

import com.rigour.hr.api.v1.model.PayrollSalaryTemplateModels.*;
import com.rigour.shared.core.api.ApiResponse;

import org.springframework.web.bind.annotation.*;

import java.util.List;

public interface HrPayrollSalaryTemplateApi {
    String PATH = "/api/v1/hr/payroll/salary-templates";

    @GetMapping(PATH)
    ApiResponse<List<Template>> list(@RequestParam Long departmentId);

    @PostMapping(PATH)
    ApiResponse<Template> save(@RequestBody SaveCommand command);

    @PostMapping(PATH + "/{id}/preview")
    ApiResponse<Preview> preview(@PathVariable String id, @RequestBody PreviewCommand command);

    @PostMapping(PATH + "/{id}/apply")
    ApiResponse<ApplyResult> apply(@PathVariable String id, @RequestBody ApplyCommand command);
}
