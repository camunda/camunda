/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.dynamic.config.PersistedCurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.impl.serializer.ProtoBufSerializer;
import java.nio.file.Path;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads, without starting the cluster configuration manager, how many partitions the persisted
 * cluster configuration assigns to a member. It is meant for decisions that are needed before the
 * manager (an actor) can run, such as sizing the actor scheduler.
 */
public final class AssignedPartitionsReader {
  private static final Logger LOG = LoggerFactory.getLogger(AssignedPartitionsReader.class);

  private AssignedPartitionsReader() {}

  /**
   * Counts, per partition group (physical tenant), the partitions of that group that are assigned
   * to the member, in any partition state (for example also {@code JOINING}).
   *
   * @param dataDirectory the data directory that holds the persisted cluster configuration
   * @param memberId the member to count the partitions of
   * @return the counts, or an empty map when they cannot be known: there is no file, the persisted
   *     configuration is uninitialized or cannot be read, or the member does not appear in any
   *     partition group. A member that appears in a group with no partitions counts as known, with
   *     a count of zero for that group, so an empty map always means unknown.
   */
  public static Map<String, Integer> readPartitionCounts(
      final Path dataDirectory, final MemberId memberId) {
    final var file = dataDirectory.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME);
    try {
      final var configuration =
          PersistedCurrentClusterConfiguration.ofFile(file, new ProtoBufSerializer())
              .getConfiguration();
      if (configuration.isUninitialized()) {
        return Map.of();
      }

      return configuration.partitionCountsByTenant(memberId);
    } catch (final Exception e) {
      LOG.warn("Failed to read the assigned partitions of member {} from '{}'", memberId, file, e);
      return Map.of();
    }
  }
}
