package com.arte.ainew.spi.persistence;

import com.arte.ainew.common.execution.ExecutionOwners;
import com.arte.ainew.pojo.budget.BudgetReservation;
import com.arte.ainew.pojo.execution.Attempt;
import com.arte.ainew.pojo.execution.Invocation;
import com.arte.ainew.pojo.execution.InvocationBudgetState;
import com.arte.core.pojo.platform.ExecutionOwner;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 已授权归属内的有界批量快照；缺失与不属于当前用户的 ID 均不返回。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/10/13 22:22 ✾
 */
public interface ExecutionReadStore {
    record Snapshot(Invocation invocation, InvocationBudgetState budgetState) {
        public static Snapshot restore(ExecutionOwner owner, List<String> requested, Invocation invocation,
                                       Attempt attempt, BudgetReservation reservation) {
            String id = invocation.request().context().executionId();
            if (!ExecutionOwners.from(invocation.request().context()).equals(owner) || !requested.contains(id)) {
                throw new IllegalStateException("Invocation ownership mismatch");
            }
            if (invocation.activeAttemptId() == null) {
                return new Snapshot(invocation, InvocationBudgetState.NOT_RESERVED);
            }
            if (attempt == null || !attempt.attemptId().equals(invocation.activeAttemptId()) || !attempt.invocationId().equals(id)) {
                throw new IllegalStateException("Committed attempt is missing or mismatched");
            }
            if (attempt.budgetReservationId() == null) {
                return new Snapshot(invocation, InvocationBudgetState.NOT_RESERVED);
            }
            if (reservation == null || !reservation.reservationId().equals(attempt.budgetReservationId())
                    || !reservation.invocationId().equals(id) || !reservation.attemptId().equals(attempt.attemptId())) {
                throw new IllegalStateException("Committed reservation is missing or mismatched");
            }
            return new Snapshot(invocation, InvocationBudgetState.valueOf(reservation.state().name()));
        }
    }

    Mono<List<Snapshot>> snapshots(ExecutionOwner owner, List<String> invocationIds);
}
