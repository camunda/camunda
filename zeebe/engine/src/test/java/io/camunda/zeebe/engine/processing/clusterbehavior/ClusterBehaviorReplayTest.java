/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.clusterbehavior;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.VersionInfo;
import io.camunda.zeebe.protocol.impl.record.value.clusterbehavior.ClusterBehaviorRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.intent.ClockIntent;
import io.camunda.zeebe.protocol.record.intent.ClusterBehaviorIntent;
import io.camunda.zeebe.stream.api.IncompatibleStateException;
import io.camunda.zeebe.stream.impl.StreamProcessor.Phase;
import io.camunda.zeebe.stream.impl.StreamProcessorMode;
import io.camunda.zeebe.util.SemanticVersion;
import io.camunda.zeebe.util.VersionUtil;
import io.camunda.zeebe.util.health.HealthStatus;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameter;
import org.junit.runners.Parameterized.Parameters;

@NullMarked
@RunWith(Parameterized.class)
public final class ClusterBehaviorReplayTest {

  @Parameter public StreamProcessorMode mode;

  private final AtomicReference<@Nullable IncompatibleStateException> forwardedIncompatibility =
      new AtomicReference<>();

  @Rule
  public final EngineRule engine =
      EngineRule.singlePartition().withOnIncompatibleState(forwardedIncompatibility::set);

  @Parameters(name = "{0}")
  public static List<StreamProcessorMode> modes() {
    return List.of(StreamProcessorMode.PROCESSING, StreamProcessorMode.REPLAY);
  }

  @Test
  public void shouldStopAtTheFirstUnsupportedCommitInOneBatchByDefault() {
    // given
    final var supported =
        ClusterBehavior.of(
            VersionUtil.getSemanticVersion().orElse(ClusterBehavior.UNKNOWN_VERSION),
            CapabilityCatalog.values());
    final var binaryVersion = supported.behaviorVersion();
    final int unknownOrdinal = supported.lastSupportedCapability() + 1;
    assertThat(binaryVersion)
        .describedAs("the binary version resolves from zeebe-util.properties")
        .isNotEqualTo(ClusterBehavior.UNKNOWN_VERSION);
    final var supportedPlusUnknown =
        IntStream.concat(
                Arrays.stream(CapabilityCatalog.values()).mapToInt(CapabilityCatalog::getValue),
                IntStream.of(unknownOrdinal))
            .toArray();
    engine.stop();
    // Share one command's source position so a batch-end check would miss the middle commit.
    engine.writeRecords(
        RecordToWrite.command()
            .clusterBehavior(
                ClusterBehaviorIntent.COMMIT,
                new ClusterBehaviorRecord().setClusterBehavior(supported)),
        RecordToWrite.event()
            .clusterBehavior(
                ClusterBehaviorIntent.COMMITTED,
                new ClusterBehaviorRecord().setClusterBehavior(supported))
            .key(Protocol.encodePartitionId(1, 101))
            .causedBy(0),
        RecordToWrite.event()
            .clusterBehavior(
                ClusterBehaviorIntent.COMMITTED,
                new ClusterBehaviorRecord()
                    .setClusterBehavior(
                        ClusterBehavior.ofOrdinals(binaryVersion, supportedPlusUnknown)))
            .key(Protocol.encodePartitionId(1, 102))
            .causedBy(0),
        RecordToWrite.event()
            .clusterBehavior(
                ClusterBehaviorIntent.COMMITTED,
                new ClusterBehaviorRecord().setClusterBehavior(supported))
            .key(Protocol.encodePartitionId(1, 103))
            .causedBy(0));

    // when
    engine.start(mode, false);

    // then
    assertStopped(
        "binary %s must stop on the middle commit missing only ordinal %d"
            .formatted(binaryVersion, unknownOrdinal),
        ("Partition 1 cannot replay committed cluster behavior: committed behavior version %s,"
                + " binary version %s; unknown capabilities [%d]. Upgrade to a compatible broker,"
                + " version %s or newer.")
            .formatted(
                binaryVersion,
                binaryVersion,
                unknownOrdinal,
                new SemanticVersion(
                    binaryVersion.major(),
                    binaryVersion.minor(),
                    binaryVersion.patch() + 1,
                    null,
                    null)),
        new VersionInfo(binaryVersion.major(), binaryVersion.minor(), binaryVersion.patch() + 1));
  }

