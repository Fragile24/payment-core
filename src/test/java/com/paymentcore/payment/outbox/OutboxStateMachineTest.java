package com.paymentcore.payment.outbox;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OutboxStateMachineTest {

	@Test
	void allowsOnlyDeclaredOutboxTransitions() {
		assertThat(OutboxEvent.canTransition(OutboxStatus.PENDING, OutboxStatus.PUBLISHED)).isTrue();
		assertThat(OutboxEvent.canTransition(OutboxStatus.PENDING, OutboxStatus.PENDING)).isTrue();
		assertThat(OutboxEvent.canTransition(OutboxStatus.PENDING, OutboxStatus.FAILED)).isTrue();
		assertThat(OutboxEvent.canTransition(OutboxStatus.FAILED, OutboxStatus.PENDING)).isTrue();

		assertThat(OutboxEvent.canTransition(OutboxStatus.PUBLISHED, OutboxStatus.PENDING)).isFalse();
		assertThat(OutboxEvent.canTransition(OutboxStatus.PUBLISHED, OutboxStatus.FAILED)).isFalse();
		assertThat(OutboxEvent.canTransition(OutboxStatus.FAILED, OutboxStatus.PUBLISHED)).isFalse();

		assertThat(OutboxEvent.canReplay(OutboxStatus.FAILED)).isTrue();
		assertThat(OutboxEvent.canReplay(OutboxStatus.PENDING)).isFalse();
		assertThat(OutboxEvent.canReplay(OutboxStatus.PUBLISHED)).isFalse();
	}

	@Test
	void movesToFailedOnlyAfterAttemptsAreExhausted() {
		assertThat(OutboxEvent.afterFailure(1, 3)).isEqualTo(OutboxStatus.PENDING);
		assertThat(OutboxEvent.afterFailure(2, 3)).isEqualTo(OutboxStatus.PENDING);
		assertThat(OutboxEvent.afterFailure(3, 3)).isEqualTo(OutboxStatus.FAILED);
		assertThat(OutboxEvent.afterFailure(4, 3)).isEqualTo(OutboxStatus.FAILED);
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

		assertThatThrownBy(failed::replay).isInstanceOf(OutboxEvent.StateException.class)
			.satisfies((ex) -> {
				OutboxEvent.StateException stateEx = (OutboxEvent.StateException) ex;
				assertThat(stateEx.getCurrentStatus()).isEqualTo(OutboxStatus.PENDING);
				assertThat(stateEx.getTargetStatus()).isEqualTo(OutboxStatus.PENDING);
			});

		failed.markPublished();
		assertThatThrownBy(failed::replay).isInstanceOf(OutboxEvent.StateException.class)
			.satisfies((ex) -> {
				OutboxEvent.StateException stateEx = (OutboxEvent.StateException) ex;
				assertThat(stateEx.getCurrentStatus()).isEqualTo(OutboxStatus.PUBLISHED);
				assertThat(stateEx.getTargetStatus()).isEqualTo(OutboxStatus.PENDING);
			});
	}

}
