/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.traces;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * A trace as a user who sees only some applications may see it (ADR-0010 C-276): the transactions
 * of hidden applications stay, so the waterfall and the critical path keep their timing, but
 * without application, environment, service, instance or version ({@code restricted: true}), and
 * the outgoing calls they made lose host and path. When the root transaction's application is
 * hidden the whole trace is 404, as if it did not exist.
 */
final class TraceRedaction {

  private TraceRedaction() {}

  /**
   * The trace for a user who sees the applications {@code visible} accepts.
   *
   * @throws ApiException 404 {@code not_found} when the root application is hidden
   */
  static TraceView redact(TraceView view, IntPredicate visible) {
    TraceView.Node root = root(view);
    if (root != null && !visible.test(root.appId())) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    boolean any = false;
    for (TraceView.Node n : view.nodes()) {
      if (!visible.test(n.appId())) {
        any = true;
        break;
      }
    }
    if (!any) {
      return view;
    }
    Set<String> restricted = new HashSet<>();
    List<TraceView.Node> nodes = new ArrayList<>(view.nodes().size());
    for (TraceView.Node n : view.nodes()) {
      if (visible.test(n.appId())) {
        nodes.add(n);
        continue;
      }
      restricted.add(n.txId());
      nodes.add(
          new TraceView.Node(
              n.txId(),
              0,
              null,
              null,
              null,
              null,
              0,
              null,
              n.ts(),
              n.elapsedMs(),
              n.status(),
              n.error(),
              null,
              n.parentTxId(),
              n.callerStep(),
              n.profileState(),
              true));
    }
    List<TraceView.ExternalNode> external = new ArrayList<>(view.externalNodes().size());
    for (TraceView.ExternalNode e : view.externalNodes()) {
      external.add(
          restricted.contains(e.callerTxId())
              ? new TraceView.ExternalNode(
                  null, null, e.elapsedMs(), e.status(), e.error(), e.callerTxId())
              : e);
    }
    return new TraceView(
        view.traceId(),
        view.rootTxId(),
        List.copyOf(nodes),
        List.copyOf(external),
        view.missing(),
        view.criticalPath(),
        view.window());
  }

  /** The root node: {@code root_tx_id}'s, else the first (null without nodes). */
  private static TraceView.Node root(TraceView view) {
    if (view.nodes().isEmpty()) {
      return null;
    }
    if (view.rootTxId() != null) {
      for (TraceView.Node n : view.nodes()) {
        if (view.rootTxId().equals(n.txId())) {
          return n;
        }
      }
    }
    return view.nodes().get(0);
  }
}
