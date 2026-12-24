/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.clusterbehavior;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.protocol.impl.record.VersionInfo;
import io.camunda.zeebe.stream.api.IncompatibleStateException;
import io.camunda.zeebe.util.SemanticVersion;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Checks that this binary can run a partition with the committed cluster behavior. It cannot if the
 * committed set has a capability that this binary does not support, or if the committed behavior
 * version is newer than this binary's version. The version check is skipped if either version is
 * unknown or if {@code versionCheckRestrictionEnabled} is off.
 */
@NullMarked
public final class CommittedClusterBehaviorCheck {

  private final int partitionId;
  private final ClusterBehavior supported;
  private final boolean versionCheckRestrictionEnabled;

  /**
   * @param supported the whole catalog of this binary with its version, not the enabled behavior
   */
  public CommittedClusterBehaviorCheck(
      final int partitionId,
      final ClusterBehavior supported,
      final boolean versionCheckRestrictionEnabled) {
    this.partitionId = partitionId;
    this.supported = supported;
    this.versionCheckRestrictionEnabled = versionCheckRestrictionEnabled;
  }

  /**
   * @throws IncompatibleStateException if this binary cannot run the partition with the committed
   *     cluster behavior
   */
  public void check(final ClusterBehavior committed) {
    final boolean versionCheckFailed = failsVersionCheck(committed);
    if (ClusterBehavior.isSuperset(supported, committed) && !versionCheckFailed) {
      return;
    }

    final var minimumVersion = minimumVersion(committed);
    throw new IncompatibleStateException(
        reason(committed, versionCheckFailed, minimumVersion), minimumVersion);
  }

  private boolean failsVersionCheck(final ClusterBehavior committed) {
    return versionCheckRestrictionEnabled
        && !isUnknown(supported.behaviorVersion())
        && !isUnknown(committed.behaviorVersion())
        && committed.behaviorVersion().compareTo(supported.behaviorVersion()) > 0;
  }

  private String reason(
      final ClusterBehavior committed,
      final boolean versionCheckFailed,
      final @Nullable VersionInfo minimumVersion) {
    final var reason =
        new StringBuilder("Partition ")
            .append(partitionId)
            .append(" cannot replay committed cluster behavior: committed behavior version ")
            .append(committed.behaviorVersion())
            .append(", binary version ")
            .append(supported.behaviorVersion())
            .append("; unknown capabilities [")
            .append(unknownCapabilities(committed))
            .append(']');
    if (versionCheckFailed) {
      reason.append("; committed behavior version is newer than the binary version");
    } else if (!versionCheckRestrictionEnabled) {
      reason.append("; version check skipped because versionCheckRestrictionEnabled=false");
    }
    reason.append(". Upgrade to a compatible broker");
    if (minimumVersion != null) {
      reason.append(", version ").append(minimumVersion).append(" or newer");
    }
    return reason.append('.').toString();
  }

  /** The unknown ordinals in ascending order, with each consecutive run written as a range. */
  private String unknownCapabilities(final ClusterBehavior committed) {
    final var runs = new Runs();
    final long supportedEnd = supported.lastSupportedCapability();
    final long committedEnd = committed.lastSupportedCapability();

    // every ordinal below supported.firstUnsupportedCapability() is supported
    for (long ordinal = supported.firstUnsupportedCapability();
        ordinal <= Math.min(supportedEnd, committedEnd);
        ordinal++) {
      if (committed.isCapabilityEnabled((int) ordinal)
          && !supported.isCapabilityEnabled((int) ordinal)) {
        runs.add(ordinal, ordinal);
      }
    }

    // above supportedEnd, every committed ordinal is unknown
    final long from = supportedEnd + 1;
    runs.add(from, committed.firstUnsupportedCapability() - 1L);
    final long storedFrom = Math.max(from, committed.firstUnsupportedCapability());
    final long[] words = committed.capabilityBitmask();
    for (int index = 0; index < words.length; index++) {
      final long wordStart = (long) (committed.firstWord() + index) * Long.SIZE;
      long word = words[index];
      while (word != 0) {
        final long ordinal = wordStart + Long.numberOfTrailingZeros(word);
        word &= word - 1;
        if (ordinal >= storedFrom) {
          runs.add(ordinal, ordinal);
        }
      }
    }
    return runs.finish();
  }

  /**
   * The lowest version a broker must run to replace this one: newer than this binary, and at least
   * the committed behavior version. {@code null} if this binary's version is unknown, because then
   * no version is known to be newer.
   */
  private @Nullable VersionInfo minimumVersion(final ClusterBehavior committed) {
    final var binaryVersion = supported.behaviorVersion();
    if (isUnknown(binaryVersion)) {
      return null;
    }

    final var nextPatch =
        new SemanticVersion(
            binaryVersion.major(), binaryVersion.minor(), binaryVersion.patch() + 1, null, null);
    final var committedVersion = committed.behaviorVersion();
    final var minimum = committedVersion.compareTo(nextPatch) > 0 ? committedVersion : nextPatch;
    return new VersionInfo(minimum.major(), minimum.minor(), minimum.patch());
  }

  private static boolean isUnknown(final SemanticVersion version) {
    return ClusterBehavior.UNKNOWN_VERSION.equals(version);
  }

  /** Joins ascending, disjoint ranges of ordinals, merging adjacent ones. */
  private static final class Runs {
    private final StringBuilder text = new StringBuilder();
    private long start = -1;
    private long end = -1;

    void add(final long from, final long to) {
      if (from > to) {
        return;
      }
      if (end >= 0 && from == end + 1) {
        end = to;
        return;
      }
      append();
      start = from;
      end = to;
    }

    String finish() {
      append();
      return text.toString();
    }

    private void append() {
      if (start < 0) {
        return;
      }
      if (!text.isEmpty()) {
        text.append(", ");
      }
      text.append(start);
      if (end > start) {
        text.append('-').append(end);
      }
    }
  }
}
