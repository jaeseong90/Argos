/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.ui;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.util.List;

/** The menu display setting (14 §4.30, ADR-0011 C-332 (1)). */
public final class UiMenuDtos {

  private UiMenuDtos() {}

  /**
   * The menu display setting.
   *
   * @param hiddenAreas areas hidden from the side menu (never {@code overview} or {@code admin})
   * @param hiddenScreens screens hidden from the side menu (never {@code live}, {@code overview} or
   *     an {@code admin-*} screen)
   * @param betaScreens screens the menu marks "Beta" (fixed by the server)
   */
  @Schema(name = "UiMenu")
  public record UiMenu(
      @JsonProperty("hidden_areas") @Schema(requiredMode = RequiredMode.REQUIRED)
          List<String> hiddenAreas,
      @JsonProperty("hidden_screens") @Schema(requiredMode = RequiredMode.REQUIRED)
          List<String> hiddenScreens,
      @JsonProperty("beta_screens") @Schema(requiredMode = RequiredMode.REQUIRED)
          List<String> betaScreens) {

    public UiMenu {
      hiddenAreas = List.copyOf(hiddenAreas);
      hiddenScreens = List.copyOf(hiddenScreens);
      betaScreens = List.copyOf(betaScreens);
    }
  }

  /**
   * A new menu display setting (replaces the stored one).
   *
   * @param hiddenAreas areas to hide, at most 100
   * @param hiddenScreens screens to hide, at most 100
   */
  @Schema(name = "UiMenuUpdateRequest")
  public record UiMenuUpdateRequest(
      @JsonProperty("hidden_areas")
          @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Area ids, ^[a-z][a-z0-9-]{0,63}$, at most 100")
          List<String> hiddenAreas,
      @JsonProperty("hidden_screens")
          @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Screen ids, ^[a-z][a-z0-9-]{0,63}$, at most 100")
          List<String> hiddenScreens) {}
}
