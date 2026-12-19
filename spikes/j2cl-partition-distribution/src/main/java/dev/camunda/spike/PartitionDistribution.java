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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import jsinterop.annotations.JsType;

/**
 * Thin JsInterop facade over the unchanged Zeebe distributors. Everything crossing the JS boundary
 * is a primitive or a String; the result is a JSON document.
 *
 * <p>JS usage (see the .native.js file, which installs the global): {@code
 * zeebe.PartitionDistribution.distribute(3, 3, 6, "", false)}.
 */
@JsType
public final class PartitionDistribution {

  private PartitionDistribution() {}

  /**
   * @param partitionCount number of partitions (ids 1..partitionCount)
   * @param replicationFactor replication factor
   * @param clusterSize number of brokers (node ids 0..clusterSize-1)
   * @param zones empty for the plain round-robin distributor, otherwise "name:replicas:priority"
   *     entries separated by commas, in configured order, for the zone-aware distributor
   * @param zonedMembers only relevant with zones: false = bare member ids ("0", "1", ...; the state
   *     before/during a zone migration), true = zone-qualified ids ("us_0", "eu_0", ...) laid out
   *     with the same slot arithmetic as {@link ZoneLayout}
   * @return JSON: {"partitions":[{"id":1,"primary":"0","members":[..],"priorities":{"0":3}}]} or
   *     {"error":"..."}
   */
  public static String distribute(
      final int partitionCount,
      final int replicationFactor,
      final int clusterSize,
      final String zones,
      final boolean zonedMembers) {
    try {
      final List<ZoneSpec> zoneSpecs = parseZones(zones);
      final PartitionDistributor distributor =
          zoneSpecs.isEmpty()
              ? new RoundRobinPartitionDistributor()
              : new ZoneAwarePartitionDistributor(zoneSpecs);

      final Set<MemberId> members = memberSet(clusterSize, zoneSpecs, zonedMembers);
      final List<PartitionId> partitionIds = new ArrayList<>();
      for (int p = 1; p <= partitionCount; p++) {
        partitionIds.add(new PartitionId("default", p));
      }

      final Set<PartitionMetadata> result =
          distributor.distributePartitions(members, partitionIds, replicationFactor);
      return toJson(result);
    } catch (final RuntimeException e) {
      return "{\"error\":" + quote(String.valueOf(e.getMessage())) + "}";
    }
  }

  /**
   * The broker ids {@link #distribute} uses for the given layout, comma separated, in node order.
   * Lets a UI show brokers that end up with no partitions.
   */
  public static String members(
      final int clusterSize, final String zones, final boolean zonedMembers) {
    final List<MemberId> sorted =
        new ArrayList<>(memberSet(clusterSize, parseZones(zones), zonedMembers));
    sorted.sort(MemberId.ID_COMPARATOR);
    final StringBuilder sb = new StringBuilder();
    for (final MemberId m : sorted) {
      sb.append(sb.length() == 0 ? "" : ",").append(m.id());
    }
    return sb.toString();
  }

  private static Set<MemberId> memberSet(
      final int clusterSize, final List<ZoneSpec> zoneSpecs, final boolean zonedMembers) {
    final Set<MemberId> members = new HashSet<>();
    for (int i = 0; i < clusterSize; i++) {
      if (zoneSpecs.isEmpty() || !zonedMembers) {
        members.add(MemberId.from(i));
      } else {
        final int zoneCount = zoneSpecs.size();
        final String zone = zoneSpecs.get(ZoneLayout.zoneRankForBareNodeIdx(i, zoneCount)).name();
        members.add(MemberId.from(zone, ZoneLayout.localNodeIdxForBareNodeIdx(i, zoneCount)));
      }
    }
    return members;
  }

  private static List<ZoneSpec> parseZones(final String zones) {
    final List<ZoneSpec> specs = new ArrayList<>();
    if (zones == null || zones.trim().isEmpty()) {
      return specs;
    }
    for (final String entry : zones.split(",")) {
      final String[] parts = entry.trim().split(":");
      specs.add(new ZoneSpec(parts[0], Integer.parseInt(parts[1]), Integer.parseInt(parts[2])));
    }
    return specs;
  }

  private static String toJson(final Set<PartitionMetadata> result) {
    final List<PartitionMetadata> sorted = new ArrayList<>(result);
    sorted.sort((a, b) -> a.id().compareTo(b.id()));
    final StringBuilder sb = new StringBuilder("{\"partitions\":[");
    boolean firstPartition = true;
    for (final PartitionMetadata p : sorted) {
      if (!firstPartition) {
        sb.append(',');
      }
      firstPartition = false;
      final List<MemberId> members = new ArrayList<>(p.members());
      members.sort(MemberId.ID_COMPARATOR);
      sb.append("{\"id\":").append(p.id().number());
      sb.append(",\"primary\":").append(quote(p.getPrimary().get().id()));
      sb.append(",\"members\":[");
      for (int i = 0; i < members.size(); i++) {
        sb.append(i == 0 ? "" : ",").append(quote(members.get(i).id()));
      }
      sb.append("],\"priorities\":{");
      for (int i = 0; i < members.size(); i++) {
        sb.append(i == 0 ? "" : ",")
            .append(quote(members.get(i).id()))
            .append(':')
            .append(p.getPriority(members.get(i)));
      }
      sb.append("}}");
    }
    return sb.append("]}").toString();
  }

  private static String quote(final String s) {
    return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }
}
