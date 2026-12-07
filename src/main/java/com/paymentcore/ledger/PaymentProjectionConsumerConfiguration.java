package com.paymentcore.ledger;

import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.retry.RejectAndDontRequeueRecoverer;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class PaymentProjectionConsumerConfiguration {

	private static final int CONCURRENT_CONSUMERS = 1;

	private static final int MAX_CONCURRENT_CONSUMERS = 4;

	private static final int PREFETCH_COUNT = 20;

	private static final int MAX_RETRIES = 2;

	private static final long INITIAL_BACKOFF_MS = 500;

	private static final double BACKOFF_MULTIPLIER = 2.0;

	private static final long MAX_BACKOFF_MS = 5000;

	@Bean
	SimpleRabbitListenerContainerFactory ledgerListenerContainerFactory(ConnectionFactory connectionFactory,
			MessageConverter messageConverter) {
		SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
		factory.setConnectionFactory(connectionFactory);
		factory.setMessageConverter(messageConverter);
		factory.setDefaultRequeueRejected(false);
		factory.setConcurrentConsumers(CONCURRENT_CONSUMERS);
		factory.setMaxConcurrentConsumers(MAX_CONCURRENT_CONSUMERS);
		factory.setPrefetchCount(PREFETCH_COUNT);
		factory.setAdviceChain(RetryInterceptorBuilder.stateless()
			.maxRetries(MAX_RETRIES)
			.backOffOptions(INITIAL_BACKOFF_MS, BACKOFF_MULTIPLIER, MAX_BACKOFF_MS)
			.recoverer(new RejectAndDontRequeueRecoverer())
			.build());
		return factory;
	}

	@Bean
	MessageConverter jsonMessageConverter() {
		return new JacksonJsonMessageConverter();
	}

}
