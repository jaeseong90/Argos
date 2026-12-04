/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.messaging;

import example.messaging.RabbitAuditListener;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The RabbitMQ declarations of shop-messaging (ADR-0010 C-281 (2)), declared when the first
 * connection opens: the queues of {@link RabbitListeners}, the direct exchange {@value
 * RabbitListeners#EVENTS} bound to {@value RabbitListeners#AUDIT} with the routing key {@value
 * RabbitListeners#AUDIT_KEY}, the batch container factory, and the container of the plain {@code
 * MessageListener} ({@link RabbitAuditListener}). Its own class: a factory declared on the bean
 * that carries the {@code @RabbitListener} methods would be requested while that bean is created.
 */
@Configuration
public class RabbitConfig {

  @Bean
  public Queue ordersQueue() {
    return new Queue(RabbitListeners.ORDERS, false);
  }

  @Bean
  public Queue ordersBatchQueue() {
    return new Queue(RabbitListeners.ORDERS_BATCH, false);
  }

  @Bean
  public Queue auditQueue() {
    return new Queue(RabbitListeners.AUDIT, false);
  }

  @Bean
  public DirectExchange eventsExchange() {
    return new DirectExchange(RabbitListeners.EVENTS, false, false);
  }

  @Bean
  public Binding auditBinding() {
    return BindingBuilder.bind(auditQueue()).to(eventsExchange()).with(RabbitListeners.AUDIT_KEY);
  }

  /** The batch container factory: consumer-side batches of up to 5 messages. */
  @Bean
  public SimpleRabbitListenerContainerFactory rabbitBatchFactory(
      SimpleRabbitListenerContainerFactoryConfigurer configurer,
      ConnectionFactory connectionFactory,
      @Value("${spring.rabbitmq.listener.simple.auto-startup:false}") boolean autoStartup) {
    SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
    configurer.configure(factory, connectionFactory);
    factory.setBatchListener(true);
    factory.setConsumerBatchEnabled(true);
    factory.setBatchSize(5);
    factory.setReceiveTimeout(1_000L);
    factory.setAutoStartup(autoStartup);
    return factory;
  }

  /** The plain listener's container (no Spring adapter between the container and it). */
  @Bean
  public SimpleMessageListenerContainer rabbitAuditContainer(
      ConnectionFactory connectionFactory,
      Received received,
      @Value("${spring.rabbitmq.listener.simple.auto-startup:false}") boolean autoStartup) {
    SimpleMessageListenerContainer container =
        new SimpleMessageListenerContainer(connectionFactory);
    container.setQueueNames(RabbitListeners.AUDIT);
    container.setMessageListener(
        new RabbitAuditListener(
            (count, traceparent) ->
                received.record("rabbitmq:" + RabbitListeners.AUDIT, count, traceparent)));
    container.setAutoStartup(autoStartup);
    return container;
  }
}
