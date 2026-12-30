package com.rigour.merchant.api;

import com.rigour.merchant.api.v1.model.PunchStoreReferences;
import com.rigour.merchant.application.service.StorePunchReferenceService;
import com.rigour.shared.core.api.ApiResponse;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PunchStoreReferenceController {
    private final StorePunchReferenceService references;
    public PunchStoreReferenceController(StorePunchReferenceService references) { this.references = references; }

    @PostMapping(PunchStoreReferences.PATH)
    public ApiResponse<List<PunchStoreReferences.Match>> lookup(@RequestBody List<PunchStoreReferences.Point> points) {
        return ApiResponse.success(references.lookup(points));
    }
}
