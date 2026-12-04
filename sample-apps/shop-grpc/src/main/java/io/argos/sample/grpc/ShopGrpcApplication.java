/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.sample.grpc;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * shop-grpc (ADR-0010 C-281 (3)): a grpc-java server (service {@code demo.Greeter}) and a grpc-java
 * client behind HTTP endpoints, for the agent's gRPC module. Endpoints: README.md.
 */
@SpringBootApplication
public class ShopGrpcApplication {

  /** Name used in the runtime description. */
  public static final String APP_NAME = "shop-grpc";

  public static void main(String[] args) {
    SpringApplication.run(ShopGrpcApplication.class, args);
  }
}
