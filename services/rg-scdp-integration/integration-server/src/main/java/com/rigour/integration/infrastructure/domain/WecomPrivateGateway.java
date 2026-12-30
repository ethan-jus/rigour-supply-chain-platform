package com.rigour.integration.infrastructure.domain;

import com.rigour.integration.api.v1.model.WecomPrivateDomain.*;
import com.rigour.shared.core.exception.RequestValidationException;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 统一企业微信私域官方 API 通道（Token / JSAPI Ticket 缓存、失效自动刷新、错误码中文翻译）。
 * 仅使用环境变量 WECOM_CORP_ID / WECOM_AGENT_ID / WECOM_APP_SECRET，绝不向日志或下游暴露密钥。
 */
@Component
public class WecomPrivateGateway {
    private static final Logger log = LoggerFactory.getLogger(WecomPrivateGateway.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEFAULT_BASE = "https://qyapi.weixin.qq.com/cgi-bin/";

    private final HttpClient http;
    private final String baseUrl;
    private final String corpId;
    private final String agentId;
    private final String appSecret;

    private final ReentrantLock tokenLock = new ReentrantLock();
    private volatile String cachedToken;
    private volatile long tokenExpiresAtMs;

    private final ReentrantLock ticketLock = new ReentrantLock();
    private volatile String cachedCorpTicket;
    private volatile long corpTicketExpiresAtMs;
    private volatile String cachedAgentTicket;
    private volatile long agentTicketExpiresAtMs;

    public WecomPrivateGateway() {
        this(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                DEFAULT_BASE,
                System.getenv("WECOM_CORP_ID"),
                System.getenv("WECOM_AGENT_ID"),
                System.getenv("WECOM_APP_SECRET"));
    }

    WecomPrivateGateway(HttpClient http, String baseUrl, String corpId, String appSecret) {
        this(http, baseUrl, corpId, "1000002", appSecret);
    }

    WecomPrivateGateway(HttpClient http, String baseUrl, String corpId, String agentId, String appSecret) {
        this.http = http;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
        this.corpId = corpId;
        this.agentId = agentId;
        this.appSecret = appSecret;
    }

    public TransferCustomerResponse transferResignedCustomer(TransferCustomerRequest request) {
        if (request == null
                || isBlank(request.handoverUserid())
                || isBlank(request.takeoverUserid())
                || request.externalUserids() == null
                || request.externalUserids().isEmpty()
                || request.externalUserids().size() > 100) {
            throw new RequestValidationException("离职客户分配参数无效（单次 1~100 位客户）");
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("handover_userid", request.handoverUserid().strip());
        body.put("takeover_userid", request.takeoverUserid().strip());
        body.put("external_userid", request.externalUserids());
        JsonNode json = post("externalcontact/resigned/transfer_customer", body);
        int code = json.path("errcode").asInt(-1);
        String msg = code == 0 ? "ok" : translateError(code, json.path("errmsg").asString(""));
        var items = new ArrayList<TransferCustomerItem>();
        JsonNode customers = json.path("customer");
        if (customers.isArray()) {
            for (JsonNode item : customers) {
                int itemCode = item.path("errcode").asInt(-1);
                String extId = item.path("external_userid").asString("");
                items.add(new TransferCustomerItem(
                        extId, itemCode, itemCode == 0 ? "已提交企微待接替" : translateError(itemCode, "")));
            }
        }
        return new TransferCustomerResponse(code, msg, List.copyOf(items));
    }

    public TransferResultResponse queryResignedTransferResult(TransferResultRequest request) {
        if (request == null || isBlank(request.handoverUserid()) || isBlank(request.takeoverUserid())) {
            throw new RequestValidationException("接替状态查询参数无效");
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("handover_userid", request.handoverUserid().strip());
        body.put("takeover_userid", request.takeoverUserid().strip());
        if (!isBlank(request.cursor())) {
            body.put("cursor", request.cursor().strip());
        }
        JsonNode json = post("externalcontact/resigned/transfer_result", body);
        int code = json.path("errcode").asInt(-1);
        String msg = code == 0 ? "ok" : translateError(code, json.path("errmsg").asString(""));
        var items = new ArrayList<TransferResultItem>();
        JsonNode customers = json.path("customer");
        if (customers.isArray()) {
            for (JsonNode item : customers) {
                String extId = item.path("external_userid").asString("");
                int status = item.path("status").asInt(0);
                Long takeoverTime = item.hasNonNull("takeover_time") && item.path("takeover_time").asLong(0) > 0
                        ? item.path("takeover_time").asLong() * 1000L
                        : null;
                items.add(new TransferResultItem(extId, status, takeoverTime));
            }
        }
        String next = json.path("next_cursor").asString("");
        return new TransferResultResponse(code, msg, List.copyOf(items), next.isBlank() ? null : next);
    }

    public UploadAttachmentResponse uploadImageAttachment(UploadAttachmentRequest request) {
        if (request == null || isBlank(request.base64Content())) {
            throw new RequestValidationException("上传图片不能为空");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(request.base64Content());
        } catch (IllegalArgumentException ex) {
            throw new RequestValidationException("图片编码无效");
        }
        if (bytes.length == 0 || bytes.length > 10 * 1024 * 1024) {
            throw new RequestValidationException("活动图片大小需在 10MB 以内");
        }
        String safeName = isBlank(request.filename()) ? "activity.png" : request.filename().replaceAll("[^A-Za-z0-9._-]", "_");
        String mime = isBlank(request.contentType()) ? "image/png" : request.contentType().strip();
        if (!Set.of("image/png", "image/jpeg", "image/jpg", "image/webp").contains(mime.toLowerCase(Locale.ROOT))) {
            throw new RequestValidationException("仅支持 PNG / JPG 图片格式");
        }
        JsonNode json = uploadMultipart(
                "media/upload_attachment",
                Map.of("media_type", "image", "attachment_type", "1"),
                safeName,
                mime,
                bytes);
        int code = json.path("errcode").asInt(-1);
        String msg = code == 0 ? "ok" : translateError(code, json.path("errmsg").asString(""));
        String mediaId = json.path("media_id").asString("");
        Long createdAt = json.hasNonNull("created_at") ? json.path("created_at").asLong() * 1000L : null;
        return new UploadAttachmentResponse(code, msg, mediaId.isBlank() ? null : mediaId, createdAt);
    }

    public GroupMsgAddResponse addMsgTemplate(GroupMsgAddRequest request) {
        if (request == null
                || isBlank(request.sender())
                || request.externalUserids() == null
                || request.externalUserids().isEmpty()
                || request.externalUserids().size() > 10000) {
            throw new RequestValidationException("群发参数无效（每位销售单次 1~10000 位客户）");
        }
        boolean hasText = !isBlank(request.textContent());
        boolean hasImage = !isBlank(request.imageMediaId());
        boolean hasLink = request.link() != null && !isBlank(request.link().title()) && !isBlank(request.link().url());
        if (!hasText && !hasImage && !hasLink) {
            throw new RequestValidationException("消息正文与活动附件不能同时为空");
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("chat_type", "single");
        body.put("sender", request.sender().strip());
        body.put("external_userid", request.externalUserids());
        body.put("allow_select", false);
        if (hasText) {
            body.put("text", Map.of("content", request.textContent().strip()));
        }
        var attachments = new ArrayList<Map<String, Object>>();
        if (hasImage) {
            attachments.add(Map.of("msgtype", "image", "image", Map.of("media_id", request.imageMediaId().strip())));
        }
        if (hasLink) {
            var linkMap = new LinkedHashMap<String, Object>();
            linkMap.put("title", request.link().title().strip());
            linkMap.put("url", request.link().url().strip());
            if (!isBlank(request.link().picUrl())) linkMap.put("picurl", request.link().picUrl().strip());
            if (!isBlank(request.link().desc())) linkMap.put("desc", request.link().desc().strip());
            attachments.add(Map.of("msgtype", "link", "link", linkMap));
        }
        if (!attachments.isEmpty()) {
            body.put("attachments", attachments);
        }
        JsonNode json = post("externalcontact/add_msg_template", body);
        int code = json.path("errcode").asInt(-1);
        String msg = code == 0 ? "ok" : translateError(code, json.path("errmsg").asString(""));
        String msgid = json.path("msgid").asString("");
        var fails = new ArrayList<String>();
        JsonNode failNode = json.path("fail_list");
        if (failNode.isArray()) {
            for (JsonNode n : failNode) {
                String v = n.asString("");
                if (!v.isBlank()) fails.add(v);
            }
        }
        return new GroupMsgAddResponse(code, msg, msgid.isBlank() ? null : msgid, List.copyOf(fails));
    }

    public GroupMsgTaskResponse getGroupMsgTask(GroupMsgTaskRequest request) {
        if (request == null || isBlank(request.msgid())) {
            throw new RequestValidationException("群发消息 ID 不能为空");
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("msgid", request.msgid().strip());
        body.put("limit", 1000);
        if (!isBlank(request.cursor())) body.put("cursor", request.cursor().strip());
        JsonNode json = post("externalcontact/get_groupmsg_task", body);
        int code = json.path("errcode").asInt(-1);
        String msg = code == 0 ? "ok" : translateError(code, json.path("errmsg").asString(""));
        var tasks = new ArrayList<GroupMsgTaskItem>();
        JsonNode list = json.path("task_list");
        if (list.isArray()) {
            for (JsonNode item : list) {
                Long sendTime = item.hasNonNull("send_time") && item.path("send_time").asLong(0) > 0
                        ? item.path("send_time").asLong() * 1000L
                        : null;
                tasks.add(new GroupMsgTaskItem(item.path("userid").asString(""), item.path("status").asInt(0), sendTime));
            }
        }
        String next = json.path("next_cursor").asString("");
        return new GroupMsgTaskResponse(code, msg, List.copyOf(tasks), next.isBlank() ? null : next);
    }

    public GroupMsgSendResultResponse getGroupMsgSendResult(GroupMsgSendResultRequest request) {
        if (request == null || isBlank(request.msgid()) || isBlank(request.userid())) {
            throw new RequestValidationException("群发结果查询参数无效");
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("msgid", request.msgid().strip());
        body.put("userid", request.userid().strip());
        body.put("limit", 1000);
        if (!isBlank(request.cursor())) body.put("cursor", request.cursor().strip());
        JsonNode json = post("externalcontact/get_groupmsg_send_result", body);
        int code = json.path("errcode").asInt(-1);
        String msg = code == 0 ? "ok" : translateError(code, json.path("errmsg").asString(""));
        var results = new ArrayList<GroupMsgSendResultItem>();
        JsonNode list = json.path("send_list");
        if (list.isArray()) {
            for (JsonNode item : list) {
                Long sendTime = item.hasNonNull("send_time") && item.path("send_time").asLong(0) > 0
                        ? item.path("send_time").asLong() * 1000L
                        : null;
                results.add(new GroupMsgSendResultItem(
                        item.path("external_userid").asString(""),
                        item.path("userid").asString(""),
                        item.path("status").asInt(0),
                        sendTime));
            }
        }
        String next = json.path("next_cursor").asString("");
        return new GroupMsgSendResultResponse(code, msg, List.copyOf(results), next.isBlank() ? null : next);
    }

    public SimpleWecomResponse remindGroupMsgSend(GroupMsgRemindRequest request) {
        if (request == null || isBlank(request.msgid())) {
            throw new RequestValidationException("群发消息 ID 不能为空");
        }
        JsonNode json = post("externalcontact/remind_groupmsg_send", Map.of("msgid", request.msgid().strip()));
        int code = json.path("errcode").asInt(-1);
        return new SimpleWecomResponse(code, code == 0 ? "已发送企微催办提醒" : translateError(code, json.path("errmsg").asString("")));
    }

    public SimpleWecomResponse sendTextCard(TextCardMessageRequest request) {
        if (request == null
                || request.toUsers() == null
                || request.toUsers().isEmpty()
                || isBlank(request.title())
                || isBlank(request.description())
                || isBlank(request.url())) {
            throw new RequestValidationException("应用卡片消息参数无效");
        }
        if (isBlank(agentId) || !agentId.matches("\\d+")) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "企微应用 AgentId 未配置");
        }
        var card = new LinkedHashMap<String, Object>();
        card.put("title", request.title().strip());
        card.put("description", request.description().strip());
        card.put("url", request.url().strip());
        card.put("btntxt", isBlank(request.btnText()) ? "立即处理" : request.btnText().strip());
        var body = new LinkedHashMap<String, Object>();
        body.put("touser", String.join("|", request.toUsers()));
        body.put("msgtype", "textcard");
        body.put("agentid", Integer.parseInt(agentId.strip()));
        body.put("textcard", card);
        JsonNode json = post("message/send", body);
        int code = json.path("errcode").asInt(-1);
        return new SimpleWecomResponse(code, code == 0 ? "ok" : translateError(code, json.path("errmsg").asString("")));
    }

    public JsApiSignatureResponse signJsApi(JsApiSignatureRequest request) {
        if (request == null || isBlank(request.url())) {
            throw new RequestValidationException("JS-SDK 签名 URL 不能为空");
        }
        if (isBlank(corpId) || isBlank(agentId)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "企微应用配置缺失");
        }
        String cleanUrl = request.url().split("#", 2)[0];
        long timestamp = System.currentTimeMillis() / 1000L;
        String nonceStr = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String corpTicket = jsApiTicket(false);
        String agentTicket = jsApiTicket(true);
        return new JsApiSignatureResponse(
                corpId,
                agentId,
                timestamp,
                nonceStr,
                sha1Sign(corpTicket, nonceStr, timestamp, cleanUrl),
                sha1Sign(agentTicket, nonceStr, timestamp, cleanUrl));
    }

    private String jsApiTicket(boolean agentConfig) {
        long now = System.currentTimeMillis();
        if (!agentConfig && cachedCorpTicket != null && now < corpTicketExpiresAtMs) return cachedCorpTicket;
        if (agentConfig && cachedAgentTicket != null && now < agentTicketExpiresAtMs) return cachedAgentTicket;
        ticketLock.lock();
        try {
            now = System.currentTimeMillis();
            if (!agentConfig && cachedCorpTicket != null && now < corpTicketExpiresAtMs) return cachedCorpTicket;
            if (agentConfig && cachedAgentTicket != null && now < agentTicketExpiresAtMs) return cachedAgentTicket;
            JsonNode json = agentConfig
                    ? get("ticket/get", Map.of("type", "agent_config"))
                    : get("get_jsapi_ticket", Map.of());
            int code = json.path("errcode").asInt(-1);
            String ticket = json.path("ticket").asString("");
            long expiresIn = json.path("expires_in").asLong(7200);
            if (code != 0 || ticket.isBlank()) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY, "获取企微 JSAPI 票据失败：" + translateError(code, json.path("errmsg").asString("")));
            }
            long expiresAt = System.currentTimeMillis() + Math.max(60, expiresIn - 300) * 1000L;
            if (agentConfig) {
                cachedAgentTicket = ticket;
                agentTicketExpiresAtMs = expiresAt;
            } else {
                cachedCorpTicket = ticket;
                corpTicketExpiresAtMs = expiresAt;
            }
            return ticket;
        } finally {
            ticketLock.unlock();
        }
    }

    private static String sha1Sign(String ticket, String nonceStr, long timestamp, String url) {
        try {
            String raw = "jsapi_ticket=" + ticket + "&noncestr=" + nonceStr + "&timestamp=" + timestamp + "&url=" + url;
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** 统一调用企微 GET API，支持 access_token 自动缓存与过期重取。 */
    JsonNode get(String apiPath, Map<String, String> params) {
        String token = accessToken(false);
        JsonNode first = sendGet(apiPath, token, params);
        int code = first.path("errcode").asInt(0);
        if (code == 42001 || code == 40014 || code == 40001) {
            token = accessToken(true);
            return sendGet(apiPath, token, params);
        }
        return first;
    }

    /** 统一调用企微 POST API，支持 access_token 自动缓存与过期重取。 */
    JsonNode post(String apiPath, Object payload) {
        String token = accessToken(false);
        JsonNode first = sendPost(apiPath, token, payload);
        int code = first.path("errcode").asInt(0);
        if (code == 42001 || code == 40014 || code == 40001) {
            log.info("WeCom access_token expired (errcode={}), refreshing token for {}", code, apiPath);
            token = accessToken(true);
            return sendPost(apiPath, token, payload);
        }
        return first;
    }

    private JsonNode uploadMultipart(
            String apiPath, Map<String, String> params, String filename, String mime, byte[] content) {
        String token = accessToken(false);
        JsonNode first = sendMultipart(apiPath, token, params, filename, mime, content);
        int code = first.path("errcode").asInt(0);
        if (code == 42001 || code == 40014 || code == 40001) {
            token = accessToken(true);
            return sendMultipart(apiPath, token, params, filename, mime, content);
        }
        return first;
    }

    private JsonNode sendGet(String apiPath, String token, Map<String, String> params) {
        var builder = UriComponentsBuilder.fromUriString(baseUrl + apiPath).queryParam("access_token", token);
        params.forEach(builder::queryParam);
        URI uri = builder.build().encode().toUri();
        try {
            HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build();
            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "企业微信接口异常（HTTP " + resp.statusCode() + "）");
            }
            return JSON.readTree(resp.body());
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "企业微信请求被中断");
        } catch (Exception ex) {
            log.warn("WeCom GET failed for {}: {}", apiPath, ex.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "无法连接企业微信接口");
        }
    }

