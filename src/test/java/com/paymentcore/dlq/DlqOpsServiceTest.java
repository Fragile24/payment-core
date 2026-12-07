package com.paymentcore.dlq;

import com.paymentcore.payment.event.MessagingProperties;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Envelope;
import com.rabbitmq.client.GetResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.ChannelCallback;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DlqOpsServiceTest {

	private static final MessagingProperties MESSAGING = new MessagingProperties("payment.events", "payment.events.dlx",
			"payment.created", "payment.created", "payment.status.changed", "payment.status.changed",
			"payment.projection");

	@Test
	@SuppressWarnings("unchecked")
	void liveRedriveNacksAndRequeuesMessageWhenTargetRouteCannotBeResolved() throws Exception {
		RabbitTemplate rabbitTemplate = mock(RabbitTemplate.class);
		Channel channel = mock(Channel.class);
		when(rabbitTemplate.execute(any(ChannelCallback.class)))
			.thenAnswer((invocation) -> ((ChannelCallback<?>) invocation.getArgument(0)).doInRabbit(channel));

		GetResponse unroutable = new GetResponse(new Envelope(7L, false, "payment.events.dlx", "payment.projection"),
				new AMQP.BasicProperties.Builder().headers(Map.of()).build(), "{}".getBytes(StandardCharsets.UTF_8), 0);
		when(channel.basicGet("payment.projection.dlq", false)).thenReturn(unroutable);

		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		DlqOpsService service = new DlqOpsService(mock(AmqpAdmin.class), rabbitTemplate, MESSAGING, registry);

		assertThatThrownBy(
				() -> service.redrive("payment.projection.dlq", 1, DlqOpsService.RedriveTarget.EXCHANGE, false))
			.isInstanceOf(DlqOpsService.OperationException.class);

		verify(channel).basicNack(7L, false, true);
		assertThat(registry.get("dlq.redrive")
			.tag("queue", "payment.projection.dlq")
			.tag("outcome", "failed")
			.counter()
			.count()).isEqualTo(1.0);
	}

	@Test
	@SuppressWarnings("unchecked")
	void dryRunRedriveNacksAndRequeuesMessageWhenTargetRouteCannotBeResolved() throws Exception {
		RabbitTemplate rabbitTemplate = mock(RabbitTemplate.class);
		Channel channel = mock(Channel.class);
		when(rabbitTemplate.execute(any(ChannelCallback.class)))
			.thenAnswer((invocation) -> ((ChannelCallback<?>) invocation.getArgument(0)).doInRabbit(channel));

		GetResponse unroutable = new GetResponse(new Envelope(11L, false, "payment.events.dlx", "payment.projection"),
				new AMQP.BasicProperties.Builder().headers(Map.of()).build(), "{}".getBytes(StandardCharsets.UTF_8), 0);
		when(channel.basicGet("payment.projection.dlq", false)).thenReturn(unroutable);

		DlqOpsService service = new DlqOpsService(mock(AmqpAdmin.class), rabbitTemplate, MESSAGING,
				new SimpleMeterRegistry());

		assertThatThrownBy(
				() -> service.redrive("payment.projection.dlq", 1, DlqOpsService.RedriveTarget.EXCHANGE, true))
			.isInstanceOf(DlqOpsService.OperationException.class);

		verify(channel).basicNack(11L, true, true);
	}

}
