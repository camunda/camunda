/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft;

import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

final class RaftTestLeader {
  private RaftTestLeader() {}

  /** A leader can accept writes only after the role transition has been announced. */
  static RaftServer await(final List<RaftServer> candidates) {
    final var ready = new CompletableFuture<RaftServer>();
    final var listeners = new HashMap<RaftServer, RaftRoleChangeListener>();
    try {
      for (final var server : candidates) {
        final RaftRoleChangeListener listener =
            (role, term) -> {
              if (role == RaftServer.Role.LEADER) {
                ready.complete(server);
              }
            };
        listeners.put(server, listener);
        server.addRoleChangeListener(listener);
      }
      return ready.orTimeout(30, TimeUnit.SECONDS).join();
    } finally {
      // the add runs on the Raft thread, so the remove must run there too to come after it
      listeners.forEach(
          (server, listener) ->
              server
                  .getContext()
                  .getThreadContext()
                  .execute(() -> server.removeRoleChangeListener(listener)));
    }
  }
}
