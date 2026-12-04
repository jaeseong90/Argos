/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.messaging;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.kafka.ConcurrentKafkaListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;

/**
 * The batch listener's container factory (its own class: a factory declared on the bean that
 * carries the {@code @KafkaListener} methods would be requested while that bean is created).
 */
@Configuration
public class KafkaConfig {

  /** The batch container factory, with the auto-configured consumer settings. */
  @Bean
  public ConcurrentKafkaListenerContainerFactory<Object, Object> batchFactory(
      ConcurrentKafkaListenerContainerFactoryConfigurer configurer,
      ConsumerFactory<Object, Object> consumerFactory,
      @Value("${spring.kafka.listener.auto-startup:false}") boolean autoStartup) {
    ConcurrentKafkaListenerContainerFactory<Object, Object> factory =
        new ConcurrentKafkaListenerContainerFactory<>();
    configurer.configure(factory, consumerFactory);
    factory.setBatchListener(true);
    factory.setAutoStartup(autoStartup);
    return factory;
  }
}