    private JsonNode sendMultipart(
            String apiPath, String token, Map<String, String> params, String filename, String mime, byte[] content) {
        var builder = UriComponentsBuilder.fromUriString(baseUrl + apiPath).queryParam("access_token", token);
        params.forEach(builder::queryParam);
        URI uri = builder.build().encode().toUri();
        String boundary = "----RigourWecomBoundary" + UUID.randomUUID().toString().replace("-", "");
        try {
            var baos = new ByteArrayOutputStream();
            String head = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"media\"; filename=\"" + filename
                    + "\"; filelength=" + content.length + "\r\n"
                    + "Content-Type: " + mime + "\r\n\r\n";
            baos.write(head.getBytes(StandardCharsets.UTF_8));
            baos.write(content);
            baos.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(baos.toByteArray()))
                    .build();
            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "企微上传附件失败（HTTP " + resp.statusCode() + "）");
            }
            return JSON.readTree(resp.body());
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "企微上传附件被中断");
        } catch (Exception ex) {
            log.warn("WeCom upload failed for {}: {}", apiPath, ex.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "企微上传附件失败，请稍后重试");
        }
    }

    private JsonNode sendPost(String apiPath, String token, Object payload) {
        URI uri = UriComponentsBuilder.fromUriString(baseUrl + apiPath)
                .queryParam("access_token", token)
                .build()
                .encode()
                .toUri();
        try {
            String jsonBody = JSON.writeValueAsString(payload);
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() == 429) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "企业微信接口触发限流，请稍后重试");
            }
            if (resp.statusCode() != 200) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "企业微信接口调用异常（HTTP " + resp.statusCode() + "）");
            }
            return JSON.readTree(resp.body());
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "企业微信请求被中断");
        } catch (Exception ex) {
            log.warn("WeCom API request failed for {}: {}", apiPath, ex.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "无法连接企业微信接口，请稍后重试");
        }
    }

    private String accessToken(boolean forceRefresh) {
        if (isBlank(corpId) || isBlank(appSecret)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "企业微信私域应用凭据未配置");
        }
        long now = System.currentTimeMillis();
        if (!forceRefresh && cachedToken != null && now < tokenExpiresAtMs) {
            return cachedToken;
        }
        tokenLock.lock();
        try {
            now = System.currentTimeMillis();
            if (!forceRefresh && cachedToken != null && now < tokenExpiresAtMs) {
                return cachedToken;
            }
            URI uri = UriComponentsBuilder.fromUriString(baseUrl + "gettoken")
                    .queryParam("corpid", corpId)
                    .queryParam("corpsecret", appSecret)
                    .build()
                    .encode()
                    .toUri();
            HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8)).GET().build();
            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "获取企业微信令牌失败");
            }
            JsonNode json = JSON.readTree(resp.body());
            int code = json.path("errcode").asInt(-1);
            String token = json.path("access_token").asString("");
            long expiresIn = json.path("expires_in").asLong(7200);
            if (code != 0 || token.isBlank()) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_GATEWAY, "获取企业微信令牌被拒绝：" + translateError(code, json.path("errmsg").asString("")));
            }
            cachedToken = token;
            tokenExpiresAtMs = System.currentTimeMillis() + Math.max(60, expiresIn - 300) * 1000L;
            return token;
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "获取企业微信令牌被中断");
        } catch (Exception ex) {
            log.warn("Failed to fetch WeCom token: {}", ex.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "无法连接企业微信认证服务");
        } finally {
            tokenLock.unlock();
        }
    }

    public static String translateError(int errcode, String raw) {
        return switch (errcode) {
            case 0 -> "成功";
            case 40007 -> "无效的附件 media_id，请重新上传图片";
            case 40096 -> "客户标识无效或已不存在";
            case 40097 -> "原跟进成员当前非离职状态";
            case 40098 -> "接替成员尚未实名认证或未激活企业微信";
            case 40099 -> "接替成员的客户数量已达上限";
            case 40100 -> "该客户已在接替流程中或已被转接";
            case 40130 -> "原成员离职超过一年或离职前一年未登录，无法分配";
            case 40131 -> "接替成员与原跟进成员相同";
            case 41048 -> "无有效可发送的客户（客户可能已删除好友或已达当月接收上限）";
            case 45009, 45011 -> "企业微信接口调用频率超限，请稍后重试";
            case 48002, 60011, 60020 -> "企微应用缺少「客户和客户群管理」接口权限或不在可见范围，请检查企微后台配置";
            case 60111 -> "成员账号不存在或不在应用可见范围";
            case 81013 -> "接收成员全部无效或不在应用可见范围内";
            case 84061 -> "该客户当前非企业有效外部联系人（可能已删除好友或仅属历史离职未接替）";
            case 84069 -> "提醒频率受限（每个群发任务 24 小时内最多催办 3 次）";
            default -> raw == null || raw.isBlank() ? "企微错误码 " + errcode : "企微错误(" + errcode + "): " + raw;
        };
    }

    private static boolean isBlank(String v) {
        return v == null || v.isBlank();
    }
}
