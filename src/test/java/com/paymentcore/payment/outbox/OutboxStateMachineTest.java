package com.paymentcore.payment.outbox;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OutboxStateMachineTest {

	@Test
	void allowsOnlyDeclaredOutboxTransitions() {
		assertThat(OutboxStateMachine.canTransition(OutboxStatus.PENDING, OutboxStatus.PUBLISHED)).isTrue();
		assertThat(OutboxStateMachine.canTransition(OutboxStatus.PENDING, OutboxStatus.PENDING)).isTrue();
		assertThat(OutboxStateMachine.canTransition(OutboxStatus.PENDING, OutboxStatus.FAILED)).isTrue();
		assertThat(OutboxStateMachine.canTransition(OutboxStatus.FAILED, OutboxStatus.PENDING)).isTrue();

		assertThat(OutboxStateMachine.canTransition(OutboxStatus.PUBLISHED, OutboxStatus.PENDING)).isFalse();
		assertThat(OutboxStateMachine.canTransition(OutboxStatus.PUBLISHED, OutboxStatus.FAILED)).isFalse();
		assertThat(OutboxStateMachine.canTransition(OutboxStatus.FAILED, OutboxStatus.PUBLISHED)).isFalse();

		assertThat(OutboxStateMachine.canReplay(OutboxStatus.FAILED)).isTrue();
		assertThat(OutboxStateMachine.canReplay(OutboxStatus.PENDING)).isFalse();
		assertThat(OutboxStateMachine.canReplay(OutboxStatus.PUBLISHED)).isFalse();
	}

	@Test
	void movesToFailedOnlyAfterAttemptsAreExhausted() {
		assertThat(OutboxStateMachine.afterFailure(1, 3)).isEqualTo(OutboxStatus.PENDING);
		assertThat(OutboxStateMachine.afterFailure(2, 3)).isEqualTo(OutboxStatus.PENDING);
		assertThat(OutboxStateMachine.afterFailure(3, 3)).isEqualTo(OutboxStatus.FAILED);
		assertThat(OutboxStateMachine.afterFailure(4, 3)).isEqualTo(OutboxStatus.FAILED);
	}

	@Test
	void replayResetsFailedEventAndRejectsNonFailedStates() {
		OutboxEvent failed = OutboxEvent.pending("PAYMENT", UUID.randomUUID(), "PAYMENT_CREATED", "payment.events",
				"payment.created", "{}");
		failed.recordFailure("broker down", 1, Duration.ofSeconds(10));
		assertThat(failed.getStatus()).isEqualTo(OutboxStatus.FAILED);
		assertThat(failed.getAttempts()).isEqualTo(1);
		assertThat(failed.getLastError()).isEqualTo("broker down");

		failed.replay();

		assertThat(failed.getStatus()).isEqualTo(OutboxStatus.PENDING);
		assertThat(failed.getAttempts()).isZero();
		assertThat(failed.getLastError()).isNull();
		assertThat(failed.getNextAttemptAt()).isNotNull();

		assertThatThrownBy(failed::replay).isInstanceOf(OutboxStateException.class)
			.satisfies((ex) -> {
				OutboxStateException stateEx = (OutboxStateException) ex;
				assertThat(stateEx.getCurrentStatus()).isEqualTo(OutboxStatus.PENDING);
				assertThat(stateEx.getTargetStatus()).isEqualTo(OutboxStatus.PENDING);
			});

		failed.markPublished();
		assertThatThrownBy(failed::replay).isInstanceOf(OutboxStateException.class)
			.satisfies((ex) -> {
				OutboxStateException stateEx = (OutboxStateException) ex;
				assertThat(stateEx.getCurrentStatus()).isEqualTo(OutboxStatus.PUBLISHED);
				assertThat(stateEx.getTargetStatus()).isEqualTo(OutboxStatus.PENDING);
			});
	}

}
