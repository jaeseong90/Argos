/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.messaging;

import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

/**
 * Spring Data MongoDB's {@code MongoTemplate} on the sync driver (ADR-0010 C-281 (1)), created on
 * first use when {@code SAMPLE_MONGO_URI} is set. Spring Boot's Mongo auto-configuration is off
 * (application.properties) so that an app without MongoDB opens no driver connection; the client is
 * built from {@code MongoClientSettings} through {@code MongoClients.create}, the path Spring Boot
 * takes too.
 */
@Component
public class MongoStore {
  private final String uri;
  private volatile MongoClient client;
  private volatile MongoTemplate template;

  public MongoStore(@Value("${sample.mongo.uri:}") String uri) {
    this.uri = uri;
  }

  /** True when a MongoDB URI is configured. */
  public boolean enabled() {
    return !uri.isEmpty();
  }

  /** The host list of the URI ({@code off} without one), for {@code /api/runtime}. */
  public String describe() {
    return enabled() ? String.join(",", new ConnectionString(uri).getHosts()) : "off";
  }

  /** The template of the URI's database ({@code shop} when the URI names none). */
  public MongoTemplate template() {
    MongoTemplate current = template;
    if (current == null) {
      synchronized (this) {
        current = template;
        if (current == null) {
          ConnectionString connection = new ConnectionString(uri);
          client = MongoClients.create(connection);
          String database = connection.getDatabase() == null ? "shop" : connection.getDatabase();
          current = new MongoTemplate(client, database);
          template = current;
        }
      }
    }
    return current;
  }

  @PreDestroy
  public void close() {
    MongoClient c = client;
    if (c != null) {
      c.close();
    }
  }
}
