/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.instrumentation.mongodb;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A MongoDB server of the module tests that speaks just enough of the wire protocol for the real
 * driver (4.0 to 5.x): {@code OP_QUERY} (the legacy handshake) answered with {@code OP_REPLY},
 * {@code OP_MSG} answered with {@code OP_MSG}; no compression, no authentication, no sessions (no
 * {@code logicalSessionTimeoutMinutes}), no streaming monitoring (no {@code topologyVersion}).
 * Every command succeeds with an empty result, except a command on the collection {@code fails} (an
 * error reply, code 2) and on {@code slow} (answered after 2 s). JDK types only: the test classes
 * may use it before the driver is loaded. Listens on the loopback address.
 */
final class FakeMongoServer implements Closeable {
  static final int OP_REPLY = 1;
  static final int OP_QUERY = 2004;
  static final int OP_MSG = 2013;

  private final ServerSocket socket;
  private final List<Socket> clients = new CopyOnWriteArrayList<Socket>();

  /** Command names in the order they arrived (handshakes and heartbeats included). */
  final List<String> commands = new CopyOnWriteArrayList<String>();

  FakeMongoServer() throws IOException {
    socket = new ServerSocket();
    socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
    Thread acceptor = new Thread(this::accept, "fake-mongo-accept");
    acceptor.setDaemon(true);
    acceptor.start();
  }

  int port() {
    return socket.getLocalPort();
  }

  @Override
  public void close() throws IOException {
    socket.close();
    for (Socket client : clients) {
      client.close();
    }
  }

  private void accept() {
    while (!socket.isClosed()) {
      try {
        final Socket client = socket.accept();
        clients.add(client);
        Thread handler = new Thread(() -> serve(client), "fake-mongo-conn");
        handler.setDaemon(true);
        handler.start();
      } catch (IOException closed) {
        return;
      }
    }
  }

  private void serve(Socket client) {
    try (Socket s = client) {
      DataInputStream in = new DataInputStream(s.getInputStream());
      OutputStream out = s.getOutputStream();
      while (true) {
        int length = Integer.reverseBytes(in.readInt());
        byte[] message = new byte[length - 4];
        in.readFully(message);
        int requestId = intAt(message, 0);
        int opCode = intAt(message, 8);
        if (opCode == OP_QUERY) {
          // flags, fullCollectionName, numberToSkip, numberToReturn, query
          int pos = 16;
          pos = skipCString(message, pos);
          pos += 8;
          byte[] reply = respond(message, pos);
          write(out, requestId, OP_REPLY, replyBody(reply));
        } else if (opCode == OP_MSG) {
          int flags = intAt(message, 12);
          byte[] body = null;
          int pos = 16;
          while (pos < message.length) {
            int kind = message[pos++];
            if (kind == 0) {
              int size = intAt(message, pos);
              body = new byte[size];
              System.arraycopy(message, pos, body, 0, size);
              pos += size;
            } else {
              pos += intAt(message, pos);
            }
          }
          byte[] reply = respond(body, 0);
          if ((flags & 2) == 0) {
            write(out, requestId, OP_MSG, msgBody(reply));
          }
        } else {
          return;
        }
      }
    } catch (IOException | InterruptedException ended) {
      // The client closed the connection (or timed out on "slow").
    }
  }

  /** The reply document to the command document at {@code pos} of {@code bytes}. */
  private byte[] respond(byte[] bytes, int pos) throws InterruptedException {
    String command = firstKey(bytes, pos);
    String collection = firstString(bytes, pos);
    commands.add(command);
    if ("fails".equals(collection)) {
      return new Doc()
          .dbl("ok", 0)
          .str("errmsg", "fake failure")
          .i32("code", 2)
          .str("codeName", "BadValue")
          .bytes();
    }
    if ("slow".equals(collection)) {
      Thread.sleep(2_000);
    }
    String lower = command.toLowerCase(java.util.Locale.ROOT);
    if (lower.equals("ismaster") || lower.equals("hello")) {
      return new Doc()
          .bool("helloOk", true)
          .bool("ismaster", true)
          .bool("isWritablePrimary", true)
          .i32("maxBsonObjectSize", 16 * 1024 * 1024)
          .i32("maxMessageSizeBytes", 48_000_000)
          .i32("maxWriteBatchSize", 100_000)
          .i32("minWireVersion", 0)
          .i32("maxWireVersion", 17)
          .bool("readOnly", false)
          .dbl("ok", 1)
          .bytes();
    }
    if (lower.equals("find") || lower.equals("aggregate")) {
      Doc cursor =
          new Doc().arr("firstBatch", new Doc()).i64("id", 0L).str("ns", "shop." + collection);
      return new Doc().doc("cursor", cursor).dbl("ok", 1).bytes();
    }
    if (lower.equals("insert") || lower.equals("update") || lower.equals("delete")) {
      return new Doc().i32("n", 1).i32("nModified", 0).dbl("ok", 1).bytes();
    }
    return new Doc().dbl("ok", 1).bytes();
  }

