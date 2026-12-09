/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.jspecify.annotations.Nullable;

/**
 * The wait-for graph of a SQL Server deadlock (docs/21 section 8 "데드락", ADR-0011 C-323): read
 * server-side from the stored masked {@code xml_deadlock_report} into victims, survivors,
 * processes, lock resources with their owners and waiters, and the edges "waiter process waits on a
 * resource held by an owner process", so the screen draws the cycle without parsing XML. The report
 * is the one the core already masked (statement texts normalized, docs/21 section 6): nothing here
 * is rawer than {@code report}.
 *
 * <p>The parser refuses document type declarations (no entity is ever expanded, no external access:
 * {@code SUPPORT_DTD} and external entities off, {@code ACCESS_EXTERNAL_DTD} and {@code
 * ACCESS_EXTERNAL_SCHEMA} empty). A report that is not a SQL Server deadlock document, is cut
 * ({@code report_truncated}) or is not well-formed has no graph (null), never an error. Bounded:
 * {@value #MAX_PROCESSES} processes, {@value #MAX_RESOURCES} resources, {@value #MAX_HOLDERS}
 * owners and waiters per resource, {@value #MAX_EDGES} edges, strings cut at {@value
 * #MAX_VALUE_CHARS} characters ({@value #MAX_TEXT_CHARS} for a statement).
 */
public final class DeadlockGraphs {

  /** Processes kept at most. */
  static final int MAX_PROCESSES = 32;

  /** Resources kept at most. */
  static final int MAX_RESOURCES = 64;

  /** Owners and waiters kept per resource at most. */
  static final int MAX_HOLDERS = 32;

  /** Edges kept at most. */
  static final int MAX_EDGES = 256;

  /** Characters of an attribute value kept. */
  static final int MAX_VALUE_CHARS = 512;

  /** Characters of a statement text kept. */
  static final int MAX_TEXT_CHARS = 4_096;

  /** Parser events read at most (a 64 KiB report has far fewer). */
  static final int MAX_EVENTS = 200_000;

  private static final XMLInputFactory FACTORY = factory();

  private DeadlockGraphs() {}

  /** The wait-for graph of a deadlock. */
  @Schema(name = "DbmDeadlockGraph")
  public record Graph(
      @Schema(description = "Process ids of the victims (killed to break the deadlock)")
          @ArgosUntrusted
          List<String> victims,
      @Schema(description = "Process ids of the processes that went on") @ArgosUntrusted
          List<String> survivors,
      List<GraphProcess> processes,
      List<GraphResource> resources,
      @Schema(description = "waiter waits on resource, which owner holds") List<GraphEdge> edges,
      @Schema(description = "True when a cap (32 processes, 64 resources, 256 edges) cut the graph")
          boolean truncated) {}

  /** One process of the graph. */
  @Schema(name = "DbmDeadlockGraphProcess")
  public record GraphProcess(
      @Schema(description = "The report's process id (process1a2b...), the key of the edges")
          @ArgosUntrusted
          String id,
      @Schema(description = "The session (spid)") @ArgosUntrusted @JsonProperty("session_id")
          @Nullable String sessionId,
      boolean victim,
      @ArgosUntrusted @Nullable String database,
      @Schema(description = "Login name as stored in the report") @ArgosUntrusted
          @Nullable String login,
      @ArgosUntrusted @Nullable String application,
      @ArgosUntrusted @JsonProperty("wait_resource") @Nullable String waitResource,
      @JsonProperty("wait_time_ms") @Nullable Long waitTimeMs,
      @ArgosUntrusted @JsonProperty("lock_mode") @Nullable String lockMode,
      @ArgosUntrusted @JsonProperty("isolation_level") @Nullable String isolationLevel,
      @ArgosUntrusted @JsonProperty("transaction_name") @Nullable String transactionName,
      @Schema(description = "The query signature when the participant's statement is known")
          @Nullable String signature,
      @Schema(description = "The masked statement (normalized text, or the report's input buffer)")
          @ArgosUntrusted
          @Nullable String text) {}

