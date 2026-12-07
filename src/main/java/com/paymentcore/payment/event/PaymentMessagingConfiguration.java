package com.paymentcore.payment.event;

import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.ExchangeBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

@Configuration
public class PaymentMessagingConfiguration {

	private static final String DEAD_LETTER_QUEUE_SUFFIX = ".dlq";

	public static String deadLetterQueueName(String sourceQueue) {
		return sourceQueue + DEAD_LETTER_QUEUE_SUFFIX;
	}

	@Bean
	TopicExchange paymentEventsExchange(MessagingProperties properties) {
		return ExchangeBuilder.topicExchange(properties.exchange()).durable(true).build();
	}

	@Bean
	TopicExchange paymentDeadLetterExchange(MessagingProperties properties) {
		return ExchangeBuilder.topicExchange(properties.deadLetterExchange()).durable(true).build();
	}

	@Bean
	Declarables paymentTopology(MessagingProperties properties, TopicExchange paymentEventsExchange,
			TopicExchange paymentDeadLetterExchange) {
		List<Declarable> topology = new ArrayList<>();
		topology.addAll(durableQueueWithDeadLetter(properties.createdQueue(), paymentEventsExchange,
				paymentDeadLetterExchange, properties.createdRoutingKey()));
		topology.addAll(durableQueueWithDeadLetter(properties.statusChangedQueue(), paymentEventsExchange,
				paymentDeadLetterExchange, properties.statusChangedRoutingKey()));
		topology.addAll(durableQueueWithDeadLetter(properties.projectionQueue(), paymentEventsExchange,
				paymentDeadLetterExchange, properties.createdRoutingKey(), properties.statusChangedRoutingKey()));
		return new Declarables(topology);
	}

	private static List<Declarable> durableQueueWithDeadLetter(String queueName, TopicExchange eventsExchange,
			TopicExchange deadLetterExchange, String... routingKeys) {
		Queue primaryQueue = QueueBuilder.durable(queueName)
			.deadLetterExchange(deadLetterExchange.getName())
			.deadLetterRoutingKey(queueName)
			.build();
		Queue deadLetterQueue = QueueBuilder.durable(deadLetterQueueName(queueName)).build();

		List<Declarable> declarables = new ArrayList<>();
		declarables.add(primaryQueue);
		declarables.add(deadLetterQueue);
		for (String routingKey : routingKeys) {
			declarables.add(BindingBuilder.bind(primaryQueue).to(eventsExchange).with(routingKey));
		}
		declarables.add(BindingBuilder.bind(deadLetterQueue).to(deadLetterExchange).with(queueName));
		return declarables;
	}

}
