// SPDX-License-Identifier: Apache-2.0
//
// shop-messaging (ADR-0010 C-279 A, C-281 (1), (2)): Spring Boot 3.5 app for the Redis, Kafka,
// JMS, Micrometer, MongoDB and RabbitMQ instrumentation. Redis through Spring Data Redis (Lettuce, the Boot default) and a plain Jedis
// pool, Kafka through KafkaTemplate and @KafkaListener (record and batch listeners), JMS through
// JmsTemplate, @JmsListener and a plain MessageListener on an embedded Artemis broker (in the app,
// no container), application meters (Counter, Gauge, Timer, DistributionSummary), MongoDB through
// Spring Data MongoDB's MongoTemplate (sync driver), and RabbitMQ through RabbitTemplate,
// @RabbitListener (record and batch listeners) and a plain MessageListener container. Redis, Kafka,
// MongoDB and RabbitMQ are external (SAMPLE_REDIS_HOST/PORT, SAMPLE_KAFKA_BOOTSTRAP,
// SAMPLE_MONGO_URI, SAMPLE_RABBIT_HOST/PORT; the agent-testing messaging suite starts pinned
// containers); without them those endpoints answer 503. Java 17, runs on 17 and 21. Endpoints:
// README.md.

plugins { id("argos.sample-app") }

description =
  "Sample app: Redis (Lettuce, Jedis), Kafka, JMS (embedded Artemis), Micrometer, MongoDB, RabbitMQ."

sampleApp {
  javaRelease = 17
  runJdk = 17
  catalog = "none"
  bootJar("io.argos.sample.messaging.ShopMessagingApplication", libs.sample.boot3.loader)
  smoke {
    // Without Redis, Kafka, MongoDB and RabbitMQ: the embedded broker, the JMS listeners and the
    // meters still run.
    variant("default") {
      expectRuntime("jmsBroker", "embedded")
      expectRuntime("redis", "off")
      expectRuntime("kafka", "off")
      expectRuntime("mongo", "off")
      expectRuntime("rabbit", "off")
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
  // MongoDB (sync driver 5.5.2 of the Boot 3.5 BOM) and RabbitMQ (Spring AMQP 3.2.12), C-281.
  implementation(libs.sample.spring.data.mongodb)
  implementation(libs.sample.mongodb.sync)
  implementation(libs.sample.starter.amqp)
}
