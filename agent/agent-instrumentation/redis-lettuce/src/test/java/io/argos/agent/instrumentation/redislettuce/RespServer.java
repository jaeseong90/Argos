/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.redislettuce;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A tiny RESP2 server on 127.0.0.1 for the module tests (no Redis needed): {@code HELLO} is refused
 * (clients fall back to RESP2), {@code PING} answers {@code PONG}, {@code SET} stores, {@code GET}
 * returns the stored value or nil, the key {@code wrongtype} gets an error reply and the key {@code
 * slow} an answer after {@value #SLOW_MILLIS} ms; every other command gets {@code OK}. Records the
 * command names it received. Daemon threads, one per connection.
 */
final class RespServer implements AutoCloseable {
  static final long SLOW_MILLIS = 1500;

  private final ServerSocket server;
  private final Map<String, String> values = new ConcurrentHashMap<String, String>();
  private final List<Socket> clients = new CopyOnWriteArrayList<Socket>();
  final List<String> commands = new CopyOnWriteArrayList<String>();

  private RespServer(ServerSocket server) {
    this.server = server;
  }

  static RespServer start() throws IOException {
    ServerSocket socket = new ServerSocket();
    socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
    final RespServer resp = new RespServer(socket);
    Thread acceptor =
        new Thread(
            new Runnable() {
              @Override
              public void run() {
                resp.accept();
              }
            },
            "resp-accept");
    acceptor.setDaemon(true);
    acceptor.start();
    return resp;
  }

  int port() {
    return server.getLocalPort();
  }

  private void accept() {
    while (!server.isClosed()) {
      try {
        final Socket client = server.accept();
        clients.add(client);
        Thread worker =
            new Thread(
                new Runnable() {
                  @Override
                  public void run() {
                    serve(client);
                  }
                },
                "resp-conn");
        worker.setDaemon(true);
        worker.start();
      } catch (IOException e) {
        return;
      }
    }
  }

  private void serve(Socket client) {
    try (Socket s = client) {
      InputStream in = new BufferedInputStream(s.getInputStream());
      OutputStream out = s.getOutputStream();
      while (true) {
        List<String> args = readCommand(in);
        if (args == null) {
          return;
        }
        if (args.isEmpty()) {
          continue;
        }
        String name = args.get(0).toUpperCase(Locale.ROOT);
        commands.add(name);
        out.write(reply(name, args).getBytes(StandardCharsets.UTF_8));
        out.flush();
      }
    } catch (IOException | InterruptedException e) {
      // connection closed
    }
  }

  private String reply(String name, List<String> args) throws InterruptedException {
    if (name.equals("HELLO")) {
      return "-ERR unknown command 'HELLO'\r\n";
    }
    if (name.equals("PING")) {
      return "+PONG\r\n";
    }
    if (name.equals("SET") && args.size() >= 3) {
      values.put(args.get(1), args.get(2));
      return "+OK\r\n";
    }
    if (name.equals("GET") && args.size() >= 2) {
      String key = args.get(1);
      if (key.equals("wrongtype")) {
        return "-WRONGTYPE Operation against a key holding the wrong kind of value\r\n";
      }
      if (key.equals("slow")) {
        Thread.sleep(SLOW_MILLIS);
      }
      String value = values.get(key);
      if (value == null) {
        return "$-1\r\n";
      }
      byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
      return "$" + bytes.length + "\r\n" + value + "\r\n";
    }
    return "+OK\r\n";
  }

  /** One command: a RESP array of bulk strings (or an inline command); null at end of stream. */
  private static List<String> readCommand(InputStream in) throws IOException {
    String line = readLine(in);
    if (line == null) {
      return null;
    }
    List<String> args = new ArrayList<String>();
    if (!line.startsWith("*")) {
      for (String part : line.trim().split(" +", -1)) {
        if (!part.isEmpty()) {
          args.add(part);
        }
      }
      return args;
    }
    int count = Integer.parseInt(line.substring(1));
    for (int i = 0; i < count; i++) {
      String header = readLine(in);
      if (header == null || !header.startsWith("$")) {
        return null;
      }
      int length = Integer.parseInt(header.substring(1));
      byte[] data = new byte[length];
      int read = 0;
      while (read < length) {
        int n = in.read(data, read, length - read);
        if (n < 0) {
          return null;
        }
        read += n;
      }
      readLine(in);
      args.add(new String(data, StandardCharsets.UTF_8));
    }
    return args;
  }

  private static String readLine(InputStream in) throws IOException {
    StringBuilder line = new StringBuilder();
    while (true) {
      int c = in.read();
      if (c < 0) {
        return line.length() == 0 ? null : line.toString();
      }
      if (c == '\r') {
        int next = in.read();
        if (next == '\n' || next < 0) {
          return line.toString();
        }
        line.append((char) c).append((char) next);
        continue;
      }
      line.append((char) c);
    }
  }

  @Override
  public void close() throws IOException {
    server.close();
    for (Socket client : clients) {
      try {
        client.close();
      } catch (IOException e) {
        // closing anyway
      }
    }
  }
}
