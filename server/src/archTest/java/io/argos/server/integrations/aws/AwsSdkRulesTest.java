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
 * through the SDK's credentials provider). Negative fixtures are class files generated with ASM;
 * each must violate its rule.
 */
@Tag("req:SEC-100")
class AwsSdkRulesTest {

  static final String ADAPTER = "io.argos.server.integrations.embedded.aws..";

  static final Set<String> CLIENTS =
      Set.of(
          "software.amazon.awssdk.services.cloudwatch.CloudWatchClient",
          "software.amazon.awssdk.services.rds.RdsClient",
          "software.amazon.awssdk.services.sts.StsClient");

  static final Set<String> ALLOWED =
      Set.of(
          "getMetricData",
          "describeDBInstances",
          "describeDBClusters",
          "describeEvents",
          "getCallerIdentity",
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

  /** {@code static Object reboot(RdsClient c) { return c.rebootDBInstance(null); }}. */
  private static JavaClasses write(Path dir, String internal, String rds) {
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
            "reboot",
            "(L" + rds + "RdsClient;)Ljava/lang/Object;",
            null,
            null);
    mv.visitCode();
    mv.visitVarInsn(Opcodes.ALOAD, 0);
    mv.visitInsn(Opcodes.ACONST_NULL);
    mv.visitMethodInsn(
        Opcodes.INVOKEINTERFACE,
        rds + "RdsClient",
        "rebootDBInstance",
        "(L" + rds + "model/RebootDbInstanceRequest;)L" + rds + "model/RebootDbInstanceResponse;",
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
