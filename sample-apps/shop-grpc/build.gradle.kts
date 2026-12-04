// SPDX-License-Identifier: Apache-2.0
//
// shop-grpc (ADR-0010 C-281 (3)): Spring Boot 4 app with a grpc-java server (service
// demo.Greeter on SAMPLE_GRPC_PORT) and a grpc-java client (blocking, future and async stubs) whose
// target is SAMPLE_GRPC_TARGET (default: its own server). No code generation: the methods use a
// string marshaller. grpc-netty on Netty 4.2, the versions the collector server uses. Java 17, runs
// on 21. Endpoints: README.md. Two instances (A's target = B's gRPC port) give the agent-testing grpc
// suite a call across two instrumented JVMs.

plugins { id("argos.sample-app") }

description = "Sample app: grpc-java server and client (unary, streaming, deadline, unavailable)."

sampleApp {
  javaRelease = 17
  runJdk = 21
  catalog = "none"
  bootJar("io.argos.sample.grpc.ShopGrpcApplication", libs.sample.boot4.loader)
  smoke {
    variant("default") {
      expectRuntime("grpcServer", "on")
      expectRuntime("grpcTarget", "self")
    }
  }
}

dependencies {
  implementation(platform(libs.sample.boot4.bom))
  implementation(platform(libs.grpc.bom))
  implementation(platform(libs.netty.bom))
  implementation(project(":sample-apps:common"))
  implementation(libs.sample.starter.webmvc)
  implementation(libs.grpc.netty)
  implementation(libs.grpc.stub)
}
