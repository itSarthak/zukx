package com.zukx.features.mcp;

import io.quarkiverse.mcp.server.McpConnection;
import io.quarkiverse.mcp.server.runtime.ConnectionManager;
import io.quarkiverse.mcp.server.runtime.McpConnectionBase;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * What each account holds in the server: its live sessions and its requests still open. The library
 * keeps a session until it has been idle for the configured time and does not count them, so the
 * account's least recently used one is closed when it opens one too many. A closed session costs
 * its client nothing: an unknown session id is accepted.
 */
@ApplicationScoped
public class McpSessions {
  @Inject ConnectionManager connections;

  @ConfigProperty(name = "zukx.mcp.limit.sessions", defaultValue = "10")
  int sessionLimit;

  @ConfigProperty(name = "zukx.mcp.limit.open-requests", defaultValue = "20")
  int openLimit;

  /** Session ids per account, the least recently used first. */
  private final Map<UUID, LinkedHashSet<String>> sessions = new ConcurrentHashMap<>();

  private final Map<UUID, Integer> open = new ConcurrentHashMap<>();

  /** Counts a request as open until {@link #leave}; false if the account has too many already. */
  boolean enter(UUID account) {
    boolean[] entered = new boolean[1];
    open.compute(
        account,
        (key, count) -> {
          int now = count == null ? 0 : count;
          entered[0] = now < openLimit;
          return entered[0] ? Integer.valueOf(now + 1) : count;
        });
    return entered[0];
  }

  void leave(UUID account) {
    open.computeIfPresent(account, (key, count) -> count > 1 ? Integer.valueOf(count - 1) : null);
  }

  /** Marks a session as just used; one that is not this account's is ignored. */
  void used(UUID account, String session) {
    sessions.computeIfPresent(
        account,
        (key, ids) -> {
          if (ids.remove(session)) {
            ids.add(session);
          }
          return ids;
        });
  }

  /** Records a session the server has just issued and closes the ones over the limit. */
  void opened(UUID account, String session) {
    sessions.compute(
        account,
        (key, existing) -> {
          var ids = existing == null ? new LinkedHashSet<String>() : existing;
          ids.removeIf(id -> !connections.has(id));
          if (connections.has(session)) {
            ids.add(session);
          }
          while (ids.size() > sessionLimit) {
            String oldest = ids.removeFirst();
            connections.remove(oldest);
          }
          return ids;
        });
  }

  /**
   * Removes connections that will never be used: a message the library rejects, or one that is not
   * a request, can leave a connection that was never initialized and that no client has an id for.
   */
  void discardAbandoned() {
    var abandoned = new ArrayList<String>();
    for (McpConnectionBase connection : connections) {
      if (!connection.isTransient() && connection.status() == McpConnection.Status.NEW) {
        abandoned.add(connection.id());
      }
    }
    abandoned.forEach(connections::remove);
  }

  /** Forgets sessions that have expired, so the map cannot grow with accounts that left. */
  @Scheduled(every = "5m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void forgetExpired() {
    for (UUID account : sessions.keySet()) {
      sessions.computeIfPresent(
          account,
          (key, ids) -> {
            ids.removeIf(id -> !connections.has(id));
            return ids.isEmpty() ? null : ids;
          });
    }
  }
}
