/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.testing.auth.ArgosTestServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The management endpoint of the NDM integration tests: {@code /actuator/prometheus} on the
 * management port with a bearer token written for the run (12 §9.4), parsed into samples.
 */
final class NdmSelfMetrics {

  private NdmSelfMetrics() {}

  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  private static final Pattern LABEL = Pattern.compile("([a-zA-Z_][a-zA-Z0-9_]*)=\"([^\"]*)\"");

  /** One exposed sample. */
  record Sample(String name, Map<String, String> labels, double value) {}

  /**
   * Adds the server properties of a scrape from loopback with a random token stored in {@code dir};
   * returns the token.
   */
  static String configure(Map<String, Object> properties, Path dir) throws Exception {
    String token = NdmItData.secret("metrics-");
    Path file = Files.writeString(dir.resolve("metrics-token"), token + "\n");
    properties.put("argos.metrics.allow-cidrs[0]", "127.0.0.1/32");
    properties.put("argos.metrics.allow-cidrs[1]", "::1/128");
    properties.put("argos.metrics.token-file", file.toString());
    return token;
  }

  /** The samples of one scrape. */
  static List<Sample> scrape(ArgosTestServer server, String token) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + server.managementPort() + "/actuator/prometheus"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer " + token)
            .build();
    HttpResponse<String> r = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    assertThat(r.statusCode()).isEqualTo(200);
    List<Sample> out = new ArrayList<>();
    for (String line : r.body().lines().toList()) {
      String l = line.strip();
      if (l.isEmpty() || l.startsWith("#")) {
        continue;
      }
      int brace = l.indexOf('{');
      int space = l.lastIndexOf(' ');
      String name;
      Map<String, String> labels = new LinkedHashMap<>();
      if (brace >= 0 && brace < space) {
        name = l.substring(0, brace);
        Matcher m = LABEL.matcher(l.substring(brace, l.lastIndexOf('}') + 1));
        while (m.find()) {
          labels.put(m.group(1), m.group(2));
        }
      } else {
        name = l.substring(0, space);
      }
      out.add(new Sample(name, labels, number(l.substring(space + 1))));
    }
    return out;
  }

  private static double number(String text) {
    return switch (text) {
      case "+Inf" -> Double.POSITIVE_INFINITY;
      case "-Inf" -> Double.NEGATIVE_INFINITY;
      default -> {
        try {
          yield Double.parseDouble(text);
        } catch (NumberFormatException e) {
          yield Double.NaN;
        }
      }
    };
  }

  /** The value of the sample with these labels (at least), or NaN. */
  static double value(List<Sample> samples, String name, Map<String, String> labels) {
    for (Sample s : samples) {
      if (s.name().equals(name) && s.labels().entrySet().containsAll(labels.entrySet())) {
        return s.value();
      }
    }
    return Double.NaN;
  }
}