  @Test
  public void shouldStopBeforeReplayingASupportedReplacement() {
    // given
    final var committed =
        engine
            .clusterBehavior()
            .withClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 1, 200))
            .commit();
    assertThat(committed.getRecordType()).isEqualTo(RecordType.EVENT);
    engine.awaitStateCommitFor(committed);
    engine.snapshot();
    engine.stop();
    engine.writeRecords(committedBatch(201, ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2)));
    engine.withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2));

    // when
    engine.start(mode, false);

    // then
    assertStopped(
        "the snapshot's commit is checked before the supported tail replaces it",
        "Partition 1 cannot replay committed cluster behavior: committed behavior version 8.11.0,"
            + " binary version 8.11.0; unknown capabilities [1, 200]. Upgrade to a compatible"
            + " broker, version 8.11.1 or newer.",
        new VersionInfo(8, 11, 1));
  }

  @Test
  public void shouldReportUnknownCapabilitiesInThePrefixAndStoredWordsOfASnapshotWithoutATail() {
    // given
    final var committed =
        engine
            .clusterBehavior()
            .withClusterBehavior(
                ClusterBehavior.ofOrdinals(
                    version("8.11.0"), IntStream.rangeClosed(0, 64).toArray()))
            .commit();
    assertThat(committed.getRecordType()).isEqualTo(RecordType.EVENT);
    engine.awaitStateCommitFor(committed);
    engine.snapshot();
    engine.stop();
    engine.withSupportedClusterBehavior(
        ClusterBehavior.ofOrdinals(
            version("8.11.0"),
            IntStream.concat(IntStream.of(0), IntStream.rangeClosed(2, 63)).toArray()));

    // when
    engine.start(mode, false);

    // then
    assertStopped(
        "the snapshot's commit is checked on recovery without a tail: ordinal 1 is only implied by"
            + " the stored prefix, ordinal 64 is in a stored word",
        "Partition 1 cannot replay committed cluster behavior: committed behavior version 8.11.0,"
            + " binary version 8.11.0; unknown capabilities [1, 64]. Upgrade to a compatible"
            + " broker, version 8.11.1 or newer.",
        new VersionInfo(8, 11, 1));
  }

  @Test
  public void shouldStopOnAnUnknownCapabilityInsideTheSupportedRange() {
    // given
    engine.stop();
    engine.writeRecords(
        committedBatch(1501, ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 3, 4)));
    engine.withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2, 4));

    // when
    engine.start(mode, false);

    // then
    assertStopped(
        "ordinal 3 is unknown though the binary supports a higher one",
        "Partition 1 cannot replay committed cluster behavior: committed behavior version 8.11.0,"
            + " binary version 8.11.0; unknown capabilities [3]. Upgrade to a compatible broker,"
            + " version 8.11.1 or newer.",
        new VersionInfo(8, 11, 1));
  }

  @Test
  public void shouldStopOnUnknownCapabilitiesInASnapshotWhenTheVersionCheckIsDisabled() {
    // given
    final var committed =
        engine
            .clusterBehavior()
            .withClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 2, 3, 4))
            .commit();
    assertThat(committed.getRecordType()).isEqualTo(RecordType.EVENT);
    engine.awaitStateCommitFor(committed);
    engine.snapshot();
    engine.stop();
    engine
        .withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0))
        .withEngineConfig(cfg -> cfg.setVersionCheckRestrictionEnabled(false));

    // when
    engine.start(mode, false);

    // then
    assertStopped(
        "the disabled flag skips neither the snapshot's capability check nor the next patch as"
            + " minimum",
        "Partition 1 cannot replay committed cluster behavior: committed behavior version 8.11.0,"
            + " binary version 8.11.0; unknown capabilities [2-4]; version check skipped because"
            + " versionCheckRestrictionEnabled=false. Upgrade to a compatible broker, version"
            + " 8.11.1 or newer.",
        new VersionInfo(8, 11, 1));
  }

  @Test
  public void shouldStopOnANewerPatchVersion() {
    // given
    engine.stop();
    engine.writeRecords(committedBatch(301, ClusterBehavior.ofOrdinals(version("8.11.1"), 0, 2)));
    engine.withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2));

    // when
    engine.start(mode, false);

    // then
    assertStopped(
        "a newer patch version stops the binary even with the same capabilities",
        "Partition 1 cannot replay committed cluster behavior: committed behavior version 8.11.1,"
            + " binary version 8.11.0; unknown capabilities []; committed behavior version is"
            + " newer than the binary version. Upgrade to a compatible broker, version 8.11.1 or"
            + " newer.",
        new VersionInfo(8, 11, 1));
  }

  @Test
  public void shouldStopOnANewerMinorVersion() {
    // given
    engine.stop();
    engine.writeRecords(committedBatch(401, ClusterBehavior.ofOrdinals(version("8.12.0"))));
    engine.withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2));

    // when
    engine.start(mode, false);

    // then
    assertStopped(
        "a newer minor version stops the binary even with an empty set",
        "Partition 1 cannot replay committed cluster behavior: committed behavior version 8.12.0,"
            + " binary version 8.11.0; unknown capabilities []; committed behavior version is"
            + " newer than the binary version. Upgrade to a compatible broker, version 8.12.0 or"
            + " newer.",
        new VersionInfo(8, 12, 0));
  }

  @Test
  public void shouldStopOnANewerMajorVersion() {
    // given
    engine.stop();
    engine.writeRecords(committedBatch(501, ClusterBehavior.ofOrdinals(version("9.0.0"), 2)));
    engine.withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2));

    // when
    engine.start(mode, false);

    // then
    assertStopped(
        "a newer major version stops the binary even with a subset",
        "Partition 1 cannot replay committed cluster behavior: committed behavior version 9.0.0,"
            + " binary version 8.11.0; unknown capabilities []; committed behavior version is"
            + " newer than the binary version. Upgrade to a compatible broker, version 9.0.0 or"
            + " newer.",
        new VersionInfo(9, 0, 0));
  }

  @Test
  public void shouldStopOnANewerVersionInASnapshotWithoutATail() {
    // given
    final var committed =
        engine
            .clusterBehavior()
            .withClusterBehavior(ClusterBehavior.ofOrdinals(version("8.12.0")))
            .commit();
    assertThat(committed.getRecordType()).isEqualTo(RecordType.EVENT);
    engine.awaitStateCommitFor(committed);
    engine.snapshot();
    engine.stop();
    engine.withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2));

    // when
    engine.start(mode, false);

    // then
    assertStopped(
        "the snapshot's version is checked on recovery",
        "Partition 1 cannot replay committed cluster behavior: committed behavior version 8.12.0,"
            + " binary version 8.11.0; unknown capabilities []; committed behavior version is"
            + " newer than the binary version. Upgrade to a compatible broker, version 8.12.0 or"
            + " newer.",
        new VersionInfo(8, 12, 0));
  }

  @Test
  public void shouldReportBothUnknownCapabilitiesAndANewerVersion() {
    // given
    engine.stop();
    engine.writeRecords(
        committedBatch(601, ClusterBehavior.ofOrdinals(version("8.12.0"), 0, 1, 200)));
    engine.withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2));

    // when
    engine.start(mode, false);

    // then
    assertStopped(
        "both checks fail and the committed version is the minimum",
        "Partition 1 cannot replay committed cluster behavior: committed behavior version 8.12.0,"
            + " binary version 8.11.0; unknown capabilities [1, 200]; committed behavior version"
            + " is newer than the binary version. Upgrade to a compatible broker, version 8.12.0"
            + " or newer.",
        new VersionInfo(8, 12, 0));
  }

  @Test
  public void shouldStopOnUnknownCapabilitiesWhenTheVersionCheckIsDisabled() {
    // given
    engine.stop();
    engine.writeRecords(
        committedBatch(701, ClusterBehavior.ofOrdinals(version("8.12.0"), 2, 3, 4)));
    engine
        .withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0))
        .withEngineConfig(cfg -> cfg.setVersionCheckRestrictionEnabled(false));

    // when
    engine.start(mode, false);

    // then
    assertStopped(
        "the disabled flag skips only the version check",
        "Partition 1 cannot replay committed cluster behavior: committed behavior version 8.12.0,"
            + " binary version 8.11.0; unknown capabilities [2-4]; version check skipped because"
            + " versionCheckRestrictionEnabled=false. Upgrade to a compatible broker, version"
            + " 8.12.0 or newer.",
        new VersionInfo(8, 12, 0));
  }

  @Test
  public void shouldStopOnUnknownCapabilitiesWhenTheBinaryVersionIsUnknown() {
    // given
    engine.stop();
    engine.writeRecords(committedBatch(801, ClusterBehavior.ofOrdinals(version("8.12.0"), 2)));
    engine.withSupportedClusterBehavior(
        ClusterBehavior.ofOrdinals(ClusterBehavior.UNKNOWN_VERSION, 0));

    // when
    engine.start(mode, false);

    // then
    assertStopped(
        "an unknown binary version skips only the version check and gives no minimum",
        "Partition 1 cannot replay committed cluster behavior: committed behavior version 8.12.0,"
            + " binary version 0.0.0; unknown capabilities [2]. Upgrade to a compatible broker.",
        null);
  }

  @Test
  public void shouldStopOnUnknownCapabilitiesWhenTheCommittedVersionIsUnknown() {
    // given
    engine.stop();
    engine.writeRecords(
        committedBatch(901, ClusterBehavior.ofOrdinals(ClusterBehavior.UNKNOWN_VERSION, 2)));
    engine.withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0));

    // when
    engine.start(mode, false);

    // then
    assertStopped(
        "an unknown committed version skips only the version check",
        "Partition 1 cannot replay committed cluster behavior: committed behavior version 0.0.0,"
            + " binary version 8.11.0; unknown capabilities [2]. Upgrade to a compatible broker,"
            + " version 8.11.1 or newer.",
        new VersionInfo(8, 11, 1));
  }

  @Test
  public void shouldContinueWithEqualBehavior() {
    // given
    engine.stop();
    engine.writeRecords(committedBatch(1001, ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2)));
    final long markerPosition =
        engine.writeRecords(committedBatch(1002, ClusterBehavior.ofOrdinals(version("8.11.0"))));
    engine.withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2));

    // when
    engine.start(mode, false);

    // then
    awaitReplayedPast(markerPosition);
    if (mode == StreamProcessorMode.PROCESSING) {
      final var resetted = engine.clock().reset();
      assertThat(resetted.getRecordType())
          .describedAs("the leader processes a fresh command")
          .isEqualTo(RecordType.EVENT);
      assertThat(resetted.getIntent())
          .describedAs("the leader processes a fresh command")
          .isEqualTo(ClockIntent.RESETTED);
    }
    assertThat(engine.getStreamProcessor(1).isFailed())
        .describedAs("the stream processor keeps running")
        .isFalse();
  }

  @Test
  public void shouldContinueWithAnOlderVersionAndASubset() {
    // given
    engine.stop();
    engine.writeRecords(committedBatch(1101, ClusterBehavior.ofOrdinals(version("8.9.9"), 2)));
    final long markerPosition =
        engine.writeRecords(committedBatch(1102, ClusterBehavior.ofOrdinals(version("8.11.0"))));
    engine.withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2));

    // when
    engine.start(mode, false);

    // then
    awaitReplayedPast(markerPosition);
    if (mode == StreamProcessorMode.PROCESSING) {
      final var resetted = engine.clock().reset();
      assertThat(resetted.getRecordType())
          .describedAs("the leader processes a fresh command")
          .isEqualTo(RecordType.EVENT);
      assertThat(resetted.getIntent())
          .describedAs("the leader processes a fresh command")
          .isEqualTo(ClockIntent.RESETTED);
    }
    assertThat(engine.getStreamProcessor(1).isFailed())
        .describedAs("the stream processor keeps running")
        .isFalse();
  }

  @Test
  public void shouldContinueWithAnUnknownCommittedVersion() {
    // given
    engine.stop();
    engine.writeRecords(
        committedBatch(1201, ClusterBehavior.ofOrdinals(ClusterBehavior.UNKNOWN_VERSION, 2)));
    final long markerPosition =
        engine.writeRecords(committedBatch(1202, ClusterBehavior.ofOrdinals(version("8.11.0"))));
    engine.withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2));

    // when
    engine.start(mode, false);

    // then
    awaitReplayedPast(markerPosition);
    if (mode == StreamProcessorMode.PROCESSING) {
      final var resetted = engine.clock().reset();
      assertThat(resetted.getRecordType())
          .describedAs("the leader processes a fresh command")
          .isEqualTo(RecordType.EVENT);
      assertThat(resetted.getIntent())
          .describedAs("the leader processes a fresh command")
          .isEqualTo(ClockIntent.RESETTED);
    }
    assertThat(engine.getStreamProcessor(1).isFailed())
        .describedAs("the stream processor keeps running")
        .isFalse();
  }

  @Test
  public void shouldContinueWithAnUnknownBinaryVersion() {
    // given
    engine.stop();
    engine.writeRecords(committedBatch(1301, ClusterBehavior.ofOrdinals(version("8.12.0"), 2)));
    final long markerPosition =
        engine.writeRecords(committedBatch(1302, ClusterBehavior.ofOrdinals(version("8.11.0"))));
    engine.withSupportedClusterBehavior(
        ClusterBehavior.ofOrdinals(ClusterBehavior.UNKNOWN_VERSION, 0, 2));

    // when
    engine.start(mode, false);

    // then
    awaitReplayedPast(markerPosition);
    if (mode == StreamProcessorMode.PROCESSING) {
      final var resetted = engine.clock().reset();
      assertThat(resetted.getRecordType())
          .describedAs("the leader processes a fresh command")
          .isEqualTo(RecordType.EVENT);
      assertThat(resetted.getIntent())
          .describedAs("the leader processes a fresh command")
          .isEqualTo(ClockIntent.RESETTED);
    }
    assertThat(engine.getStreamProcessor(1).isFailed())
        .describedAs("the stream processor keeps running")
        .isFalse();
  }

  @Test
  public void shouldContinueWithANewerVersionWhenTheVersionCheckIsDisabled() {
    // given
    engine.stop();
    engine.writeRecords(committedBatch(1401, ClusterBehavior.ofOrdinals(version("8.12.0"), 2)));
    final long markerPosition =
        engine.writeRecords(committedBatch(1402, ClusterBehavior.ofOrdinals(version("8.11.0"))));
    engine
        .withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2))
        .withEngineConfig(cfg -> cfg.setVersionCheckRestrictionEnabled(false));

    // when
    engine.start(mode, false);

    // then
    awaitReplayedPast(markerPosition);
    if (mode == StreamProcessorMode.PROCESSING) {
      final var resetted = engine.clock().reset();
      assertThat(resetted.getRecordType())
          .describedAs("the leader processes a fresh command")
          .isEqualTo(RecordType.EVENT);
      assertThat(resetted.getIntent())
          .describedAs("the leader processes a fresh command")
          .isEqualTo(ClockIntent.RESETTED);
    }
    assertThat(engine.getStreamProcessor(1).isFailed())
        .describedAs("the stream processor keeps running")
        .isFalse();
  }

  @Test
  public void shouldContinueFromANewerVersionInASnapshotWhenTheVersionCheckIsDisabled() {
    // given
    final var committed =
        engine
            .clusterBehavior()
            .withClusterBehavior(ClusterBehavior.ofOrdinals(version("8.12.0")))
            .commit();
    assertThat(committed.getRecordType()).isEqualTo(RecordType.EVENT);
    engine.awaitStateCommitFor(committed);
    engine.snapshot();
    engine.stop();
    final long markerPosition =
        engine.writeRecords(committedBatch(1601, ClusterBehavior.ofOrdinals(version("8.11.0"))));
    engine
        .withSupportedClusterBehavior(ClusterBehavior.ofOrdinals(version("8.11.0"), 0, 2))
        .withEngineConfig(cfg -> cfg.setVersionCheckRestrictionEnabled(false));

    // when
    engine.start(mode, false);

    // then
    awaitReplayedPast(markerPosition);
    if (mode == StreamProcessorMode.PROCESSING) {
      final var resetted = engine.clock().reset();
      assertThat(resetted.getRecordType())
          .describedAs("the leader processes a fresh command")
          .isEqualTo(RecordType.EVENT);
      assertThat(resetted.getIntent())
          .describedAs("the leader processes a fresh command")
          .isEqualTo(ClockIntent.RESETTED);
    }
    assertThat(engine.getStreamProcessor(1).isFailed())
        .describedAs("the stream processor keeps running")
        .isFalse();
  }

  private static SemanticVersion version(final String version) {
    return SemanticVersion.parse(version).orElseThrow();
  }

  private void assertStopped(
      final String description,
      final String expectedReason,
      final @Nullable VersionInfo expectedMinimumVersion) {
    final var streamProcessor = engine.getStreamProcessor(1);
    Awaitility.await(description).until(streamProcessor::isFailed);
    final var healthReport = streamProcessor.getHealthReport();
    assertThat(healthReport.getStatus()).describedAs(description).isEqualTo(HealthStatus.UNHEALTHY);
    assertThat(healthReport.getIssue())
        .describedAs(description)
        .isNotNull()
        .extracting(issue -> issue.message())
        .isEqualTo(expectedReason);
    final var forwarded =
        Awaitility.await("the incompatibility is forwarded to the broker")
            .until(forwardedIncompatibility::get, Objects::nonNull);
    assertThat(forwarded.minimumVersion())
        .describedAs("the minimum version to hand leadership over to")
        .isEqualTo(Optional.ofNullable(expectedMinimumVersion));
  }

  private static RecordToWrite[] committedBatch(final long key, final ClusterBehavior behavior) {
    return new RecordToWrite[] {
      RecordToWrite.command()
          .clusterBehavior(
              ClusterBehaviorIntent.COMMIT,
              new ClusterBehaviorRecord().setClusterBehavior(behavior)),
      RecordToWrite.event()
          .clusterBehavior(
              ClusterBehaviorIntent.COMMITTED,
              new ClusterBehaviorRecord().setClusterBehavior(behavior))
          .key(Protocol.encodePartitionId(1, key))
          .causedBy(0)
    };
  }

  private void awaitReplayedPast(final long markerPosition) {
    final var streamProcessor = engine.getStreamProcessor(1);
    if (mode == StreamProcessorMode.REPLAY) {
      Awaitility.await("the follower replays the marker")
          .untilAsserted(
              () ->
                  assertThat(streamProcessor.getLastProcessedPositionAsync().join())
                      .isGreaterThanOrEqualTo(markerPosition - 1));
    } else {
      Awaitility.await("the leader finishes replay and starts processing")
          .untilAsserted(
              () ->
                  assertThat(streamProcessor.getCurrentPhase().join()).isEqualTo(Phase.PROCESSING));
    }
  }
}
