// SPDX-License-Identifier: Apache-2.0
//
// shop-messaging (ADR-0010 C-279 A): Spring Boot 3.5 app for the Redis, Kafka, JMS and Micrometer
// instrumentation. Redis through Spring Data Redis (Lettuce, the Boot default) and a plain Jedis
// pool, Kafka through KafkaTemplate and @KafkaListener (record and batch listeners), JMS through
// JmsTemplate, @JmsListener and a plain MessageListener on an embedded Artemis broker (in the app,
// no container), and application meters (Counter, Gauge, Timer, DistributionSummary). Redis and
// Kafka are external (SAMPLE_REDIS_HOST/PORT, SAMPLE_KAFKA_BOOTSTRAP; the agent-testing messaging
// suite starts pinned containers); without them those endpoints answer 503. Java 17, runs on 17
// and 21. Endpoints: README.md.

plugins { id("argos.sample-app") }

description = "Sample app: Redis (Lettuce, Jedis), Kafka, JMS (embedded Artemis), Micrometer."

sampleApp {
  javaRelease = 17
  runJdk = 17
  catalog = "none"
  bootJar("io.argos.sample.messaging.ShopMessagingApplication", libs.sample.boot3.loader)
  smoke {
    // Without Redis and Kafka: the embedded broker, the JMS listeners and the meters still run.
    variant("default") {
      expectRuntime("jmsBroker", "embedded")
      expectRuntime("redis", "off")
      expectRuntime("kafka", "off")
    }
    variant("jdk21") { runJdk = 21 }
  }
}

dependencies {
  implementation(platform(libs.sample.boot3.bom))
  implementation(project(":sample-apps:common"))
  implementation(libs.sample.starter.web)
  implementation(libs.sample.starter.actuator)
  implementation(libs.sample.starter.data.redis)
  implementation(libs.sample.jedis)
  implementation(libs.sample.spring.kafka)
  implementation(libs.sample.starter.artemis)
  implementation(libs.sample.artemis.jakarta.server)
}