  /** One lock resource of the graph. */
  @Schema(name = "DbmDeadlockGraphResource")
  public record GraphResource(
      @Schema(description = "The report's resource id, or r<n> when it has none") @ArgosUntrusted
          String id,
      @Schema(
              description =
                  "The report's element name: keylock, pagelock, objectlock, ridlock, hobtlock,"
                      + " databaselock, filelock, metadatalock, exchangeEvent, threadpool, ...")
          @ArgosUntrusted
          String type,
      @Schema(description = "database.schema.object as the report names it") @ArgosUntrusted
          @Nullable String object,
      @ArgosUntrusted @Nullable String index,
      @ArgosUntrusted @Nullable String mode,
      List<GraphHolder> owners,
      List<GraphHolder> waiters) {}

  /** An owner or waiter of a resource. */
  @Schema(name = "DbmDeadlockGraphHolder")
  public record GraphHolder(
      @ArgosUntrusted String process,
      @ArgosUntrusted @Nullable String mode,
      @Schema(description = "Waiters: wait or convert")
          @ArgosUntrusted
          @JsonProperty("request_type")
          @Nullable String requestType) {}

  /** A wait-for edge. */
  @Schema(name = "DbmDeadlockGraphEdge")
  public record GraphEdge(
      @ArgosUntrusted String waiter,
      @ArgosUntrusted String resource,
      @ArgosUntrusted String owner,
      @ArgosUntrusted @JsonProperty("waiter_mode") @Nullable String waiterMode,
      @ArgosUntrusted @JsonProperty("owner_mode") @Nullable String ownerMode) {}

  /**
   * The graph of a stored report, or null.
   *
   * @param report the masked report (XML), or null
   * @param truncated whether the stored report was cut (no graph then)
   * @param participants the participants of the row (signature and normalized text by session)
   */
  public static @Nullable Graph parse(
      @Nullable String report, boolean truncated, List<DbmViews.DeadlockProcess> participants) {
    if (report == null || truncated || report.indexOf("<deadlock") < 0) {
      return null;
    }
    try {
      return read(report, participants);
    } catch (XMLStreamException | RuntimeException e) {
      return null;
    }
  }

  private static XMLInputFactory factory() {
    XMLInputFactory f = XMLInputFactory.newFactory();
    f.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    f.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, false);
    f.setProperty(XMLInputFactory.IS_COALESCING, true);
    setIfSupported(f, XMLConstants.ACCESS_EXTERNAL_DTD, "");
    setIfSupported(f, XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    return f;
  }

  private static void setIfSupported(XMLInputFactory f, String name, String value) {
    try {
      f.setProperty(name, value);
    } catch (IllegalArgumentException e) {
      // A factory without the property: SUPPORT_DTD off already keeps external access away.
    }
  }

  /** Builder state of one process. */
  private static final class P {
    final Map<String, String> attributes = new HashMap<>();
    @Nullable String inputbuf;
  }

  /** Builder state of one resource. */
  private static final class R {
    String id = "";
    String type = "";
    final Map<String, String> attributes = new HashMap<>();
    final List<GraphHolder> owners = new ArrayList<>();
    final List<GraphHolder> waiters = new ArrayList<>();
  }

