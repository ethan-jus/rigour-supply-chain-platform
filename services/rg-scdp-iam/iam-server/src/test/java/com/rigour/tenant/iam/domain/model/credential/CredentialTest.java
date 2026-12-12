package com.rigour.tenant.iam.domain.model.credential;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CredentialTest {

    @Test
    void nextFailureResetsFailedAttemptsAfterPreviousLockExpires() {
        Instant lockedUntil = Instant.parse("2026-12-12T06:30:00Z");
        Credential expiredLockCredential = new Credential(
                UUID.randomUUID(),
                "{argon2id-v1}hash",
                "ARGON2ID",
                1,
                5,
                lockedUntil,
                Credential.Status.ACTIVE,
                3L
        );

        Instant afterUnlock = lockedUntil.plusSeconds(1);
        assertThat(expiredLockCredential.isAvailableAt(afterUnlock)).isTrue();

        Credential.FailureState next = expiredLockCredential.nextFailure(afterUnlock, 5, Duration.ofMinutes(15));
        assertThat(next.failedAttempts()).isEqualTo(1);
        assertThat(next.lockedUntil()).isNull();
    }

    @Test
    void nextFailureLocksWhenAttemptsReachThreshold() {
        Instant now = Instant.parse("2026-12-12T06:15:00Z");
        Credential credential = new Credential(
                UUID.randomUUID(),
                "{argon2id-v1}hash",
                "ARGON2ID",
                1,
                4,
                null,
                Credential.Status.ACTIVE,
                2L
        );

        Credential.FailureState next = credential.nextFailure(now, 5, Duration.ofMinutes(15));
        assertThat(next.failedAttempts()).isEqualTo(5);
        assertThat(next.lockedUntil()).isEqualTo(now.plus(Duration.ofMinutes(15)));
    }
}
