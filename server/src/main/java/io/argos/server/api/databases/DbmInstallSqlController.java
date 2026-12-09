/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.spi.dbm.InstallScript;
import io.argos.server.integrations.spi.dbm.InstallSqlProvider;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The setup SQL of an engine (docs/21 section 5.1, docs/14 section 4.27, ADR-0011 C-306):
 * administrators only. Argos shows it for a DBA to copy and never runs it.
 */
@RestController
@RequiresRole(Role.ADMIN)
public class DbmInstallSqlController {

  /** A monitoring account name the scripts can quote safely. */
  static final Pattern USERNAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]{0,62}");

  /** A database name the scripts can quote safely. */
  static final Pattern DATABASE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_$-]{0,62}");

  /** A major.minor server version. */
  static final Pattern VERSION = Pattern.compile("[0-9]{1,3}(?:\\.[0-9]{1,3})?");

  /** Databases of one script at most. */
  static final int MAX_DATABASES = 50;

  private final ObjectProvider<InstallSqlProvider> providers;

  public DbmInstallSqlController(ObjectProvider<InstallSqlProvider> providers) {
    this.providers = providers;
  }

  /** The setup script of an engine. */
  @GetMapping("/api/v1/admin/integrations/install-sql")
  @Operation(
      operationId = "integrations_install_sql",
      summary = "Setup SQL of a database engine",
      description =
          "The steps a DBA runs to prepare a database for monitoring (read-only account, grants,"
              + " engine features), with the password as the placeholder <password>. variant"
              + " self_hosted (default), aws_rds or aws_aurora; version major.minor (newest when"
              + " absent); username the monitoring account (default argos_monitor); databases the"
              + " per-database objects (at most 50). Argos never runs it.")
  public Envelope<DbmViews.InstallSql> installSql(
      @Parameter(description = "postgresql, mysql, sqlserver or oracle")
          @RequestParam(value = "vendor", required = false)
          String vendor,
      @RequestParam(value = "variant", required = false) String variant,
      @RequestParam(value = "version", required = false) String version,
      @RequestParam(value = "username", required = false) String username,
      @RequestParam(value = "databases", required = false) List<String> databases) {
    DatabaseIdentity.Vendor v = vendor == null ? null : DatabaseIdentity.Vendor.parse(vendor);
    if (v == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("vendor", "unsupported_value");
    }
    Variant w =
        variant == null || variant.isBlank()
            ? Variant.SELF_HOSTED
            : Variant.of(variant)
                .orElseThrow(
                    () ->
                        new ApiException(ErrorCode.INVALID_REQUEST)
                            .detail("variant", "unsupported_value"));
    if (!w.supports(v)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("variant", "not_supported");
    }
    String ver = version == null || version.isBlank() ? null : version.strip();
    if (ver != null && !VERSION.matcher(ver).matches()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("version", "invalid");
    }
    String user = username == null || username.isBlank() ? "argos_monitor" : username.strip();
    if (!USERNAME.matcher(user).matches()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("username", "invalid");
    }
    List<String> dbs = new ArrayList<>();
    for (String d : QueryLimits.array("databases", databases, MAX_DATABASES)) {
      String s = d.strip();
      if (s.isEmpty()) {
        continue;
      }
      if (!DATABASE.matcher(s).matches()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("databases", "invalid");
      }
      if (!dbs.contains(s)) {
        dbs.add(s);
      }
    }
    InstallSqlProvider provider =
        providers.orderedStream().filter(p -> p.vendor() == v).findFirst().orElse(null);
    if (provider == null) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    InstallScript script = provider.script(w, ver, user, dbs);
    List<DbmViews.InstallStep> steps = new ArrayList<>();
    for (InstallScript.Step s : script.steps()) {
      steps.add(
          new DbmViews.InstallStep(
              s.purpose(), s.sql(), s.connectAs(), s.database(), s.requiredFor()));
    }
    return Envelope.of(new DbmViews.InstallSql(v.key(), w.key(), steps, script.notes()));
  }
}