  private static byte[] replyBody(byte[] document) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeInt(out, 0); // responseFlags
    writeInt(out, 0); // cursorID (int64)
    writeInt(out, 0);
    writeInt(out, 0); // startingFrom
    writeInt(out, 1); // numberReturned
    out.write(document, 0, document.length);
    return out.toByteArray();
  }

  private static byte[] msgBody(byte[] document) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeInt(out, 0); // flagBits
    out.write(0); // section kind 0: body
    out.write(document, 0, document.length);
    return out.toByteArray();
  }

  private static synchronized void write(OutputStream out, int responseTo, int opCode, byte[] body)
      throws IOException {
    ByteArrayOutputStream message = new ByteArrayOutputStream();
    writeInt(message, 16 + body.length);
    writeInt(message, responseTo + 1_000_000);
    writeInt(message, responseTo);
    writeInt(message, opCode);
    message.write(body, 0, body.length);
    out.write(message.toByteArray());
    out.flush();
  }

  static int intAt(byte[] bytes, int pos) {
    return (bytes[pos] & 0xff)
        | (bytes[pos + 1] & 0xff) << 8
        | (bytes[pos + 2] & 0xff) << 16
        | (bytes[pos + 3] & 0xff) << 24;
  }

  static void writeInt(ByteArrayOutputStream out, int value) {
    out.write(value);
    out.write(value >>> 8);
    out.write(value >>> 16);
    out.write(value >>> 24);
  }

  private static int skipCString(byte[] bytes, int pos) {
    int p = pos;
    while (bytes[p] != 0) {
      p++;
    }
    return p + 1;
  }

  /** The first key of the BSON document at {@code pos}. */
  static String firstKey(byte[] bytes, int pos) {
    int start = pos + 5;
    int end = skipCString(bytes, start) - 1;
    return new String(bytes, start, end - start, StandardCharsets.UTF_8);
  }

  /** The string value of the first element of the document at {@code pos}, or null. */
  static String firstString(byte[] bytes, int pos) {
    if (bytes[pos + 4] != 0x02) {
      return null;
    }
    int value = skipCString(bytes, pos + 5);
    int length = intAt(bytes, value);
    return new String(bytes, value + 4, length - 1, StandardCharsets.UTF_8);
  }

  /** A BSON document writer (the element types the replies need). */
  static final class Doc {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private void key(int type, String key) {
      out.write(type);
      byte[] name = key.getBytes(StandardCharsets.UTF_8);
      out.write(name, 0, name.length);
      out.write(0);
    }

    Doc dbl(String key, double value) {
      key(0x01, key);
      long bits = Double.doubleToLongBits(value);
      writeInt(out, (int) bits);
      writeInt(out, (int) (bits >>> 32));
      return this;
    }

    Doc str(String key, String value) {
      key(0x02, key);
      byte[] text = value.getBytes(StandardCharsets.UTF_8);
      writeInt(out, text.length + 1);
      out.write(text, 0, text.length);
      out.write(0);
      return this;
    }

    Doc doc(String key, Doc value) {
      key(0x03, key);
      byte[] bytes = value.bytes();
      out.write(bytes, 0, bytes.length);
      return this;
    }

    Doc arr(String key, Doc value) {
      key(0x04, key);
      byte[] bytes = value.bytes();
      out.write(bytes, 0, bytes.length);
      return this;
    }

    Doc bool(String key, boolean value) {
      key(0x08, key);
      out.write(value ? 1 : 0);
      return this;
    }

    Doc i32(String key, int value) {
      key(0x10, key);
      writeInt(out, value);
      return this;
    }

    Doc i64(String key, long value) {
      key(0x12, key);
      writeInt(out, (int) value);
      writeInt(out, (int) (value >>> 32));
      return this;
    }

    byte[] bytes() {
      byte[] elements = out.toByteArray();
      ByteArrayOutputStream doc = new ByteArrayOutputStream();
      writeInt(doc, elements.length + 5);
      doc.write(elements, 0, elements.length);
      doc.write(0);
      return doc.toByteArray();
    }
  }
}
