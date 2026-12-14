/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.EvaluationResult;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * T-SV-630 (docs/27 section 3.2, SEC-140): the Kafka client stays in {@code
 * io.argos.server.integrations.embedded.kafka.client}; no class creates or names a consumer,
 * producer, share consumer or Streams client (the collector never reads or writes records); the
 * client package calls only the read operations of the Admin API (no offset, record, group, topic
 * or configuration change). Negative fixtures are class files generated with ASM; each must violate
 * its rule.
 */
@Tag("req:SEC-140")
class KafkaClientRulesTest {

  static final String CLIENT = "io.argos.server.integrations.embedded.kafka.client..";

  /** The Admin types whose calls are checked. */
  static final Set<String> ADMIN_TYPES =
      Set.of(
          "org.apache.kafka.clients.admin.Admin",
          "org.apache.kafka.clients.admin.AdminClient",
          "org.apache.kafka.clients.admin.KafkaAdminClient",
          "org.apache.kafka.clients.admin.ForwardingAdmin");

  /** The read operations of docs/27 section 3.2.2 (and creating and closing the client). */
  static final Set<String> ALLOWED_ADMIN_CALLS =
      Set.of(
          "create",
          "close",
          "describeCluster",
          "listTopics",
          "describeTopics",
          "listOffsets",
          "listGroups",
          "listConsumerGroupOffsets",
          "describeConsumerGroups",
          "describeConfigs");

  /** Clients that read or write records. */
  static final Set<String> RECORD_CLIENTS =
      Set.of(
          "org.apache.kafka.clients.consumer.Consumer",
          "org.apache.kafka.clients.consumer.KafkaConsumer",
          "org.apache.kafka.clients.consumer.MockConsumer",
          "org.apache.kafka.clients.consumer.ShareConsumer",
          "org.apache.kafka.clients.consumer.KafkaShareConsumer",
          "org.apache.kafka.clients.producer.Producer",
          "org.apache.kafka.clients.producer.KafkaProducer",
          "org.apache.kafka.clients.producer.MockProducer");

  static final ArchRule KAFKA_ONLY_IN_CLIENT =
      noClasses()
          .that()
          .resideOutsideOfPackage(CLIENT)
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage("org.apache.kafka..", "software.amazon.msk..")
          .because(
              "the Kafka client stays in integrations.embedded.kafka.client (docs/27 section 3.2,"
                  + " SEC-140)");

  static final ArchRule NO_RECORD_CLIENTS =
      noClasses()
          .should()
          .dependOnClassesThat(
              DescribedPredicate.describe(
                  "are Kafka consumers, producers or Streams",
                  (JavaClass c) ->
                      RECORD_CLIENTS.contains(c.getName())
                          || c.getPackageName().startsWith("org.apache.kafka.streams")
                          || c.getPackageName().startsWith("org.apache.kafka.clients.producer")))
          .because("the collector never reads or writes records (SEC-140)");

  static final ArchRule ADMIN_READ_ONLY =
      classes()
          .should(
              new ArchCondition<JavaClass>("call only the read operations of the Kafka Admin API") {
                @Override
                public void check(JavaClass type, ConditionEvents events) {
                  for (JavaMethodCall call : type.getMethodCallsFromSelf()) {
                    if (ADMIN_TYPES.contains(call.getTargetOwner().getName())
                        && !ALLOWED_ADMIN_CALLS.contains(call.getName())) {
                      events.add(
                          SimpleConditionEvent.violated(
                              type,
                              call.getDescription()
                                  + ": only the read operations of docs/27 section 3.2.2"));
                    }
                  }
                }
              })
          .because("Argos never changes offsets, records, groups, topics or configs (SEC-140)");

  private static JavaClasses mainClasses() {
    return new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .withImportOption(
            location ->
                !location.contains("/archTest/")
                    && !location.contains("/testFixtures/")
                    && !location.contains("test-fixtures"))
        .importPackages("io.argos.server");
  }

  @Test
  @DisplayName(
      "T-SV-630a the Kafka client is used only in integrations.embedded.kafka.client, no class"
          + " names a consumer, producer or Streams client, and only the read Admin operations are"
          + " called")
  void boundaryAndReadOnly() {
    JavaClasses classes = mainClasses();
    KAFKA_ONLY_IN_CLIENT.check(classes);
    NO_RECORD_CLIENTS.check(classes);
    ADMIN_READ_ONLY.check(classes);
    // Not vacuous: the client package calls the Admin API.
    assertThat(
            classes
                .get("io.argos.server.integrations.embedded.kafka.client.ClientKafkaAdmin")
                .getMethodCallsFromSelf())
        .anyMatch(c -> ADMIN_TYPES.contains(c.getTargetOwner().getName()))
        .anyMatch(c -> c.getName().equals("listConsumerGroupOffsets"))
        .anyMatch(c -> c.getName().equals("listOffsets"));
  }

