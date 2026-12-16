package com.rigour.tenant.iam.application.service.auth;

import com.rigour.tenant.iam.domain.model.session.AuthSession.PrincipalScope;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/** 事务内认证结果；失败结果先提交计数，再由外层转换成统一认证异常。 */
public sealed interface PasswordAuthenticationAttempt {

    record Success(
            UUID sessionId,
            PrincipalScope principalScope,
            UUID tenantId,
            UUID principalId,
            String displayName,
            long securityVersion
    ) implements PasswordAuthenticationAttempt {
        public Success {
            Objects.requireNonNull(sessionId, "sessionId cannot be null");
            Objects.requireNonNull(principalScope, "principalScope cannot be null");
            Objects.requireNonNull(principalId, "principalId cannot be null");
            Objects.requireNonNull(displayName, "displayName cannot be null");
        }
    }

    record Failure(Reason reason, Integer remaining, Instant lockedUntil) implements PasswordAuthenticationAttempt {
        private static final DateTimeFormatter UNLOCK_TIME = DateTimeFormatter.ofPattern("MM月dd日 HH:mm:ss")
                .withZone(ZoneId.of("Asia/Shanghai"));
        public Failure(Reason reason) { this(reason, null, null); }

        public String message() {
            return switch (reason) {
                case CREDENTIAL_LOCKED -> "账号已锁定，将于北京时间 " +
                        UNLOCK_TIME.format(lockedUntil.truncatedTo(ChronoUnit.SECONDS)
                                .plusSeconds(lockedUntil.getNano() == 0 ? 0 : 1)) + " 自动解锁。";
                case PRINCIPAL_LOCKED -> "账号已被管理员锁定，请联系管理员解锁。";
                case PRINCIPAL_UNAVAILABLE -> "账号已停用，请联系管理员。";
                case TENANT_UNAVAILABLE -> "所在企业暂不可登录，请联系管理员。";
                case PASSWORD_DISABLED -> "此账号已停用密码登录，请联系管理员。";
                case INVALID_CREDENTIALS -> remaining == null ? "账号或密码不正确，请重新输入。"
                        : "密码错误，还可尝试 " + remaining + " 次。" + (remaining == 1 ? "再次输错将锁定账号。" : "");
            };
        }

        public Failure {
            Objects.requireNonNull(reason, "reason cannot be null");
            if (reason == Reason.CREDENTIAL_LOCKED) Objects.requireNonNull(lockedUntil);
        }
    }

    enum Reason {
        INVALID_CREDENTIALS,
        PRINCIPAL_LOCKED,
        PRINCIPAL_UNAVAILABLE,
        TENANT_UNAVAILABLE,
        PASSWORD_DISABLED,
        CREDENTIAL_LOCKED
    }
}
