package com.rigour.merchant.api;

import com.rigour.merchant.api.v1.model.StoreModels.*;
import com.rigour.merchant.application.service.StorePoolService;
import com.rigour.shared.core.api.ApiResponse;
import com.rigour.shared.core.exception.RequestValidationException;
import java.io.IOException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/crm/stores/leads")
public class StoreLeadPhotoController {
    private final StorePoolService service;
    private final ObjectMapper json;

    public StoreLeadPhotoController(StorePoolService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    @PostMapping(value="/with-photo", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<Lead> submit(@RequestParam String command, @RequestPart("file") MultipartFile file) throws IOException {
        return ApiResponse.success(service.submit(LegacyStoreIntake.manual(decode(command, LeadCommand.class)), file.getBytes()));
    }

    @PostMapping(value="/{id}/with-photo", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<Lead> resubmit(@PathVariable String id, @RequestParam String command, @RequestPart("file") MultipartFile file) throws IOException {
        return ApiResponse.success(service.resubmit(id,LegacyStoreIntake.manual(decode(command, Resubmit.class)),file.getBytes()));
    }

    @PutMapping("/{id}/without-photo")
    public ApiResponse<Lead> resubmitWithoutPhoto(@PathVariable String id, @RequestBody Resubmit command) {
        return ApiResponse.success(service.resubmitWithoutPhoto(id, LegacyStoreIntake.manual(command)));
    }

    private <T> T decode(String command, Class<T> type) {
        try {
            T value = json.readValue(command,type);
            if (value != null) return value;
        } catch (JacksonException e) {
            throw new RequestValidationException("提报信息格式不正确");
        }
        throw new RequestValidationException("提报信息不能为空");
    }

    @GetMapping("/{id}/storefront-photo")
    public ResponseEntity<byte[]> photo(@PathVariable String id, @RequestParam(defaultValue="false") boolean review) {
        var photo = service.storefrontPhoto(id,review);
        if (photo == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options","nosniff")
                .contentType(MediaType.parseMediaType(photo.mediaType())).body(photo.bytes());
    }
}
