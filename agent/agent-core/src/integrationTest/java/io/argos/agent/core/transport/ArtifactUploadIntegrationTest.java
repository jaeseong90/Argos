/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.transport;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import io.argos.agent.core.command.ArtifactUploader;
import io.argos.agent.core.config.TokenHolder;
import io.argos.proto.v1.Ack;
import io.argos.proto.v1.AckStatus;
import io.argos.proto.v1.AgentServiceGrpc;
import io.argos.proto.v1.ArtifactAck;
import io.argos.proto.v1.ArtifactChunk;
import io.argos.proto.v1.ArtifactData;
import io.argos.proto.v1.ArtifactEnd;
import io.argos.proto.v1.ArtifactHeader;
import io.argos.proto.v1.ArtifactTrailer;
import io.argos.proto.v1.BatchHeader;
import io.argos.proto.v1.TransactionBatch;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * {@code UploadArtifact} on the real stack the agent ships (grpc-netty, Netty 4.1) against a raw
 * gRPC server on the loopback (ADR-0010 C-282 (3)): an upload of incompressible data at the 8 MiB/s
 * cap, in 1 MiB messages with flow control ({@link GrpcArtifactUploader}), runs while the batch
 * path sends a transaction batch every 50 ms on the same connection; every batch is answered
 * quickly during the upload (the upload does not starve the telemetry), and the server receives
 * every byte with the session metadata.
 */
@Tag("req:F-A39")
class ArtifactUploadIntegrationTest {
  private static final int CHUNK = 1 << 20;
  private static final int CHUNKS = 24;
  private static final long RATE = 8L << 20;

  private Server server;
  private GrpcTransport transport;

