/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.fixture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Negative fixtures of {@code NdmReadOnlyRulesTest} (T-SEC-116), generated as class files: SNMP4J
 * is only on this source set's run-time class path, so code that calls it cannot be compiled here.
 * Each fixture is one class in {@code io.argos.server.ndm.fixture} (outside the adapter) written to
 * a directory and imported from there.
 */
public final class Snmp4jFixtures {

  private static final String PDU = "org/snmp4j/PDU";

  private Snmp4jFixtures() {}

  /** The value of {@code org.snmp4j.PDU.SET}, read at run time. */
  public static int pduSet() {
    return pduConstant("SET");
  }

  private static int pduConstant(String name) {
    try {
      return Class.forName("org.snmp4j.PDU").getField(name).getInt(null);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("SNMP4J is not on the class path", e);
    }
  }

  /** {@code PDU make() { PDU p = new PDU(); p.setType(PDU.SET); return p; }} */
  public static JavaClasses setTypeSet(Path dir) {
    return write(dir, "SetTypePdu", cw -> makePdu(cw, "make", pduSet()));
  }

  /** {@code PDU make(int t) { PDU p = new PDU(); p.setType(t); return p; }} */
  public static JavaClasses computedType(Path dir) {
    return write(
        dir,
        "ComputedTypePdu",
        cw -> {
          MethodVisitor mv =
              cw.visitMethod(
                  Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "make", "(I)L" + PDU + ";", null, null);
          mv.visitCode();
          newPdu(mv);
          mv.visitVarInsn(Opcodes.ASTORE, 1);
          mv.visitVarInsn(Opcodes.ALOAD, 1);
          mv.visitVarInsn(Opcodes.ILOAD, 0);
          mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, PDU, "setType", "(I)V", false);
          mv.visitVarInsn(Opcodes.ALOAD, 1);
          mv.visitInsn(Opcodes.ARETURN);
          mv.visitMaxs(0, 0);
          mv.visitEnd();
        });
  }

  /** {@code void send(Snmp s, PDU p, Target t) { s.set(p, t); }} */
  public static JavaClasses snmpSetCall(Path dir) {
    return write(
        dir,
        "SnmpSetCall",
        cw -> {
          MethodVisitor mv =
              cw.visitMethod(
                  Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                  "send",
                  "(Lorg/snmp4j/Snmp;L" + PDU + ";Lorg/snmp4j/Target;)V",
                  null,
                  null);
          mv.visitCode();
          mv.visitVarInsn(Opcodes.ALOAD, 0);
          mv.visitVarInsn(Opcodes.ALOAD, 1);
          mv.visitVarInsn(Opcodes.ALOAD, 2);
          mv.visitMethodInsn(
              Opcodes.INVOKEVIRTUAL,
              "org/snmp4j/Snmp",
              "set",
              "(L" + PDU + ";Lorg/snmp4j/Target;)Lorg/snmp4j/event/ResponseEvent;",
              false);
          mv.visitInsn(Opcodes.POP);
          mv.visitInsn(Opcodes.RETURN);
          mv.visitMaxs(0, 0);
          mv.visitEnd();
        });
  }

  /** Positive fixture: constant GET and GETBULK types. */
  public static JavaClasses getOnly(Path dir) {
    return write(
        dir,
        "GetOnlyPdu",
        cw -> {
          makePdu(cw, "get", pduConstant("GET"));
          makePdu(cw, "bulk", pduConstant("GETBULK"));
        });
  }

  /** {@code OID sysUpTime() { return new OID("1.3.6.1.2.1.1.3.0"); }} outside the adapter. */
  public static JavaClasses outsideAdapter(Path dir) {
    return write(
        dir,
        "Snmp4jOutsideAdapter",
        cw -> {
          MethodVisitor mv =
              cw.visitMethod(
                  Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                  "sysUpTime",
                  "()Lorg/snmp4j/smi/OID;",
                  null,
                  null);
          mv.visitCode();
          mv.visitTypeInsn(Opcodes.NEW, "org/snmp4j/smi/OID");
          mv.visitInsn(Opcodes.DUP);
          mv.visitLdcInsn("1.3.6.1.2.1.1.3.0");
          mv.visitMethodInsn(
              Opcodes.INVOKESPECIAL,
              "org/snmp4j/smi/OID",
              "<init>",
              "(Ljava/lang/String;)V",
              false);
          mv.visitInsn(Opcodes.ARETURN);
          mv.visitMaxs(0, 0);
          mv.visitEnd();
        });
  }

  private static void makePdu(ClassWriter cw, String name, int type) {
    MethodVisitor mv =
        cw.visitMethod(
            Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, name, "()L" + PDU + ";", null, null);
    mv.visitCode();
    newPdu(mv);
    mv.visitVarInsn(Opcodes.ASTORE, 0);
    mv.visitVarInsn(Opcodes.ALOAD, 0);
    mv.visitIntInsn(Opcodes.BIPUSH, type);
    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, PDU, "setType", "(I)V", false);
    mv.visitVarInsn(Opcodes.ALOAD, 0);
    mv.visitInsn(Opcodes.ARETURN);
    mv.visitMaxs(0, 0);
    mv.visitEnd();
  }

  private static void newPdu(MethodVisitor mv) {
    mv.visitTypeInsn(Opcodes.NEW, PDU);
    mv.visitInsn(Opcodes.DUP);
    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, PDU, "<init>", "()V", false);
  }

  private interface Body {
    void write(ClassWriter cw);
  }

  private static JavaClasses write(Path dir, String simpleName, Body body) {
    String internal = "io/argos/server/ndm/fixture/" + simpleName;
    ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    cw.visit(
        Opcodes.V17,
        Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL,
        internal,
        null,
        "java/lang/Object",
        null);
    body.write(cw);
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
