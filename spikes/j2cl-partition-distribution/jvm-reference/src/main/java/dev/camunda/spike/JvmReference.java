/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package dev.camunda.spike;

import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionMetadata;
import io.camunda.cluster.PartitionId;
import io.camunda.cluster.ZoneLayout;
import io.camunda.zeebe.dynamic.config.PartitionDistributor;
import io.camunda.zeebe.dynamic.config.state.PartitionDistributorConfig.ZoneSpec;
import io.camunda.zeebe.dynamic.config.util.RoundRobinPartitionDistributor;
import io.camunda.zeebe.dynamic.config.util.ZoneAwarePartitionDistributor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Runs the real, unmodified distributors on the JVM for every case in the input file and writes one
 * canonical JSON document per line, in the same format as the J2CL facade.
 *
 * <p>Input line (tab separated): partitionCount, replicationFactor, clusterSize, zones, zoned.
 */
public final class JvmReference {

  public static void main(final String[] args) throws Exception {
    final List<String> out = new ArrayList<>();
    for (final String line : Files.readAllLines(Path.of(args[0]))) {
      if (line.isBlank()) {
        continue;
      }
      final String[] f = line.split("\t", -1);
      out.add(
          run(
              Integer.parseInt(f[0]),
              Integer.parseInt(f[1]),
              Integer.parseInt(f[2]),
              f[3],
              Boolean.parseBoolean(f[4])));
    }
    Files.write(Path.of(args[1]), out);
    System.out.println("wrote " + out.size() + " results to " + args[1]);
  }

  static String run(
      final int partitionCount,
      final int replicationFactor,
      final int clusterSize,
      final String zones,
      final boolean zoned) {
    try {
      final List<ZoneSpec> specs =
          zones.isBlank()
              ? List.of()
              : Arrays.stream(zones.split(","))
                  .map(e -> e.trim().split(":"))
                  .map(p -> new ZoneSpec(p[0], Integer.parseInt(p[1]), Integer.parseInt(p[2])))
                  .toList();
      final PartitionDistributor distributor =
          specs.isEmpty()
              ? new RoundRobinPartitionDistributor()
              : new ZoneAwarePartitionDistributor(specs);

      final Set<MemberId> members = new HashSet<>();
      for (int i = 0; i < clusterSize; i++) {
        if (specs.isEmpty() || !zoned) {
          members.add(MemberId.from(i));
        } else {
          members.add(
              MemberId.from(
                  specs.get(ZoneLayout.zoneRankForBareNodeIdx(i, specs.size())).name(),
                  ZoneLayout.localNodeIdxForBareNodeIdx(i, specs.size())));
        }
      }
      final List<PartitionId> ids = new ArrayList<>();
      for (int p = 1; p <= partitionCount; p++) {
        ids.add(new PartitionId("default", p));
      }
      final var result = distributor.distributePartitions(members, ids, replicationFactor);
      return json(result);
    } catch (final RuntimeException e) {
      return "{\"error\":" + q(String.valueOf(e.getMessage())) + "}";
    }
  }

  private static String json(final Set<PartitionMetadata> result) {
    return "{\"partitions\":["
        + result.stream()
            .sorted(Comparator.comparing(PartitionMetadata::id))
            .map(
                p -> {
                  final var members = p.members().stream().sorted(MemberId.ID_COMPARATOR).toList();
                  return "{\"id\":"
                      + p.id().number()
                      + ",\"primary\":"
                      + q(p.getPrimary().orElseThrow().id())
                      + ",\"members\":["
                      + members.stream().map(m -> q(m.id())).collect(Collectors.joining(","))
                      + "],\"priorities\":{"
                      + members.stream()
                          .map(m -> q(m.id()) + ":" + p.getPriority(m))
                          .collect(Collectors.joining(","))
                      + "}}";
                })
            .collect(Collectors.joining(","))
        + "]}";
  }

  private static String q(final String s) {
    return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }
}