  @AfterEach
  void stop() throws Exception {
    if (transport != null) {
      transport.shutdownNow();
      transport.awaitTermination(5_000);
    }
    if (server != null) {
      server.shutdownNow();
      server.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  @Test
  @DisplayName(
      "T-AG-086k an upload at the 8 MiB/s cap does not hold up transaction batches on the same"
          + " connection: every batch answered within 1 s, the artifact arrives whole")
  void uploadDoesNotStarveBatches() throws Exception {
    final AtomicLong received = new AtomicLong();
    final AtomicReference<Metadata> uploadHeaders = new AtomicReference<Metadata>();
    final CountDownLatch trailer = new CountDownLatch(1);
    ServerServiceDefinition service =
        ServerServiceDefinition.builder(AgentServiceGrpc.SERVICE_NAME)
            .addMethod(
                AgentServiceGrpc.getSendTransactionsMethod(),
                ServerCalls.asyncUnaryCall(
                    new ServerCalls.UnaryMethod<TransactionBatch, Ack>() {
                      @Override
                      public void invoke(TransactionBatch request, StreamObserver<Ack> observer) {
                        observer.onNext(Ack.newBuilder().setStatus(AckStatus.ACK_OK).build());
                        observer.onCompleted();
                      }
                    }))
            .addMethod(
                AgentServiceGrpc.getUploadArtifactMethod(),
                new ServerCallHandler<ArtifactChunk, ArtifactAck>() {
                  @Override
                  public ServerCall.Listener<ArtifactChunk> startCall(
                      final ServerCall<ArtifactChunk, ArtifactAck> call, Metadata headers) {
                    uploadHeaders.set(headers);
                    call.request(1);
                    return new ServerCall.Listener<ArtifactChunk>() {
                      @Override
                      public void onMessage(ArtifactChunk message) {
                        if (message.hasData()) {
                          received.addAndGet(message.getData().getData().size());
                        } else if (message.hasTrailer()) {
                          call.sendHeaders(new Metadata());
                          call.sendMessage(
                              ArtifactAck.newBuilder().setStoredBytes(received.get()).build());
                          call.close(Status.OK, new Metadata());
                          trailer.countDown();
                          return;
                        }
                        call.request(1);
                      }
                    };
                  }
                })
            .build();
    server =
        NettyServerBuilder.forAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            .addService(service)
            .build()
            .start();
    transport =
        GrpcTransport.create(
            new TransportSettings(
                "127.0.0.1:" + server.getPort(),
                false,
                null,
                false,
                TokenHolder.NONE,
                5_000,
                5_000,
                500,
                100,
                4,
                true),
            "test",
            new GrpcTransport.SessionIds() {
              @Override
              public long instanceId() {
                return 7;
              }

              @Override
              public String sessionId() {
                return "session-1";
              }
            });

    final ArtifactUploader.Upload upload = transport.artifactUploader().open();
    assertThat(upload).isNotNull();
    final AtomicReference<Throwable> uploadFailure = new AtomicReference<Throwable>();
    final AtomicLong uploadStart = new AtomicLong();
    final AtomicLong uploadEnd = new AtomicLong();
    Thread uploader =
        new Thread(
            new Runnable() {
              @Override
              public void run() {
                try {
                  byte[] data = new byte[CHUNK];
                  Random random = new Random(5);
                  upload.send(
                      ArtifactChunk.newBuilder()
                          .setHeader(
                              ArtifactHeader.newBuilder()
                                  .setCommandId("c")
                                  .setSourceBytes((long) CHUNK * CHUNKS))
                          .build());
                  uploadStart.set(System.nanoTime());
                  for (int i = 0; i < CHUNKS; i++) {
                    long due = uploadStart.get() + (long) ((double) i * CHUNK * 1e9 / RATE);
                    long wait = due - System.nanoTime();
                    if (wait > 0) {
                      Thread.sleep(wait / 1_000_000L, (int) (wait % 1_000_000L));
                    }
                    assertThat(upload.awaitReady(60_000)).isTrue();
                    random.nextBytes(data);
                    upload.send(
                        ArtifactChunk.newBuilder()
                            .setData(
                                ArtifactData.newBuilder()
                                    .setData(ByteString.copyFrom(data))
                                    .setSourceOffset((long) (i + 1) * CHUNK))
                            .build());
                  }
                  upload.send(
                      ArtifactChunk.newBuilder()
                          .setTrailer(
                              ArtifactTrailer.newBuilder()
                                  .setEnd(ArtifactEnd.ARTIFACT_END_COMPLETE)
                                  .setEncodedBytes((long) CHUNK * CHUNKS))
                          .build());
                  upload.halfClose();
                  uploadEnd.set(System.nanoTime());
                } catch (Throwable t) {
                  uploadFailure.set(t);
                }
              }
            },
            "test-artifact");
    uploader.start();

    final List<Long> latenciesMs = Collections.synchronizedList(new ArrayList<Long>());
    long seq = 0;
    while (uploader.isAlive() || trailer.getCount() > 0) {
      final long sent = System.nanoTime();
      final CountDownLatch answered = new CountDownLatch(1);
      transport.send(
          BatchKind.TRANSACTIONS,
          TransactionBatch.newBuilder().setHeader(BatchHeader.newBuilder().setSeq(++seq)).build(),
          false,
          5_000,
          new BatchTransport.Callback() {
            @Override
            public void acknowledged(Ack ack) {
              latenciesMs.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sent));
              answered.countDown();
            }

            @Override
            public void failed(Status status, Metadata trailers) {
              latenciesMs.add(Long.MAX_VALUE);
              answered.countDown();
            }
          });
      assertThat(answered.await(10, TimeUnit.SECONDS)).isTrue();
      Thread.sleep(50);
      if (seq > 2_000) {
        break;
      }
    }
    uploader.join(60_000);
    assertThat(uploadFailure.get()).isNull();
    ArtifactUploader.Outcome outcome = upload.await(30_000);
    assertThat(outcome).isNotNull();
    assertThat(outcome.ok()).as(outcome.code()).isTrue();
    assertThat(outcome.storedBytes()).isEqualTo((long) CHUNK * CHUNKS);
    assertThat(uploadHeaders.get().get(GrpcTransport.SESSION_ID)).isEqualTo("session-1");
    assertThat(uploadHeaders.get().get(GrpcTransport.INSTANCE_ID)).isEqualTo("7");
    long uploadMs = TimeUnit.NANOSECONDS.toMillis(uploadEnd.get() - uploadStart.get());
    long max = Collections.max(latenciesMs);
    System.out.println(
        "[t-ag-086k] upload_ms="
            + uploadMs
            + " batches="
            + latenciesMs.size()
            + " max_batch_latency_ms="
            + max);
    assertThat(uploadMs).as("paced at 8 MiB/s").isGreaterThanOrEqualTo(2_500);
    assertThat(latenciesMs.size()).isGreaterThanOrEqualTo(20);
    assertThat(max).as("slowest batch answer during the upload (ms)").isLessThan(1_000);
  }
}