  @Test
  @DisplayName(
      "T-SV-630b negative fixtures: the Admin API outside the client package, a write operation"
          + " (Admin.alterConsumerGroupOffsets, Admin.deleteRecords) and a KafkaConsumer violate")
  void fixtures(@TempDir Path dir) {
    String admin = "org/apache/kafka/clients/admin/Admin";
    JavaClasses outside =
        write(
            dir.resolve("a"),
            "io/argos/server/integrations/kafka/fixture/AdminOutside",
            admin,
            "describeCluster",
            "()Lorg/apache/kafka/clients/admin/DescribeClusterResult;");
    EvaluationResult o = KAFKA_ONLY_IN_CLIENT.evaluate(outside);
    assertThat(o.hasViolation()).isTrue();
    assertThat(o.getFailureReport().getDetails()).anyMatch(d -> d.contains("org.apache.kafka"));
    JavaClasses alter =
        write(
            dir.resolve("b"),
            "io/argos/server/integrations/embedded/kafka/client/fixture/Alter",
            admin,
            "alterConsumerGroupOffsets",
            "(Ljava/lang/String;Ljava/util/Map;)"
                + "Lorg/apache/kafka/clients/admin/AlterConsumerGroupOffsetsResult;");
    EvaluationResult a = ADMIN_READ_ONLY.evaluate(alter);
    assertThat(a.hasViolation()).isTrue();
    assertThat(a.getFailureReport().getDetails())
        .anyMatch(d -> d.contains("alterConsumerGroupOffsets"));
    JavaClasses delete =
        write(
            dir.resolve("c"),
            "io/argos/server/integrations/embedded/kafka/client/fixture/Delete",
            admin,
            "deleteRecords",
            "(Ljava/util/Map;)Lorg/apache/kafka/clients/admin/DeleteRecordsResult;");
    assertThat(ADMIN_READ_ONLY.evaluate(delete).hasViolation()).isTrue();
    JavaClasses consumer =
        write(
            dir.resolve("d"),
            "io/argos/server/integrations/embedded/kafka/client/fixture/Consume",
            "org/apache/kafka/clients/consumer/KafkaConsumer",
            "poll",
            "(Ljava/time/Duration;)Lorg/apache/kafka/clients/consumer/ConsumerRecords;");
    EvaluationResult c = NO_RECORD_CLIENTS.evaluate(consumer);
    assertThat(c.hasViolation()).isTrue();
    assertThat(c.getFailureReport().getDetails()).anyMatch(d -> d.contains("KafkaConsumer"));
    // The read call inside the client package passes every rule.
    JavaClasses read =
        write(
            dir.resolve("e"),
            "io/argos/server/integrations/embedded/kafka/client/fixture/Read",
            admin,
            "describeCluster",
            "()Lorg/apache/kafka/clients/admin/DescribeClusterResult;");
    assertThat(ADMIN_READ_ONLY.evaluate(read).hasViolation()).isFalse();
    assertThat(NO_RECORD_CLIENTS.evaluate(read).hasViolation()).isFalse();
    assertThat(KAFKA_ONLY_IN_CLIENT.allowEmptyShould(true).evaluate(read).hasViolation()).isFalse();
  }

  /** {@code static Object call(<owner> o) { return o.<method>(...nulls); }}. */
  private static JavaClasses write(
      Path dir, String internal, String owner, String method, String descriptor) {
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    cw.visit(
        Opcodes.V17,
        Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
        internal,
        null,
        "java/lang/Object",
        null);
    MethodVisitor mv =
        cw.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
            "call",
            "(L" + owner + ";)Ljava/lang/Object;",
            null,
            null);
    mv.visitCode();
    mv.visitVarInsn(Opcodes.ALOAD, 0);
    int args = org.objectweb.asm.Type.getArgumentTypes(descriptor).length;
    for (int i = 0; i < args; i++) {
      mv.visitInsn(Opcodes.ACONST_NULL);
    }
    boolean isInterface = owner.endsWith("/Admin");
    mv.visitMethodInsn(
        isInterface ? Opcodes.INVOKEINTERFACE : Opcodes.INVOKEVIRTUAL,
        owner,
        method,
        descriptor,
        isInterface);
    mv.visitInsn(Opcodes.ARETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
    cw.visitEnd();
    try {
      Path file = dir.resolve(internal + ".class");
      Files.createDirectories(file.getParent());
      Files.write(file, cw.toByteArray());
      return new ClassFileImporter().importPath(dir);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