  private static Graph read(String report, List<DbmViews.DeadlockProcess> participants)
      throws XMLStreamException {
    XMLStreamReader x = FACTORY.createXMLStreamReader(new StringReader(report));
    try {
      Set<String> victims = new LinkedHashSet<>();
      Map<String, P> processes = new LinkedHashMap<>();
      List<R> resources = new ArrayList<>();
      boolean truncated = false;
      boolean seenDeadlock = false;
      int deadlockDepth = -1;
      int depth = 0;
      // The section of the deadlock element the reader is in.
      String section = "";
      P process = null;
      int processDepth = -1;
      boolean inInputbuf = false;
      StringBuilder text = new StringBuilder();
      R resource = null;
      int resourceDepth = -1;
      int events = 0;
      while (x.hasNext()) {
        if (++events > MAX_EVENTS) {
          throw new XMLStreamException("too many events");
        }
        int e = x.next();
        if (e == XMLStreamConstants.DTD || e == XMLStreamConstants.ENTITY_REFERENCE) {
          // A document type declaration or an unexpanded entity: refused.
          throw new XMLStreamException("document type declarations are not accepted");
        }
        if (e == XMLStreamConstants.START_ELEMENT) {
          depth++;
          String name = x.getLocalName();
          if (deadlockDepth < 0) {
            if (name.equals("deadlock") && !seenDeadlock) {
              seenDeadlock = true;
              deadlockDepth = depth;
              String v = attribute(x, "victim");
              if (v != null) {
                victims.add(v);
              }
            }
            continue;
          }
          if (depth == deadlockDepth + 1) {
            section = name;
            continue;
          }
          switch (section) {
            case "victim-list" -> {
              if (name.equals("victimProcess")) {
                String id = attribute(x, "id");
                if (id != null) {
                  victims.add(id);
                }
              }
            }
            case "process-list" -> {
              if (depth == deadlockDepth + 2 && name.equals("process")) {
                String id = attribute(x, "id");
                if (id != null && !processes.containsKey(id)) {
                  if (processes.size() >= MAX_PROCESSES) {
                    truncated = true;
                  } else {
                    process = new P();
                    for (int i = 0; i < x.getAttributeCount(); i++) {
                      process.attributes.put(
                          x.getAttributeLocalName(i), cut(x.getAttributeValue(i), MAX_VALUE_CHARS));
                    }
                    processes.put(id, process);
                    processDepth = depth;
                  }
                }
              } else if (process != null && name.equals("inputbuf")) {
                inInputbuf = true;
                text.setLength(0);
              }
            }
            case "resource-list" -> {
              if (depth == deadlockDepth + 2) {
                if (resources.size() >= MAX_RESOURCES) {
                  truncated = true;
                } else {
                  resource = new R();
                  resource.type = cut(name, 64);
                  for (int i = 0; i < x.getAttributeCount(); i++) {
                    resource.attributes.put(
                        x.getAttributeLocalName(i), cut(x.getAttributeValue(i), MAX_VALUE_CHARS));
                  }
                  String id = resource.attributes.get("id");
                  resource.id = id == null || id.isEmpty() ? "r" + resources.size() : id;
                  resources.add(resource);
                  resourceDepth = depth;
                }
              } else if (resource != null) {
                if (name.equals("owner") || name.equals("waiter")) {
                  String id = attribute(x, "id");
                  List<GraphHolder> list =
                      name.equals("owner") ? resource.owners : resource.waiters;
                  if (id != null) {
                    if (list.size() >= MAX_HOLDERS) {
                      truncated = true;
                    } else {
                      list.add(
                          new GraphHolder(
                              cut(id, MAX_VALUE_CHARS),
                              attribute(x, "mode"),
                              name.equals("waiter") ? attribute(x, "requestType") : null));
                    }
                  }
                }
              }
            }
            default -> {}
          }
        } else if (e == XMLStreamConstants.CHARACTERS || e == XMLStreamConstants.CDATA) {
          if (inInputbuf && text.length() < MAX_TEXT_CHARS) {
            text.append(x.getText());
          }
        } else if (e == XMLStreamConstants.END_ELEMENT) {
          String name = x.getLocalName();
          if (inInputbuf && name.equals("inputbuf") && process != null) {
            String t = text.toString().strip().replaceAll("\\s+", " ");
            process.inputbuf = t.isEmpty() ? null : cut(t, MAX_TEXT_CHARS);
            inInputbuf = false;
          }
          if (depth == processDepth) {
            process = null;
            processDepth = -1;
          }
          if (depth == resourceDepth) {
            resource = null;
            resourceDepth = -1;
          }
          if (deadlockDepth > 0 && depth == deadlockDepth + 1) {
            section = "";
          }
          if (depth == deadlockDepth) {
            deadlockDepth = -2;
          }
          depth--;
        }
      }
      if (!seenDeadlock || (processes.isEmpty() && resources.isEmpty())) {
        throw new XMLStreamException("no deadlock document");
      }
      return graph(victims, processes, resources, truncated, participants);
    } finally {
      x.close();
    }
  }

