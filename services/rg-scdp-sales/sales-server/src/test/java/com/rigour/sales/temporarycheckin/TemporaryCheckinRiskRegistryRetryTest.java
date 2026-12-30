package com.rigour.sales.temporarycheckin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;

/** 编号补登记的死锁恢复必须在事务回滚后进行，不能将失败当作登记成功。 */
class TemporaryCheckinRiskRegistryRetryTest {
    private static final UUID TENANT=UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final Instant NOW=Instant.parse("2026-10-13T02:00:00Z");
    private final TemporaryCheckinRiskRepository repository=mock(TemporaryCheckinRiskRepository.class);
    private final PlatformTransactionManager manager=mock(PlatformTransactionManager.class);
    private final List<TransactionStatus> statuses=new ArrayList<>();
    private final List<TransactionDefinition> definitions=new ArrayList<>();
    private TemporaryCheckinRiskService service;

    @BeforeEach void setup() {
        when(manager.getTransaction(any())).thenAnswer(invocation->{
            definitions.add(new DefaultTransactionDefinition(invocation.getArgument(0)));
            var status=mock(TransactionStatus.class);statuses.add(status);return status;
        });
        var properties=new TemporaryCheckinProperties();properties.setTenantId(TENANT.toString());
        service=new TemporaryCheckinRiskService(repository,properties,Clock.fixed(NOW,ZoneOffset.UTC),manager);
    }

    @AfterEach void clearInterrupt() {Thread.interrupted();}

    @Test void successfulRegistryUsesIndependentReadCommittedWriteTransaction() {
        service.ensureRegistry();
        verify(repository).ensureRegistry(TENANT,NOW);
        assertThat(statuses).hasSize(1);
        verify(manager).commit(statuses.getFirst());
        verify(manager,never()).rollback(any());
        assertRegistryTransactions();
    }

    @Test void deadlockRollsBackBeforeRetryAndOnlySuccessfulAttemptCommits() {
        var deadlock=lockFailure("40001",1213);
        doThrow(deadlock).doNothing().when(repository).ensureRegistry(TENANT,NOW);
        service.ensureRegistry();
        assertThat(statuses).hasSize(2);
        var order=inOrder(manager,repository);
        order.verify(manager).getTransaction(any());
        order.verify(repository).ensureRegistry(TENANT,NOW);
        order.verify(manager).rollback(statuses.get(0));
        order.verify(manager).getTransaction(any());
        order.verify(repository).ensureRegistry(TENANT,NOW);
        order.verify(manager).commit(statuses.get(1));
        verify(manager,never()).commit(statuses.get(0));
        assertRegistryTransactions();
    }

    @Test void repeatedDeadlocksStopAfterThreeRolledBackAttempts() {
        var deadlock=lockFailure("40001",1213);
        doThrow(deadlock).when(repository).ensureRegistry(TENANT,NOW);
        assertThatThrownBy(service::ensureRegistry).isSameAs(deadlock);
        verify(repository,times(3)).ensureRegistry(TENANT,NOW);
        assertThat(statuses).hasSize(3);
        statuses.forEach(status->verify(manager).rollback(status));
        verify(manager,never()).commit(any());
    }

    @Test void permanentSqlFailureIsNotRetried() {
        var failure=new BadSqlGrammarException("registry","synthetic SQL",new SQLException("synthetic missing table","42S02",1146));
        assertNotRetried(failure);
    }

    @Test void lockWaitTimeoutIsNotMisclassifiedAsDeadlock() {
        assertNotRetried(lockFailure("HY000",1205));
    }

    @Test void interruptedBackoffPreservesInterruptAndStopsRetrying() {
        var deadlock=lockFailure("40001",1213);
        doThrow(deadlock).when(repository).ensureRegistry(TENANT,NOW);
        Thread.currentThread().interrupt();
        assertThatThrownBy(service::ensureRegistry).isSameAs(deadlock);
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        verify(repository).ensureRegistry(TENANT,NOW);
        assertThat(statuses).hasSize(1);
        verify(manager).rollback(statuses.getFirst());
    }

    private void assertNotRetried(DataAccessException failure) {
        doThrow(failure).when(repository).ensureRegistry(TENANT,NOW);
        assertThatThrownBy(service::ensureRegistry).isSameAs(failure);
        verify(repository).ensureRegistry(TENANT,NOW);
        assertThat(statuses).hasSize(1);
        verify(manager).rollback(statuses.getFirst());
        verify(manager,never()).commit(any());
    }

    private void assertRegistryTransactions() {
        assertThat(definitions).allSatisfy(definition->{
            assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThat(definition.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_READ_COMMITTED);
            assertThat(definition.isReadOnly()).isFalse();
        });
    }

    private CannotAcquireLockException lockFailure(String state,int code) {
        return new CannotAcquireLockException("synthetic registry lock failure",new SQLException("synthetic lock failure",state,code));
    }
}
