/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.messaging;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * shop-messaging (ADR-0010 C-279 A): Redis through Spring Data Redis (Lettuce) and a Jedis pool,
 * Kafka through {@code KafkaTemplate} and {@code @KafkaListener} (record and batch listeners), JMS
 * through {@code JmsTemplate}, {@code @JmsListener} and a plain {@code MessageListener} on an
 * embedded Artemis broker, and application meters (Micrometer). Endpoints: README.md.
 */
@SpringBootApplication
public class ShopMessagingApplication {

  /** Name used when build-info.properties is missing (IDE runs). */
  public static final String APP_NAME = "shop-messaging";

  public static void main(String[] args) {
    SpringApplication.run(ShopMessagingApplication.class, args);
  }
}