  private static Graph graph(
      Set<String> victimIds,
      Map<String, P> processes,
      List<R> resources,
      boolean truncatedBefore,
      List<DbmViews.DeadlockProcess> participants) {
    boolean truncated = truncatedBefore;
    Map<String, DbmViews.DeadlockProcess> bySession = new HashMap<>();
    for (DbmViews.DeadlockProcess p : participants) {
      bySession.putIfAbsent(p.sessionId(), p);
    }
    List<GraphProcess> outProcesses = new ArrayList<>(processes.size());
    List<String> victims = new ArrayList<>();
    List<String> survivors = new ArrayList<>();
    for (Map.Entry<String, P> e : processes.entrySet()) {
      String id = cut(e.getKey(), MAX_VALUE_CHARS);
      Map<String, String> a = e.getValue().attributes;
      String spid = blankToNull(a.get("spid"));
      DbmViews.DeadlockProcess known = spid == null ? null : bySession.get(spid);
      boolean victim = victimIds.contains(e.getKey());
      if (victim) {
        victims.add(id);
      } else {
        survivors.add(id);
      }
      String database = blankToNull(a.get("currentdbname"));
      if (database == null && known != null) {
        database = blankToNull(known.database());
      }
      String text = known != null && known.text() != null ? known.text() : e.getValue().inputbuf;
      outProcesses.add(
          new GraphProcess(
              id,
              spid,
              victim,
              database,
              blankToNull(a.get("loginname")),
              blankToNull(a.get("clientapp")),
              blankToNull(a.get("waitresource")),
              number(a.get("waittime")),
              blankToNull(a.get("lockMode")),
              blankToNull(a.get("isolationlevel")),
              blankToNull(a.get("transactionname")),
              known == null ? null : known.signature(),
              text));
    }
    // A victim named only by the victim list (its process cut by the cap) still counts.
    for (String v : victimIds) {
      String id = cut(v, MAX_VALUE_CHARS);
      if (!victims.contains(id) && !processes.containsKey(v)) {
        victims.add(id);
      }
    }
    List<GraphResource> outResources = new ArrayList<>(resources.size());
    List<GraphEdge> edges = new ArrayList<>();
    Set<String> seenEdges = new LinkedHashSet<>();
    for (R r : resources) {
      outResources.add(
          new GraphResource(
              cut(r.id, MAX_VALUE_CHARS),
              r.type,
              blankToNull(r.attributes.get("objectname")),
              blankToNull(r.attributes.get("indexname")),
              blankToNull(r.attributes.get("mode")),
              List.copyOf(r.owners),
              List.copyOf(r.waiters)));
      for (GraphHolder w : r.waiters) {
        for (GraphHolder o : r.owners) {
          if (w.process().equals(o.process())) {
            continue;
          }
          String key = w.process() + "\u0000" + r.id + "\u0000" + o.process();
          if (!seenEdges.add(key)) {
            continue;
          }
          if (edges.size() >= MAX_EDGES) {
            truncated = true;
            continue;
          }
          edges.add(
              new GraphEdge(
                  w.process(), cut(r.id, MAX_VALUE_CHARS), o.process(), w.mode(), o.mode()));
        }
      }
    }
    return new Graph(
        List.copyOf(victims),
        List.copyOf(survivors),
        List.copyOf(outProcesses),
        List.copyOf(outResources),
        List.copyOf(edges),
        truncated);
  }

  private static @Nullable String attribute(XMLStreamReader x, String name) {
    String v = x.getAttributeValue(null, name);
    return v == null || v.isBlank() ? null : cut(v, MAX_VALUE_CHARS);
  }

  private static @Nullable Long number(@Nullable String v) {
    if (v == null || v.isBlank() || v.length() > 18) {
      return null;
    }
    try {
      long n = Long.parseLong(v.strip());
      return n < 0 ? null : n;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static @Nullable String blankToNull(@Nullable String v) {
    return v == null || v.isBlank() ? null : v;
  }

  private static String cut(String v, int max) {
    return v.length() <= max ? v : v.substring(0, max);
  }
}
