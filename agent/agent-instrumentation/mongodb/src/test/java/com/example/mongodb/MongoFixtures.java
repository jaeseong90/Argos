/* SPDX-License-Identifier: Apache-2.0 */
package com.example.mongodb;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;

/**
 * MongoDB sync driver calls of the mongodb module tests, behind signatures with JDK types only (the
 * test classes must not load the driver before the module is installed). Uses API that the driver
 * 4.0 and 5.x share. An application package, so the agent's ignore rules do not skip it.
 */
public final class MongoFixtures {
  /** Commands the application's own listener saw. */
  public static final AtomicInteger APP_LISTENER_COMMANDS = new AtomicInteger();

  private MongoFixtures() {}

  /**
   * A client of the server on {@code port} (127.0.0.1): server selection waits {@code
   * selectionMillis}, a socket read {@code readMillis}; no retried reads or writes.
   */
  public static Object client(int port, long selectionMillis, long readMillis) {
    return MongoClients.create(settings(port, selectionMillis, readMillis).build());
  }

  /** A client built from a builder that carries the application's own command listener too. */
  public static Object clientWithAppListener(int port) {
    return MongoClients.create(
        settings(port, 2_000, 2_000).addCommandListener(new AppListener()).build());
  }

  private static MongoClientSettings.Builder settings(
      int port, long selectionMillis, long readMillis) {
    return MongoClientSettings.builder()
        .applyConnectionString(
            new ConnectionString(
                "mongodb://127.0.0.1:"
                    + port
                    + "/?serverSelectionTimeoutMS="
                    + selectionMillis
                    + "&socketTimeoutMS="
                    + readMillis
                    + "&connectTimeoutMS=1000&retryReads=false&retryWrites=false"));
  }

  /**
   * The number of command listeners of settings built twice and of settings copied with {@code
   * MongoClientSettings.builder(settings)}: {@code {first build, second build, copy}}.
   */
  public static int[] listenerCounts(int port) {
    MongoClientSettings.Builder builder = settings(port, 1_000, 1_000);
    MongoClientSettings first = builder.build();
    MongoClientSettings second = builder.build();
    MongoClientSettings copy = MongoClientSettings.builder(first).build();
    return new int[] {
      first.getCommandListeners().size(),
      second.getCommandListeners().size(),
      copy.getCommandListeners().size()
    };
  }

  /** {@code find} with a filter on {@code customer}; returns "ok" or the exception class name. */
  public static String find(Object client, String collection, String customer) {
    try {
      ((MongoClient) client)
          .getDatabase("shop")
          .getCollection(collection)
          .find(new Document("customer", customer))
          .first();
      return "ok";
    } catch (RuntimeException e) {
      return e.getClass().getName();
    }
  }

  /** {@code insertOne} of a document with {@code customer}; "ok" or the exception class name. */
  public static String insert(Object client, String collection, String customer) {
    try {
      ((MongoClient) client)
          .getDatabase("shop")
          .getCollection(collection)
          .insertOne(new Document("customer", customer).append("amount", 42));
      return "ok";
    } catch (RuntimeException e) {
      return e.getClass().getName();
    }
  }

  /**
   * The database command {@code {count: <collection>}} through {@code runCommand} (the driver
   * passes a server error on unchanged); "ok" or the exception class name.
   */
  public static String count(Object client, String collection) {
    try {
      ((MongoClient) client).getDatabase("shop").runCommand(new Document("count", collection));
      return "ok";
    } catch (RuntimeException e) {
      return e.getClass().getName();
    }
  }

  /** The database command {@code {ping: 1}}; "ok" or the exception class name. */
  public static String ping(Object client) {
    try {
      ((MongoClient) client).getDatabase("admin").runCommand(new Document("ping", 1));
      return "ok";
    } catch (RuntimeException e) {
      return e.getClass().getName();
    }
  }

  public static void close(Object client) {
    ((MongoClient) client).close();
  }

  /** The application's own command listener: counts what it sees. */
  static final class AppListener implements CommandListener {
    @Override
    public void commandStarted(CommandStartedEvent event) {
      APP_LISTENER_COMMANDS.incrementAndGet();
    }
  }
}
