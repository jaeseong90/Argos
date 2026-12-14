/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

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
 * T-SV-469 (docs/21 section 5.4, SEC-100): the AWS SDK stays in the adapter package {@code
 * io.argos.server.integrations.embedded.aws}, and the adapter calls only the read operations the
 * IAM policy example grants ({@code GetMetricData}, {@code DescribeDBInstances}, {@code
 * DescribeDBClusters}, {@code DescribeEvents}, {@code GetCallerIdentity}; {@code AssumeRole} only
 * through the SDK's credentials provider). T-SV-652 (docs/27 section 3.1.2, SEC-141): the AWS
 * account connection adds the EC2 and MSK read operations ({@code DescribeInstances}, {@code
 * DescribeInstanceStatus}, {@code ListClustersV2}, {@code DescribeClusterV2}, {@code ListNodes})
 * and CloudWatch {@code ListMetrics}, nothing else. Negative fixtures are class files generated
 * with ASM; each must violate its rule.
 */
@Tag("req:SEC-100")
@Tag("req:SEC-141")
class AwsSdkRulesTest {

  static final String ADAPTER = "io.argos.server.integrations.embedded.aws..";

  static final Set<String> CLIENTS =
      Set.of(
          "software.amazon.awssdk.services.cloudwatch.CloudWatchClient",
          "software.amazon.awssdk.services.rds.RdsClient",
          "software.amazon.awssdk.services.sts.StsClient",
          // The AWS account connection (docs/27 section 3.1, SEC-141).
          "software.amazon.awssdk.services.ec2.Ec2Client",
          "software.amazon.awssdk.services.kafka.KafkaClient");

  static final Set<String> ALLOWED =
      Set.of(
          "getMetricData",
          "describeDBInstances",
          "describeDBClusters",
          "describeEvents",
          "getCallerIdentity",
          // The AWS account connection (docs/27 section 3.1.2, SEC-141).
          "describeInstances",
          "describeInstanceStatus",
          "listClustersV2",
          "describeClusterV2",
          "listNodes",
          "listMetrics",
          "builder",
          "close",
          "serviceName",
          "serviceClientConfiguration");

  static final ArchRule SDK_ONLY_IN_ADAPTER =
      noClasses()
          .that()
          .resideOutsideOfPackage(ADAPTER)
          .should()
          .dependOnClassesThat()
          .resideInAPackage("software.amazon.awssdk..")
          .because("the AWS SDK stays in the adapter (docs/21 section 5.4)");

  static final ArchRule READ_ONLY_CALLS =
      classes()
          .should(
              new ArchCondition<JavaClass>("call only the read operations of the AWS clients") {
                @Override
                public void check(JavaClass type, ConditionEvents events) {
                  for (JavaMethodCall call : type.getMethodCallsFromSelf()) {
                    if (CLIENTS.contains(call.getTargetOwner().getName())
                        && !ALLOWED.contains(call.getName())) {
                      events.add(
                          SimpleConditionEvent.violated(
                              type,
                              call.getDescription()
                                  + ": only the read operations of the IAM policy example"));
                    }
                  }
                }
              })
          .because("Argos only reads CloudWatch and RDS (docs/21 section 5.4, SEC-100)");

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
      "T-SV-469a the AWS SDK is used only in integrations.embedded.aws and the adapter calls only"
          + " the read operations")
  void boundaryAndReadOnly() {
    JavaClasses classes = mainClasses();
    SDK_ONLY_IN_ADAPTER.check(classes);
    READ_ONLY_CALLS.check(classes);
    // Not vacuous: the adapter calls the clients.
    assertThat(
            classes
                .get("io.argos.server.integrations.embedded.aws.SdkAwsGateway")
                .getMethodCallsFromSelf())
        .anyMatch(c -> CLIENTS.contains(c.getTargetOwner().getName()))
        .anyMatch(c -> c.getName().equals("getMetricData"));
  }

  @Test
  @DisplayName(
      "T-SV-469b negative fixtures: the SDK outside the adapter and a write operation"
          + " (RdsClient.rebootDBInstance) violate")
  void fixtures(@TempDir Path dir) {
    String rds = "software/amazon/awssdk/services/rds/";
    JavaClasses outside =
        write(dir.resolve("a"), "io/argos/server/integrations/aws/fixture/SdkOutside", rds);
    EvaluationResult o = SDK_ONLY_IN_ADAPTER.evaluate(outside);
    assertThat(o.hasViolation()).isTrue();
    assertThat(o.getFailureReport().getDetails()).anyMatch(d -> d.contains("software.amazon"));
    JavaClasses write =
        write(dir.resolve("b"), "io/argos/server/integrations/embedded/aws/fixture/Reboot", rds);
    EvaluationResult w = READ_ONLY_CALLS.evaluate(write);
    assertThat(w.hasViolation()).isTrue();
    assertThat(w.getFailureReport().getDetails()).anyMatch(d -> d.contains("rebootDBInstance"));
    // The adapter fixture has no class outside the adapter: nothing to check is not a violation.
    assertThat(SDK_ONLY_IN_ADAPTER.allowEmptyShould(true).evaluate(write).hasViolation()).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-652 the account connection's EC2, MSK and CloudWatch calls are on the allowlist;"
          + " negative fixtures Ec2Client.terminateInstances, KafkaClient.deleteCluster and"
          + " CloudWatchClient.putMetricData violate")
  void accountConnectionReadOnly(@TempDir Path dir) {
    JavaClasses classes = mainClasses();
    READ_ONLY_CALLS.check(classes);
    // Not vacuous: the account adapter calls the EC2 and MSK clients.
    assertThat(
            classes
                .get("io.argos.server.integrations.embedded.aws.SdkAwsAccountGateway")
                .getMethodCallsFromSelf())
        .anyMatch(c -> c.getName().equals("describeInstanceStatus"))
        .anyMatch(c -> c.getName().equals("listClustersV2"))
        .anyMatch(c -> c.getName().equals("listNodes"))
        .anyMatch(c -> c.getName().equals("listMetrics"));
    String ec2 = "software/amazon/awssdk/services/ec2/";
    String kafka = "software/amazon/awssdk/services/kafka/";
    String cw = "software/amazon/awssdk/services/cloudwatch/";
    for (String[] f :
        new String[][] {
          {ec2 + "Ec2Client", "terminateInstances", ec2 + "model/TerminateInstances"},
          {kafka + "KafkaClient", "deleteCluster", kafka + "model/DeleteCluster"},
          {cw + "CloudWatchClient", "putMetricData", cw + "model/PutMetricData"}
        }) {
      JavaClasses write =
          write(
              dir.resolve(f[1]),
              "io/argos/server/integrations/embedded/aws/fixture/" + f[1],
              f[0],
              f[1],
              f[2]);
      EvaluationResult w = READ_ONLY_CALLS.evaluate(write);
      assertThat(w.hasViolation()).as(f[1]).isTrue();
      assertThat(w.getFailureReport().getDetails()).anyMatch(d -> d.contains(f[1]));
    }
  }

  /** {@code static Object reboot(RdsClient c) { return c.rebootDBInstance(null); }}. */
  private static JavaClasses write(Path dir, String internal, String rds) {
    return write(
        dir, internal, rds + "RdsClient", "rebootDBInstance", rds + "model/RebootDbInstance");
  }

  /**
   * {@code static Object call(<client> c) { return c.<method>(null); }} with request {@code
   * <model>Request} and response {@code <model>Response}.
   */
  private static JavaClasses write(
      Path dir, String internal, String client, String method, String model) {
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
            "(L" + client + ";)Ljava/lang/Object;",
            null,
            null);
    mv.visitCode();
    mv.visitVarInsn(Opcodes.ALOAD, 0);
    mv.visitInsn(Opcodes.ACONST_NULL);
    mv.visitMethodInsn(
        Opcodes.INVOKEINTERFACE,
        client,
        method,
        "(L" + model + "Request;)L" + model + "Response;",
        true);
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
