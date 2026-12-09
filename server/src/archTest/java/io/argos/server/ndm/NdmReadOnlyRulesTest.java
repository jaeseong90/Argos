/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaFieldAccess;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.domain.Source;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.EvaluationResult;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import io.argos.server.ndm.fixture.Snmp4jFixtures;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Read-only SNMP (SEC-121, docs/24 sections 2.4 and 13; T-SEC-116a, b):
 *
 * <ol>
 *   <li>No main class sends a SET: no call of {@code Session.set}/{@code Snmp.set}, no access of
 *       {@code PDU.SET}, and every {@code setType} of an SNMP4J PDU takes a constant that is not
 *       {@code PDU.SET} (javac inlines the constant, so the bytecode is read with ASM): the
 *       constant must be pushed right before the call, so a type chosen by a branch or a variable
 *       fails the rule.
 *   <li>{@code org.snmp4j} is used only below {@code io.argos.server.ndm.snmp4j}.
 * </ol>
 *
 * SNMP4J is a run-time (not a compile-time) dependency of this source set, so SNMP4J types are
 * named by string and the negative fixtures are class files generated with ASM ({@link
 * Snmp4jFixtures}); each must violate its rule. Test fixtures (the fake agent) and tests are not
 * main classes.
 */
@Tag("req:SEC-121")
@Tag("req:C-307")
class NdmReadOnlyRulesTest {

  /** The SNMP4J adapter packages. */
  static final String ADAPTER = "io.argos.server.ndm.snmp4j..";

  static final String SESSION = "org.snmp4j.Session";
  static final String PDU = "org.snmp4j.PDU";

  static final ArchRule NO_SET_CALLS =
      classes()
          .should(
              new ArchCondition<JavaClass>("never call Session.set or access PDU.SET") {
                @Override
                public void check(JavaClass type, ConditionEvents events) {
                  for (JavaMethodCall call : type.getMethodCallsFromSelf()) {
                    if (call.getName().equals("set")
                        && call.getTargetOwner().isAssignableTo(SESSION)) {
                      events.add(
                          SimpleConditionEvent.violated(
                              type, call.getDescription() + ": SNMP SET is never sent (SEC-121)"));
                    }
                  }
                  for (JavaFieldAccess access : type.getFieldAccessesFromSelf()) {
                    if (access.getTargetOwner().isAssignableTo(PDU)
                        && access.getName().equals("SET")) {
                      events.add(
                          SimpleConditionEvent.violated(
                              type, access.getDescription() + ": PDU.SET is never used (SEC-121)"));
                    }
                  }
                }
              })
          .because("Argos only reads devices (docs/24 principle 1, SEC-121)");

  static final ArchRule NO_SET_PDU_TYPE =
      classes()
          .should(
              new ArchCondition<JavaClass>(
                  "set SNMP4J PDU types only to constants other than SET") {
                @Override
                public void check(JavaClass type, ConditionEvents events) {
                  for (String problem : pduTypeProblems(type)) {
                    events.add(
                        SimpleConditionEvent.violated(type, type.getName() + ": " + problem));
                  }
                }
              })
          .because("a SET PDU must not exist in the server (SEC-121)");

  static final ArchRule SNMP4J_ONLY_IN_ADAPTER =
      noClasses()
          .that()
          .resideOutsideOfPackage(ADAPTER)
          .should()
          .dependOnClassesThat()
          .resideInAPackage("org.snmp4j..")
          .because("SNMP4J types stay in the adapter (docs/24 section 2.4, T-SEC-116b)");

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

