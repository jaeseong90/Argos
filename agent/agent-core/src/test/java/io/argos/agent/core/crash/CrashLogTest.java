/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.crash;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.agent.core.command.EnvMasker;
import io.argos.agent.core.config.AgentConfig;
import io.argos.proto.v1.CrashReport;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * JVM crash logs (ADR-0010 C-282 (2)): the section allow list with SEC-20 masking, the size cap,
 * the file search (pid, age, symbolic links, -XX:ErrorFile, at most 5) and the report task.
 */
@Tag("req:F-A38")
@Tag("req:SEC-20")
class CrashLogTest {

  private static final Pattern SENTINEL = Pattern.compile("ARGOS_SENTINEL_[A-Z0-9]+");

  private static String fixture(String name) throws IOException {
    try (InputStream in = CrashLogTest.class.getResourceAsStream("/crash/" + name)) {
      assertThat(in).as(name).isNotNull();
      int n;
      StringBuilder out = new StringBuilder();
      try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
        char[] chars = new char[8192];
        while ((n = reader.read(chars)) > 0) {
          out.append(chars, 0, n);
        }
      }
      return out.toString();
    }
  }

  private static HsErrFilter.Result filter(String text) throws IOException {
    return new HsErrFilter(EnvMasker.builtIn()).filter(new StringReader(text));
  }

  @Test
  @DisplayName(
      "T-AG-085g hs_err of JDK 17: only the allowed sections leave the agent; no sentinel of VM"
          + " arguments, java_command, environment variables, registers, top of stack, instructions,"
          + " event logs, thread list, dynamic libraries, meminfo or cpuinfo survives")
  void jdk17AllowList() throws IOException {
    String text = fixture("hs_err_pid4242.log");
    int planted = 0;
    java.util.regex.Matcher m = SENTINEL.matcher(text);
    while (m.find()) {
      planted++;
    }
    assertThat(planted).as("the fixture plants them").isGreaterThan(15);
    HsErrFilter.Result r = filter(text);
    String body = r.body();
    assertThat(SENTINEL.matcher(body).find()).as(body).isFalse();
    assertThat(r.summary()).startsWith("SIGSEGV (0xb) at pc=0x00007f3a2c1b4e50");
    assertThat(body)
        .contains("# Problematic frame:")
        .contains("# JRE version: OpenJDK Runtime Environment (17.0.9+9)")
        .contains("Command Line: -Xmx512m -Dspring.datasource.password=****(len=")
        .contains("--api.token=****(len=")
        .contains("Host: Intel(R) Xeon(R)")
        .contains("Current thread (0x00007f3a24012345):  JavaThread \"http-nio-8080-exec-1\"")
        .contains("Native frames:")
        .contains("C  [libnative.so+0x1234]  Java_com_example_Native_copy+0x44")
        .contains("Java frames:")
        .contains("j  com.example.shop.OrderService.place(Lcom/example/shop/Order;)V+42")
        .contains("siginfo: si_signo: 11 (SIGSEGV)")
        .contains("Heap:")
        .contains("garbage-first heap   total 262144K, used 123456K")
        .contains("VM Arguments:")
        .contains("jvm_args: -Xmx512m")
        .contains("java_command: com.example.shop.ShopApplication")
        .contains("session.secret=****(len=")
        .contains("java_class_path (initial): /srv/app/shop.jar")
        .contains("uname: Linux 5.15.0-91-generic")
        .contains("CPU: total 8")
        .contains("Memory: 4k page, physical 16222188k")
        .contains("vm_info: OpenJDK 64-Bit Server VM")
        .contains("END.");
    assertThat(body)
        .doesNotContain("Registers:")
        .doesNotContain("Top of Stack")
        .doesNotContain("Instructions:")
        .doesNotContain("Environment Variables")
        .doesNotContain("Dynamic libraries")
        .doesNotContain("Internal exceptions")
        .doesNotContain("Java Threads")
        .doesNotContain("[Global flags]")
        .doesNotContain("Signal Handlers")
        .doesNotContain("/proc/meminfo")
        .doesNotContain("JAVA_HOME");
    Calendar expected = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
    expected.clear();
    expected.set(2026, Calendar.DECEMBER, 3, 10, 15, 30);
    assertThat(r.crashTsMs()).isEqualTo(expected.getTimeInMillis());
    assertThat(r.truncated()).isFalse();
  }

  @Test
  @DisplayName(
      "T-AG-085h hs_err of JDK 8 (Windows): header, thread, heap, VM arguments and system lines"
          + " kept and masked; registers and environment dropped; time: without a zone is read in"
          + " the JVM's zone")
  void jdk8AllowList() throws IOException {
    HsErrFilter.Result r = filter(fixture("hs_err_jdk8.log"));
    String body = r.body();
    assertThat(SENTINEL.matcher(body).find()).as(body).isFalse();
    assertThat(r.summary()).startsWith("EXCEPTION_ACCESS_VIOLATION (0xc0000005)");
    assertThat(body)
        .contains("V  [jvm.dll+0x1b4e50]")
        .contains("j  com.example.Crash.main([Ljava/lang/String;)V+5")
        .contains("PSYoungGen      total 38400K")
        .contains("-Dapp.secret.key=****(len=")
        .contains("password=****(len=")
        .contains("OS: Windows 10.0")
        .contains("CPU:total 8")
        .contains("time: Thu Dec 03 10:15:30 2026")
        .doesNotContain("USERNAME")
        .doesNotContain("RAX=");
    Calendar local = Calendar.getInstance();
    local.clear();
    local.set(2026, Calendar.DECEMBER, 3, 10, 15, 30);
    assertThat(r.crashTsMs()).isEqualTo(local.getTimeInMillis());
  }

  @Test
  @DisplayName(
      "T-AG-085i the body is cut at 256 KiB (truncated), a line at 4,096 characters; an unknown"
          + " section or heading is dropped")
  void caps() throws IOException {
    StringBuilder text = new StringBuilder();
    text.append("#\n#  SIGSEGV (0xb) at pc=0x1, pid=1, tid=2\n#\n\n");
    text.append("---------------  T H R E A D  ---------------\n\nNative frames:\n");
    for (int i = 0; i < 20_000; i++) {
      text.append("C  [libx.so+0x")
          .append(Integer.toHexString(i))
          .append("]  frame_")
          .append(i)
          .append('\n');
    }
    text.append('\n');
    HsErrFilter.Result r = filter(text.toString());
    assertThat(HsErrFilter.utf8Length(r.body())).isLessThanOrEqualTo(HsErrFilter.MAX_BODY_BYTES);
    assertThat(r.truncated()).isTrue();

    StringBuilder longLine = new StringBuilder("#  ");
    for (int i = 0; i < 10_000; i++) {
      longLine.append('x');
    }
    HsErrFilter.Result cut =
        filter(longLine + "\n\n---------------  N E W S E C T I O N  ---------------\nOS: x\n");
    assertThat(cut.truncated()).isTrue();
    assertThat(cut.summary().length()).isLessThanOrEqualTo(1024);
    assertThat(cut.body()).doesNotContain("OS: x");
    assertThat(HsErrFilter.parseTime(" garbage ")).isZero();
  }

  private static Path write(Path dir, String name, long ageMs) throws IOException {
    Path file = dir.resolve(name);
    Files.write(file, fixture("hs_err_pid4242.log").getBytes(StandardCharsets.UTF_8));
    Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() - ageMs));
    return file;
  }

  @Test
  @DisplayName(
      "T-AG-085j the search: hs_err_pid*.log of the working directory, the tmpdir, the"
          + " -XX:ErrorFile directory (%p) and the configured paths; not the current pid, not older"
          + " than 7 days, never a symbolic link, newest 5")
  void search(@TempDir Path root) throws IOException {
    Path work = Files.createDirectory(root.resolve("work"));
    Path tmp = Files.createDirectory(root.resolve("tmp"));
    Path errors = Files.createDirectory(root.resolve("errors"));
    Path extra = Files.createDirectory(root.resolve("extra"));
    long hour = TimeUnit.HOURS.toMillis(1);
    write(work, "hs_err_pid100.log", hour);
    write(work, "hs_err_pid777.log", 0); // the current process
    write(work, "hs_err_pid101.log", TimeUnit.DAYS.toMillis(8)); // too old
    write(work, "not_a_crash.log", hour);
    write(tmp, "hs_err_pid102.log", 2 * hour);
    write(errors, "crash-103.txt", 3 * hour);
    write(extra, "hs_err_pid104.log", 4 * hour);
    write(extra, "hs_err_pid105.log", 5 * hour);
    write(extra, "hs_err_pid106.log", 6 * hour);
    try {
      Files.createSymbolicLink(
          work.resolve("hs_err_pid108.log"), extra.resolve("hs_err_pid104.log"));
    } catch (IOException | UnsupportedOperationException | SecurityException e) {
      // Windows without the privilege: the link case is covered where links can be made.
    }
    List<String> paths = new ArrayList<String>();
    paths.add(extra.toString());
    CrashLogScanner scanner =
        CrashLogScanner.of(
            errors.resolve("crash-%p.txt").toString(),
            work.toString(),
            tmp.toString(),
            paths,
            777,
            new HsErrFilter(EnvMasker.builtIn()));
    List<CrashReport> reports = scanner.scan(System.currentTimeMillis());
    assertThat(reports)
        .extracting(CrashReport::getFileName)
        .containsExactly(
            "hs_err_pid100.log",
            "hs_err_pid102.log",
            "crash-103.txt",
            "hs_err_pid104.log",
            "hs_err_pid105.log");
    CrashReport first = reports.get(0);
    assertThat(first.getPid()).isEqualTo(100);
    assertThat(first.getFileSize()).isEqualTo(Files.size(work.resolve("hs_err_pid100.log")));
    assertThat(first.getFileMtimeMs())
        .isEqualTo(Files.getLastModifiedTime(work.resolve("hs_err_pid100.log")).toMillis());
    assertThat(first.getBody()).doesNotContain("ARGOS_SENTINEL_");
    assertThat(first.getCrashTsMs()).isPositive();
    assertThat(Files.exists(work.resolve("hs_err_pid100.log"))).as("never deleted").isTrue();
    assertThat(CrashLogScanner.errorFilePattern("hs_%p_%%.log").matcher("hs_42_%.log").matches())
        .isTrue();
  }

  @Test
  @DisplayName(
      "T-AG-085k the task scans once 60 s after the start (not while diagnostics.crash-log.enabled"
          + " is false), sends each report once a session is up, gives up after 30 minutes")
  void task() {
    final List<CrashReport> sent = new ArrayList<CrashReport>();
    final boolean[] session = {false};
    final int[] scans = {0};
    CrashLogTask.Sink sink =
        report -> {
          if (!session[0]) {
            return false;
          }
          sent.add(report);
          return true;
        };
    CrashLogTask.ScannerFactory factory =
        (config, nowMs) -> {
          scans[0]++;
          List<CrashReport> out = new ArrayList<CrashReport>();
          out.add(CrashReport.newBuilder().setFileName("hs_err_pid1.log").build());
          out.add(CrashReport.newBuilder().setFileName("hs_err_pid2.log").build());
          return out;
        };
    Map<String, String> off = new HashMap<String, String>();
    off.put("diagnostics.crash-log.enabled", "false");
    AgentConfig disabled = AgentConfig.of(off);
    AgentConfig enabled = AgentConfig.of(new HashMap<String, String>());

    CrashLogTask task = new CrashLogTask(0, sink, factory);
    task.tick(59_999, enabled);
    assertThat(scans[0]).isZero();
    task.tick(70_000, disabled);
    assertThat(scans[0]).as("off: no scan").isZero();
    task.tick(80_000, enabled);
    assertThat(scans[0]).isEqualTo(1);
    assertThat(task.pending()).isEqualTo(2);
    session[0] = true;
    task.tick(81_000, enabled);
    task.tick(82_000, enabled);
    assertThat(sent)
        .extracting(CrashReport::getFileName)
        .containsExactly("hs_err_pid1.log", "hs_err_pid2.log");
    assertThat(scans[0]).as("one scan per agent start").isEqualTo(1);

    CrashLogTask late = new CrashLogTask(0, sink, factory);
    session[0] = false;
    late.tick(60_000, enabled);
    late.tick(60_000 + CrashLogTask.SEND_WINDOW_MS + 1, enabled);
    assertThat(late.pending()).as("given up after 30 minutes").isZero();
    assertThat(CrashLogTask.currentPid("4242@host")).isEqualTo(4242);
    assertThat(CrashLogTask.currentPid("x")).isEqualTo(-1);
  }
}
