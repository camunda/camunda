/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log;

import io.atomix.raft.RaftCommitListener;
import io.atomix.raft.partition.impl.RaftPartitionServer;
import io.atomix.raft.storage.log.RaftLogReader;

/**
 * The committed entries of the system partition's log, which the state machine applies. It is the
 * part of the Raft server that the state machine uses, so that a test can stand in a log.
 */
public interface CommittedLog {

  /** Opens a reader over the committed entries, from the start of the log. */
  RaftLogReader openReader();

  /** Calls the listener on every role whenever the commit index advances; it may skip indexes. */
  void addCommitListener(RaftCommitListener listener);

  void removeCommitListener(RaftCommitListener listener);

  static CommittedLog of(final RaftPartitionServer server) {
    return new CommittedLog() {
      @Override
      public RaftLogReader openReader() {
        return server.openReader();
      }

      @Override
      public void addCommitListener(final RaftCommitListener listener) {
        server.addCommitListener(listener);
      }

      @Override
      public void removeCommitListener(final RaftCommitListener listener) {
        server.removeCommitListener(listener);
      }
    };
  }
}