  /** What is wrong with the {@code setType} calls of a class (from its bytecode). */
  static List<String> pduTypeProblems(JavaClass type) {
    Optional<Source> source = type.getSource();
    if (source.isEmpty()) {
      return List.of("no class file to check");
    }
    byte[] bytes;
    try (InputStream in = source.get().getUri().toURL().openStream()) {
      bytes = in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    int set = Snmp4jFixtures.pduSet();
    List<String> problems = new ArrayList<>();
    new ClassReader(bytes)
        .accept(
            new ClassVisitor(Opcodes.ASM9) {
              @Override
              public MethodVisitor visitMethod(
                  int access, String name, String descriptor, String signature, String[] ex) {
                return new SetTypeScanner(name, set, problems);
              }
            },
            ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    return problems;
  }

  /** Tracks the int constant pushed right before each {@code setType(int)} of an SNMP4J class. */
  private static final class SetTypeScanner extends MethodVisitor {
    private final String method;
    private final int set;
    private final List<String> problems;
    private @Nullable Integer lastConstant;

    SetTypeScanner(String method, int set, List<String> problems) {
      super(Opcodes.ASM9);
      this.method = method;
      this.set = set;
      this.problems = problems;
    }

    @Override
    public void visitInsn(int opcode) {
      lastConstant =
          opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5
              ? opcode - Opcodes.ICONST_0
              : null;
    }

    @Override
    public void visitIntInsn(int opcode, int operand) {
      lastConstant =
          opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH ? Integer.valueOf(operand) : null;
    }

    @Override
    public void visitLdcInsn(Object value) {
      lastConstant = value instanceof Integer i ? i : null;
    }

    @Override
    public void visitVarInsn(int opcode, int varIndex) {
      lastConstant = null;
    }

    @Override
    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
      lastConstant = null;
    }

    @Override
    public void visitTypeInsn(int opcode, String type) {
      lastConstant = null;
    }

    // A branch between the constant and the call (a conditional type) is not a constant.
    @Override
    public void visitJumpInsn(int opcode, Label label) {
      lastConstant = null;
    }

    @Override
    public void visitLabel(Label label) {
      lastConstant = null;
    }

    @Override
    public void visitMethodInsn(
        int opcode, String owner, String name, String descriptor, boolean isInterface) {
      if (owner.startsWith("org/snmp4j/") && name.equals("setType") && descriptor.equals("(I)V")) {
        Integer constant = lastConstant;
        if (constant == null) {
          problems.add(method + ": setType with a type that is not a constant");
        } else if (constant == set) {
          problems.add(method + ": setType(PDU.SET)");
        }
      }
      lastConstant = null;
    }
  }

  @Test
  @DisplayName(
      "T-SEC-116a no main class sends SNMP SET: no Session.set, no PDU.SET, PDU types are"
          + " constants other than SET")
  void readOnly() {
    JavaClasses classes = mainClasses();
    // Not vacuous: the adapter is there and sets GET, GETNEXT and GETBULK types.
    assertThat(classes.contain("io.argos.server.ndm.snmp4j.Snmp4jSession")).isTrue();
    NO_SET_CALLS.check(classes);
    // Only the adapter may depend on SNMP4J (rule 2), so the NDM packages hold every setType call.
    NO_SET_PDU_TYPE.check(
        classes.that(
            DescribedPredicate.describe(
                "are network device monitoring classes",
                (JavaClass c) -> c.getPackageName().startsWith("io.argos.server.ndm"))));
    assertThat(pduTypeProblems(classes.get("io.argos.server.ndm.snmp4j.Snmp4jSession"))).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SEC-116a negative fixtures: setType(PDU.SET), a computed type and Snmp.set violate;"
          + " constant GET and GETBULK pass")
  void readOnlyFixtures(@TempDir Path dir) {
    EvaluationResult r = NO_SET_PDU_TYPE.evaluate(Snmp4jFixtures.setTypeSet(dir.resolve("a")));
    assertThat(r.hasViolation()).isTrue();
    assertThat(r.getFailureReport().getDetails()).anyMatch(d -> d.contains("PDU.SET"));
    assertThat(
            NO_SET_PDU_TYPE.evaluate(Snmp4jFixtures.computedType(dir.resolve("b"))).hasViolation())
        .isTrue();
    EvaluationResult set = NO_SET_CALLS.evaluate(Snmp4jFixtures.snmpSetCall(dir.resolve("c")));
    assertThat(set.hasViolation()).isTrue();
    assertThat(set.getFailureReport().getDetails()).anyMatch(d -> d.contains("Snmp.set("));
    JavaClasses getOnly = Snmp4jFixtures.getOnly(dir.resolve("d"));
    assertThat(NO_SET_PDU_TYPE.evaluate(getOnly).hasViolation()).isFalse();
    assertThat(NO_SET_CALLS.evaluate(getOnly).hasViolation()).isFalse();
  }

  @Test
  @DisplayName("T-SEC-116b org.snmp4j is used only below io.argos.server.ndm.snmp4j")
  void adapterBoundary() {
    JavaClasses classes = mainClasses();
    SNMP4J_ONLY_IN_ADAPTER.check(classes);
    // Not vacuous: the adapter does depend on SNMP4J.
    assertThat(
            classes.get("io.argos.server.ndm.snmp4j.PollingSocket").getDirectDependenciesFromSelf())
        .anyMatch(d -> d.getTargetClass().getPackageName().startsWith("org.snmp4j"));
  }

  @Test
  @DisplayName("T-SEC-116b negative fixture: SNMP4J outside the adapter violates the boundary")
  void adapterBoundaryFixture(@TempDir Path dir) {
    EvaluationResult outside = SNMP4J_ONLY_IN_ADAPTER.evaluate(Snmp4jFixtures.outsideAdapter(dir));
    assertThat(outside.hasViolation()).isTrue();
    assertThat(outside.getFailureReport().getDetails()).anyMatch(d -> d.contains("org.snmp4j"));
  }
}
