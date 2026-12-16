package com.rigour.tenant.iam.application.service.auth;

import com.rigour.tenant.iam.application.port.out.IdentifierGenerator;
import com.rigour.tenant.iam.application.port.out.PasswordHasher;
import com.rigour.tenant.iam.application.port.out.PasswordIdentityStore;
import com.rigour.tenant.iam.application.service.auth.PasswordAuthenticationAttempt.Failure;
import com.rigour.tenant.iam.application.service.auth.PasswordAuthenticationAttempt.Reason;
import com.rigour.tenant.iam.domain.model.credential.Credential;
import com.rigour.tenant.iam.domain.model.credential.PasswordIdentity;
import com.rigour.tenant.iam.domain.model.session.AuthSession;
import java.nio.CharBuffer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;

/** 密码登录用例；调用方负责在事务中执行，以原子提交失败计数或登录会话。 */
public final class AuthService {

    private final PasswordIdentityStore identityStore;
    private final PasswordHasher passwordHasher;
    private final IdentifierGenerator identifierGenerator;
    private final Clock clock;
    private final PasswordAuthenticationPolicy policy;

    public AuthService(
            PasswordIdentityStore identityStore,
            PasswordHasher passwordHasher,
            IdentifierGenerator identifierGenerator,
            Clock clock,
            PasswordAuthenticationPolicy policy
    ) {
        this.identityStore = identityStore;
        this.passwordHasher = passwordHasher;
        this.identifierGenerator = identifierGenerator;
        this.clock = clock;
        this.policy = policy;
    }

    public PasswordAuthenticationAttempt authenticate(PasswordLoginCommand command) {
        char[] rawPassword = command.password();
        try {
            Optional<PasswordIdentity> found = identityStore.findForAuthentication(
                    command.principalScope(), command.tenantCode(), command.username());
            if (found.isEmpty()) {
                passwordHasher.consumeDummyVerification(CharBuffer.wrap(rawPassword));
                return reject(command, new Failure(Reason.INVALID_CREDENTIALS), "账号未匹配");
            }

            PasswordIdentity identity = found.orElseThrow();
            Credential credential = identity.credential();
            boolean passwordMatches;
            try {
                passwordMatches = passwordHasher.matches(CharBuffer.wrap(rawPassword), credential.passwordHash());
            } catch (RuntimeException malformedHash) {
                return reject(command, new Failure(Reason.INVALID_CREDENTIALS), "凭据校验异常");
            }

            Instant now = clock.instant();
            if (identity.tenantStatus() != PasswordIdentity.TenantStatus.ACTIVE) {
                return reject(command, new Failure(Reason.TENANT_UNAVAILABLE), "企业状态异常");
            }
            if (identity.principalStatus() == PasswordIdentity.PrincipalStatus.LOCKED) {
                return reject(command, new Failure(Reason.PRINCIPAL_LOCKED), "账号锁定");
            }
            if (!identity.isActive()) {
                return reject(command, new Failure(Reason.PRINCIPAL_UNAVAILABLE), "账号停用");
            }
            if (credential.status() != Credential.Status.ACTIVE) {
                return reject(command, new Failure(Reason.PASSWORD_DISABLED), "密码登录停用");
            }
            if (!credential.isAvailableAt(now)) {
                return reject(command, new Failure(Reason.CREDENTIAL_LOCKED, 0, credential.lockedUntil()), "锁定期间登录");
            }
            if (!passwordMatches) {
                Credential.FailureState failureState = credential.nextFailure(
                        now, policy.maximumFailedAttempts(), policy.lockDuration());
                identityStore.recordFailure(
                        identity.principalScope(), credential.id(), failureState, credential.version());
                if (failureState.lockedUntil() != null) {
                    return reject(command, new Failure(Reason.CREDENTIAL_LOCKED, 0, failureState.lockedUntil()), "密码错误触发锁定");
                }
                return reject(command, new Failure(Reason.INVALID_CREDENTIALS,
                        policy.maximumFailedAttempts() - failureState.failedAttempts(), null), "校验失败");
            }

            String upgradedHash = passwordHasher.needsUpgrade(credential.passwordHash())
                    ? passwordHasher.hash(CharBuffer.wrap(rawPassword))
                    : null;
            identityStore.recordSuccess(
                    identity.principalScope(), credential.id(), upgradedHash, now, credential.version());

            AuthSession session = new AuthSession(
                    identifierGenerator.nextId(),
                    identity.principalScope(),
                    identity.tenantId(),
                    identity.principalId(),
                    command.clientType(),
                    command.deviceName(),
                    command.clientFingerprintHash(),
                    command.userAgentHash(),
                    command.ipAddress(),
                    now,
                    now,
                    now.plus(command.clientType() == AuthSession.ClientType.NATIVE_APP
                            ? Duration.ofDays(7) : policy.sessionTimeToLive())
            );
            identityStore.createSession(session);
            return new PasswordAuthenticationAttempt.Success(
                    session.id(), identity.principalScope(), identity.tenantId(), identity.principalId(),
                    identity.displayName(), identity.securityVersion());
        } finally {
            Arrays.fill(rawPassword, '\0');
            command.erasePassword();
        }
    }

    private Failure reject(PasswordLoginCommand command, Failure failure, String cause) {
        if (command.principalScope() == AuthSession.PrincipalScope.TENANT) {
            String client = command.clientType() == AuthSession.ClientType.NATIVE_APP ? "App" : "Web";
            identityStore.auditLoginFailure(command.tenantCode(), command.username(),
                    client + " · " + cause + " · " + failure.message());
        }
        return failure;
    }
}
