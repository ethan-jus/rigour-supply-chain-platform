package com.rigour.merchant.api;

import static com.rigour.merchant.api.v1.model.WecomGroupInvite.*;
import com.rigour.merchant.application.service.WecomGroupInviteService;
import com.rigour.shared.core.api.ApiResponse;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 企微一键拉群发起与企微内建群落地页接口。 */
@RestController
public class WecomGroupInviteController {
    private final WecomGroupInviteService service;

    public WecomGroupInviteController(WecomGroupInviteService service) {
        this.service = service;
    }

    @GetMapping("/api/v1/crm/wecom/customers/groups/members")
    public ResponseEntity<ApiResponse<MemberContext>> members() {
        return noStore(service.memberContext());
    }

    @PostMapping("/api/v1/crm/wecom/customers/groups/invite")
    public ResponseEntity<ApiResponse<InviteView>> invite(@RequestBody CreateInviteCommand cmd) {
        return noStore(service.createInvite(cmd));
    }

    @GetMapping("/api/v1/crm/wecom/customers/groups/invites")
    public ResponseEntity<ApiResponse<List<InviteView>>> list(@RequestParam(required = false) Integer limit) {
        return noStore(service.listInvites(limit));
    }

    @GetMapping("/api/v1/crm/wecom/customers/groups/launch/{token}")
    public ResponseEntity<ApiResponse<LaunchPayload>> launchDetail(@PathVariable String token) {
        return noStore(service.launchDetail(token));
    }

    @PostMapping("/api/v1/crm/wecom/customers/groups/launch/{token}/signature")
    public ResponseEntity<ApiResponse<JsSdkConfig>> launchSignature(
            @PathVariable String token, @RequestBody SignatureCommand cmd) {
        return noStore(service.launchSignature(token, cmd));
    }

    @PostMapping("/api/v1/crm/wecom/customers/groups/launch/{token}/complete")
    public ResponseEntity<ApiResponse<LaunchPayload>> completeLaunch(
            @PathVariable String token, @RequestBody CompleteCommand cmd) {
        return noStore(service.completeLaunch(token, cmd));
    }

    @GetMapping("/internal/v1/crm/wecom/groups/launch/{token}")
    public ResponseEntity<ApiResponse<LaunchPayload>> publicLaunchDetail(@PathVariable String token) {
        return noStore(service.publicLaunchDetail(token));
    }

    @PostMapping("/internal/v1/crm/wecom/groups/launch/{token}/signature")
    public ResponseEntity<ApiResponse<JsSdkConfig>> publicLaunchSignature(
            @PathVariable String token, @RequestBody SignatureCommand cmd) {
        return noStore(service.publicLaunchSignature(token, cmd));
    }

    @PostMapping("/internal/v1/crm/wecom/groups/launch/{token}/complete")
    public ResponseEntity<ApiResponse<LaunchPayload>> publicCompleteLaunch(
            @PathVariable String token, @RequestBody CompleteCommand cmd) {
        return noStore(service.publicCompleteLaunch(token, cmd));
    }

    private static <T> ResponseEntity<ApiResponse<T>> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(body));
    }
}
