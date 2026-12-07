package com.paymentcore.payment.outbox;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboxOpsServiceTest {

	@Test
	void replayFailedUsesSingleAtomicUpdateReturningWithSkewSafeDueTimestamp() {
		OutboxEventRepository repository = mock(OutboxEventRepository.class);
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);
		OutboxPublishMetrics metrics = new OutboxPublishMetrics(new SimpleMeterRegistry());

		UUID first = UUID.randomUUID();
		UUID second = UUID.randomUUID();
		when(jdbc.queryForList(anyString(), eq(UUID.class), any(Timestamp.class), eq(25)))
			.thenReturn(List.of(first, second));

		OutboxOpsService service = new OutboxOpsService(repository, jdbc, eventPublisher, metrics);
		OutboxOpsService.BatchReplayResponse response = service.replayFailed(25);

		assertThat(response.replayedCount()).isEqualTo(2);
		assertThat(response.replayedIds()).containsExactly(first, second);

		ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
		verify(jdbc, times(1)).queryForList(sqlCaptor.capture(), eq(UUID.class), any(Timestamp.class), eq(25));
		assertThat(sqlCaptor.getValue()).contains("UPDATE outbox_events")
			.contains("LEAST(now(), ?)")
			.contains("FOR UPDATE SKIP LOCKED")
			.contains("RETURNING id");
		verify(repository, never()).findByIdForUpdate(any(UUID.class));
		verify(eventPublisher).publishEvent(new OutboxPublisher.Created(first));
		verify(eventPublisher).publishEvent(new OutboxPublisher.Created(second));
	}

	@Test
	void outboxPropertiesRejectNegativeRetryDelayAndSubMillisecondConfirmTimeout() {
		assertThatThrownBy(() -> new OutboxProperties(5, Duration.ofMillis(-1), Duration.ofSeconds(5), 1))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new OutboxProperties(5, Duration.ZERO, Duration.ofNanos(500_000), 1))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new OutboxProperties(5, Duration.ZERO, Duration.ZERO, 1))
			.isInstanceOf(IllegalArgumentException.class);
	}

}
