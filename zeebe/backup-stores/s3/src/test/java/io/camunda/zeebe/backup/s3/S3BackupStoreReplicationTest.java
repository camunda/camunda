/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.ManifestAlreadyExistsException;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupInInvalidStateException;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupReplicationFailed;
import io.camunda.zeebe.backup.s3.S3BackupStoreException.BackupReplicationTimedOut;
import io.camunda.zeebe.backup.s3.manifest.CompletedBackupManifest;
import io.camunda.zeebe.backup.s3.manifest.ValidBackupManifest;
import io.camunda.zeebe.backup.testkit.CompletingInProgressBackup;
import io.camunda.zeebe.backup.testkit.support.TestBackupProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.async.AsyncRequestBody;
import software.amazon.awssdk.core.async.AsyncResponseTransformer;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.ReplicationStatus;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Tests how {@link S3BackupStore#save(Backup)} waits for bucket replication. The client is an
 * in-memory fake that keeps manifests, so the test can observe what the manifest says at each step,
 * and reports a replication status per object through {@link #replication}.
 */
@ExtendWith(MockitoExtension.class)
final class S3BackupStoreReplicationTest {

  private static final Duration WAIT = Duration.ofSeconds(10);

  @Mock private S3AsyncClient client;

  /** Manifests written so far, by key. */
  private final Map<String, byte[]> manifests = new ConcurrentHashMap<>();

  /** Keys of all uploaded objects, in upload order. */
  private final List<String> uploads = new CopyOnWriteArrayList<>();

  /** Keys reported as replicated when the manifest was marked as completed. */
  private final AtomicReference<Set<String>> replicatedWhenCompleted = new AtomicReference<>();

  /** Keys that have been reported as replicated by a HEAD so far. */
  private final Set<String> replicated = ConcurrentHashMap.newKeySet();

  /** Replication status reported for a key, given how often it was polled already. */
  private volatile ReplicationFake replication = (key, polls) -> ReplicationStatus.COMPLETED;

  private final Map<String, Integer> polls = new ConcurrentHashMap<>();

  /** Replication status the bucket reports when a manifest is read, or null for none. */
  private volatile @Nullable ReplicationStatus manifestReplicationStatus;

  /** Runs once after the next manifest read found no manifest, before that read returns. */
  private final AtomicReference<@Nullable Runnable> afterMissingManifestRead =
      new AtomicReference<>();

  private S3BackupStore store;

  @BeforeEach
  void setUp() {
    lenient()
        .when(client.putObject(any(Consumer.class), any(AsyncRequestBody.class)))
        .thenAnswer(
            invocation -> {
              final var request = putRequest(invocation.getArgument(0));
              final var key = request.key();
              final var ifMatch = request.ifMatch();
              if (ifMatch != null && !manifests.containsKey(key)) {
                return CompletableFuture.failedFuture(
                    S3Exception.builder().statusCode(404).message("NoSuchKey").build());
              }
              if (ifMatch != null && !ifMatch.equals(eTagOf(manifests.get(key)))) {
                return CompletableFuture.failedFuture(
                    S3Exception.builder().statusCode(412).message("PreconditionFailed").build());
              }
              if ("*".equals(request.ifNoneMatch()) && manifests.containsKey(key)) {
                return CompletableFuture.failedFuture(
                    S3Exception.builder().statusCode(412).message("PreconditionFailed").build());
              }
              uploads.add(key);
              if (key.endsWith("manifest.json")) {
                final var manifest = read(invocation.getArgument(1));
                manifests.put(key, manifest);
                if (S3BackupStore.MAPPER.readValue(manifest, ValidBackupManifest.class)
                    instanceof CompletedBackupManifest) {
                  replicatedWhenCompleted.set(Set.copyOf(replicated));
                }
                return CompletableFuture.completedFuture(
                    PutObjectResponse.builder().eTag(eTagOf(manifest)).build());
              }
              return CompletableFuture.completedFuture(PutObjectResponse.builder().build());
            });
    lenient()
        .when(client.getObject(any(Consumer.class), any(AsyncResponseTransformer.class)))
        .thenAnswer(
            invocation -> {
              final var key = getKey(invocation.getArgument(0));
              final var manifest = manifests.get(key);
              if (manifest == null) {
                final var hook = afterMissingManifestRead.getAndSet(null);
                if (hook != null) {
                  hook.run();
                }
                return CompletableFuture.failedFuture(
                    NoSuchKeyException.builder().message("no such key").build());
              }
              return CompletableFuture.completedFuture(
                  ResponseBytes.fromByteArray(
                      GetObjectResponse.builder()
                          .replicationStatus(manifestReplicationStatus)
                          .eTag(eTagOf(manifest))
                          .build(),
                      manifest));
            });
    lenient()
        .when(client.headObject(any(Consumer.class)))
        .thenAnswer(
            invocation -> {
              final var key = headKey(invocation.getArgument(0));
              final int previousPolls = polls.getOrDefault(key, 0);
              polls.put(key, previousPolls + 1);
              final var status = replication.status(key, previousPolls);
              if (status == ReplicationStatus.COMPLETED) {
                replicated.add(key);
              }
              return CompletableFuture.completedFuture(
                  HeadObjectResponse.builder().replicationStatus(status).build());
            });
    lenient()
        .when(client.headBucket(any(HeadBucketRequest.class)))
        .thenReturn(CompletableFuture.completedFuture(HeadBucketResponse.builder().build()));
  }

  @AfterEach
  void tearDown() {
    if (store != null) {
      store.closeAsync().join();
    }
  }

  @Test
  void shouldCompleteBackupOnceAllObjectsAreReplicated() throws IOException {
    // given
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.simpleBackup();
    replication =
        (key, previousPolls) ->
            previousPolls < 2 ? ReplicationStatus.PENDING : ReplicationStatus.COMPLETED;

    // when
    final var saved = store.save(backup);

    // then
    assertThat(saved).succeedsWithin(WAIT);
    assertThat(store.getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.COMPLETED);
    assertThat(replicated)
        .containsExactlyInAnyOrderElementsOf(uploads.stream().distinct().toList());
  }

  @Test
  void shouldMarkManifestCompletedOnlyAfterContentsAreReplicated() throws IOException {
    // given
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.simpleBackup();
    replication =
        (key, previousPolls) ->
            previousPolls < 1 ? ReplicationStatus.PENDING : ReplicationStatus.COMPLETED;

    // when
    store.save(backup).join();

    // then
    final var contents =
        uploads.stream().filter(key -> !key.endsWith("manifest.json")).distinct().toList();
    assertThat(contents).hasSize(4);
    assertThat(replicatedWhenCompleted.get()).containsExactlyInAnyOrderElementsOf(contents);
    assertThat(polls.keySet()).anyMatch(key -> key.endsWith("manifest.json"));
  }

  @Test
  void shouldMarkBackupFailedWhenReplicationFails() throws IOException {
    // given
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.simpleBackup();
    replication =
        (key, previousPolls) ->
            key.contains("segment-file-1") ? ReplicationStatus.FAILED : ReplicationStatus.PENDING;

    // when
    final var saved = store.save(backup);

    // then
    assertThat(saved)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupReplicationFailed.class);
    final var status = store.getStatus(backup.id()).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.FAILED);
    assertThat(status.failureReason()).hasValueSatisfying(r -> assertThat(r).contains("failed"));
    assertThat(replicatedWhenCompleted.get()).isNull();
  }

  @Test
  void shouldMarkBackupFailedWhenReplicationTimesOut() throws IOException {
    // given
    store = storeWaitingForReplication(Duration.ofMillis(100));
    final var backup = TestBackupProvider.simpleBackup();
    replication = (key, previousPolls) -> ReplicationStatus.PENDING;

    // when
    final var saved = store.save(backup);

    // then
    assertThat(saved)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupReplicationTimedOut.class);
    final var status = store.getStatus(backup.id()).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.FAILED);
    assertThat(status.failureReason()).hasValueSatisfying(r -> assertThat(r).contains("Timed out"));
    assertThat(replicatedWhenCompleted.get()).isNull();
  }

  @Test
  void shouldMarkBackupFailedWhenManifestReplicationTimesOut() throws IOException {
    // given
    store = storeWaitingForReplication(Duration.ofMillis(200));
    final var backup = TestBackupProvider.simpleBackup();
    replication =
        (key, previousPolls) ->
            key.endsWith("manifest.json") ? ReplicationStatus.PENDING : ReplicationStatus.COMPLETED;

    // when
    final var saved = store.save(backup);

    // then
    assertThat(saved)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupReplicationTimedOut.class);
    assertThat(replicatedWhenCompleted.get()).isNotNull();
    assertThat(store.getStatus(backup.id()).join().statusCode()).isEqualTo(BackupStatusCode.FAILED);
  }

  @Test
  void shouldMarkBackupFailedWhenBucketHasNoReplication() throws IOException {
    // given no replication rule covers the backup's objects, so they report no status
    store = storeWaitingForReplication(WAIT);
    replication = (key, previousPolls) -> null;
    final var backup = TestBackupProvider.simpleBackup();

    // when
    final var saved = store.save(backup);

    // then
    assertThat(saved)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupReplicationFailed.class)
        .withMessageContaining("has no replication status");
    assertThat(store.getStatus(backup.id()).join().statusCode()).isEqualTo(BackupStatusCode.FAILED);
  }

  @Test
  void shouldNotReadTheBucketReplicationConfiguration() throws IOException {
    // given
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.simpleBackup();

    // when
    store.verifyConnection().join();
    store.save(backup).join();

    // then only object-level requests are needed
    verify(client, never()).getBucketReplication(any(Consumer.class));
  }

  @Test
  void shouldNotWaitForReplicationWhenDisabled() throws IOException {
    // given
    store =
        new S3BackupStore(new S3BackupConfig.Builder().withBucketName("bucket").build(), client);
    final var backup = TestBackupProvider.simpleBackup();
    replication = (key, previousPolls) -> ReplicationStatus.PENDING;

    // when
    final var saved = store.save(backup);

    // then
    assertThat(saved).succeedsWithin(WAIT);
    assertThat(store.getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.COMPLETED);
    verify(client, never()).headObject(any(Consumer.class));
    verify(client, never()).getBucketReplication(any(Consumer.class));
  }

  @Test
  void shouldReportBackupInProgressUntilItsManifestIsReplicated() throws IOException {
    // given
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.simpleBackup();
    store.save(backup).join();

    // when the completed manifest has not reached the replica site yet
    manifestReplicationStatus = ReplicationStatus.PENDING;

    // then
    assertThat(store.getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.IN_PROGRESS);

    // when it has
    manifestReplicationStatus = ReplicationStatus.COMPLETED;

    // then
    assertThat(store.getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.COMPLETED);
  }

  @Test
  void shouldReportBackupFailedWhenItsManifestFailedToReplicate() throws IOException {
    // given
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.simpleBackup();
    store.save(backup).join();

    // when
    manifestReplicationStatus = ReplicationStatus.FAILED;

    // then
    final var status = store.getStatus(backup.id()).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.FAILED);
    assertThat(status.failureReason())
        .hasValueSatisfying(reason -> assertThat(reason).contains("failed to replicate"));
  }

  @Test
  void shouldReportReplicaOfCompletedManifestAsCompleted() throws IOException {
    // given the backup is read at the replica site
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.simpleBackup();
    store.save(backup).join();

    // when
    manifestReplicationStatus = ReplicationStatus.REPLICA;

    // then
    assertThat(store.getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.COMPLETED);
  }

  @Test
  void shouldReportCompletedManifestWithoutReplicationStatusAsCompleted() throws IOException {
    // given a backup written before the bucket had replication rules
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.simpleBackup();
    store.save(backup).join();

    // when
    manifestReplicationStatus = null;

    // then
    assertThat(store.getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.COMPLETED);
  }

  @Test
  void shouldIgnoreManifestReplicationStatusWhenNotWaitingForReplication() throws IOException {
    // given
    store =
        new S3BackupStore(new S3BackupConfig.Builder().withBucketName("bucket").build(), client);
    final var backup = TestBackupProvider.simpleBackup();
    store.save(backup).join();

    // when
    manifestReplicationStatus = ReplicationStatus.PENDING;

    // then
    assertThat(store.getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.COMPLETED);
  }

  @Test
  void shouldCompleteInProgressBackupWithFinalizedDescriptorOnceManifestIsReplicated()
      throws IOException {
    // given
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();

    // when
    final var completed = store.completeInProgress(CompletingInProgressBackup.finalized(backup));

    // then
    assertThat(completed).succeedsWithin(WAIT);
    final var status = store.getStatus(backup.id()).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.COMPLETED);
    assertThat(status.descriptor().orElseThrow().snapshotId()).contains("finalized-snapshot-id");
  }

  @Test
  void shouldMarkInProgressBackupFailedWhenCompletedManifestFailsToReplicate() throws IOException {
    // given
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();
    replication =
        (key, previousPolls) ->
            key.endsWith("manifest.json") ? ReplicationStatus.FAILED : ReplicationStatus.COMPLETED;

    // when
    final var completed = store.completeInProgress(CompletingInProgressBackup.finalized(backup));

    // then
    assertThat(completed)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupReplicationFailed.class);
    assertThat(store.getStatus(backup.id()).join().statusCode()).isEqualTo(BackupStatusCode.FAILED);
  }

  @Test
  void shouldRejectCompletionWithFilesWithoutWritingManifest() throws IOException {
    // given
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();
    final var writesBeforeCompletion = uploads.size();
    final var finalized = CompletingInProgressBackup.finalized(backup);
    final var withFiles =
        new BackupImpl(
            finalized.id(),
            finalized.descriptor(),
            new NamedFileSetImpl(Map.of("snapshot-file", Path.of("snapshot-file"))),
            new NamedFileSetImpl(Map.of("segment-file", Path.of("segment-file"))));

    // when
    final var completed = store.completeInProgress(withFiles);

    // then - completing only writes the manifest, so it must not publish unuploaded files
    assertThat(completed)
        .failsWithin(WAIT)
        .withThrowableThat()
        .withCauseInstanceOf(IllegalArgumentException.class);
    assertThat(uploads).hasSize(writesBeforeCompletion);
    assertThat(store.getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.IN_PROGRESS);
  }

  @Test
  void shouldNotRecreateManifestDeletedWhileAwaitingItsReplication() throws IOException {
    // given - the completed manifest is deleted before its replication fails
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();
    replication =
        (key, previousPolls) -> {
          if (key.endsWith("manifest.json")) {
            manifests.remove(key);
            return ReplicationStatus.FAILED;
          }
          return ReplicationStatus.COMPLETED;
        };

    // when
    final var completed = store.completeInProgress(CompletingInProgressBackup.finalized(backup));

    // then - the completion fails, and marking it as failed does not recreate the manifest
    assertThat(completed)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupReplicationFailed.class);
    assertThat(manifests).isEmpty();
  }

  @Test
  void shouldNotFailManifestReplacedWhileAwaitingItsReplication() throws IOException {
    // given - the completed manifest is marked as deleted before its replication fails
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();
    replication =
        (key, previousPolls) -> {
          if (key.endsWith("manifest.json")) {
            manifests.computeIfPresent(key, (ignored, manifest) -> deleted(manifest));
            return ReplicationStatus.FAILED;
          }
          return ReplicationStatus.COMPLETED;
        };

    // when
    final var completed = store.completeInProgress(CompletingInProgressBackup.finalized(backup));

    // then - the completion fails, and the deletion is not turned into a failure
    assertThat(completed)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupReplicationFailed.class);
    assertThat(store.getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.DELETED);
  }

  @Test
  void shouldRejectStaleCompletionWhenManifestChangedAfterItWasRead() throws IOException {
    // given - a former leader read the IN_PROGRESS manifest before a new leader failed it
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();
    final var staleRead = store.readVersionedManifest(backup.id()).join();
    store.markFailed(backup.id(), "leader changed").join();

    // when
    final var completed =
        store.completeIfUnchanged(staleRead, CompletingInProgressBackup.finalized(backup));

    // then - the conditional write rejects the stale completion and the failure is preserved
    assertThat(completed)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupInInvalidStateException.class);
    final var status = store.getStatus(backup.id()).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.FAILED);
    assertThat(status.failureReason()).hasValue("leader changed");
  }

  @Test
  void shouldRejectStaleCompletionWhenManifestWasDeletedAfterItWasRead() throws IOException {
    // given - the IN_PROGRESS manifest was deleted after a former leader read it
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();
    final var staleRead = store.readVersionedManifest(backup.id()).join();
    manifests.clear();

    // when
    final var completed =
        store.completeIfUnchanged(staleRead, CompletingInProgressBackup.finalized(backup));

    // then - the conditional write is rejected as a stale completion without recreating it
    assertThat(completed)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupInInvalidStateException.class);
    assertThat(manifests).isEmpty();
  }

  @Test
  void shouldNotOverwriteManifestCreatedAfterInProgressCreationReadNoManifest() throws IOException {
    // given - a new leader marks the backup as failed after the former leader found no manifest
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    afterMissingManifestRead.set(() -> store.markFailed(backup.id(), "leader changed").join());

    // when
    final var saved = store.saveInProgress(backup);

    // then - the create-only write is rejected and the failure is preserved
    assertThat(saved)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(ManifestAlreadyExistsException.class);
    final var status = store.getStatus(backup.id()).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.FAILED);
    assertThat(status.failureReason()).hasValue("leader changed");
  }

  @Test
  void shouldNotOverwriteInProgressManifestCreatedAfterSaveReadNoManifest() throws IOException {
    // given - a streaming backup creates its manifest after a regular save found no manifest
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.simpleBackup();
    final var created = new AtomicReference<byte @Nullable []>();
    afterMissingManifestRead.set(
        () -> {
          store.saveInProgress(TestBackupProvider.manifestOnlyBackup()).join();
          created.set(manifests.values().iterator().next());
        });

    // when
    final var saved = store.save(backup);

    // then - the create-only write is rejected before any contents are uploaded
    assertThat(saved)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupInInvalidStateException.class);
    assertThat(manifests.values()).containsExactly(created.get());
    assertThat(uploads).allMatch(key -> key.endsWith("manifest.json"));
    assertThat(store.getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.IN_PROGRESS);
  }

  @ParameterizedTest
  @EnumSource(
      value = BackupStatusCode.class,
      names = {"FAILED", "DELETED"})
  void shouldFailCompletionWhenManifestReplacedWhileAwaitingItsReplicationReplicates(
      final BackupStatusCode replacement) throws IOException {
    // given - the completed manifest is replaced before the bucket reports the key as replicated
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();
    replication =
        (key, previousPolls) -> {
          if (key.endsWith("manifest.json")) {
            manifests.computeIfPresent(key, (ignored, manifest) -> replaced(manifest, replacement));
          }
          return ReplicationStatus.COMPLETED;
        };

    // when
    final var completed = store.completeInProgress(CompletingInProgressBackup.finalized(backup));

    // then - the replicated replacement does not count as the completed manifest replicating
    assertThat(completed)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupInInvalidStateException.class);
    assertThat(store.getStatus(backup.id()).join().statusCode()).isEqualTo(replacement);
  }

  @Test
  void shouldNotAwaitManifestReplicationWhenNotWaitingForReplication() {
    // given
    store =
        new S3BackupStore(new S3BackupConfig.Builder().withBucketName("bucket").build(), client);
    final var backup = TestBackupProvider.manifestOnlyBackup();

    // when
    final var awaited = store.awaitManifestReplication(backup.id());

    // then - neither the manifest nor its replication status is read
    assertThat(awaited).succeedsWithin(WAIT);
    verify(client, never()).getObject(any(Consumer.class), any(AsyncResponseTransformer.class));
    verify(client, never()).headObject(any(Consumer.class));
  }

  @Test
  void shouldAwaitReplicationOfCompletedManifest() {
    // given
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();
    store.completeInProgress(CompletingInProgressBackup.finalized(backup)).join();
    final var manifestKey = manifests.keySet().iterator().next();
    polls.clear();
    replication =
        (key, previousPolls) ->
            previousPolls < 2 ? ReplicationStatus.PENDING : ReplicationStatus.COMPLETED;

    // when
    final var awaited = store.awaitManifestReplication(backup.id());

    // then - the manifest is polled until it is reported as replicated
    assertThat(awaited).succeedsWithin(WAIT);
    assertThat(polls).containsExactly(Map.entry(manifestKey, 3));
  }

  @Test
  void shouldFailAwaitingReplicationOfManifestWithoutReplicationStatus() {
    // given - no replication rule covers the completed manifest
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();
    store.completeInProgress(CompletingInProgressBackup.finalized(backup)).join();
    replication = (key, previousPolls) -> null;

    // when
    final var awaited = store.awaitManifestReplication(backup.id());

    // then - the backup is not marked as failed
    assertThat(awaited)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupReplicationFailed.class)
        .withMessageContaining("has no replication status");
    assertThat(store.getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.COMPLETED);
  }

  @Test
  void shouldFailAwaitingReplicationOfManifestNotCompleted() {
    // given
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();

    // when
    final var awaited = store.awaitManifestReplication(backup.id());

    // then
    assertThat(awaited)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupInInvalidStateException.class)
        .withMessageContaining("IN_PROGRESS");
    verify(client, never()).headObject(any(Consumer.class));
  }

  @Test
  void shouldFailAwaitingReplicationOfManifestReplacedWhileAwaitingIt() {
    // given - the completed manifest is marked as failed before the bucket reports the key as
    // replicated
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();
    store.completeInProgress(CompletingInProgressBackup.finalized(backup)).join();
    replication =
        (key, previousPolls) -> {
          if (key.endsWith("manifest.json")) {
            manifests.computeIfPresent(
                key, (ignored, manifest) -> replaced(manifest, BackupStatusCode.FAILED));
          }
          return ReplicationStatus.COMPLETED;
        };

    // when
    final var awaited = store.awaitManifestReplication(backup.id());

    // then - the replicated replacement does not count as the completed manifest replicating
    assertThat(awaited)
        .failsWithin(WAIT)
        .withThrowableThat()
        .havingCause()
        .isInstanceOf(BackupInInvalidStateException.class);
    assertThat(store.getStatus(backup.id()).join().statusCode()).isEqualTo(BackupStatusCode.FAILED);
  }

  @Test
  void shouldNotFailCompletedManifestReportedInProgressWhileReplicating() throws IOException {
    // given - the completed manifest has not reached the replica site, so it is reported in
    // progress
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();
    store.completeInProgress(CompletingInProgressBackup.finalized(backup)).join();
    manifestReplicationStatus = ReplicationStatus.PENDING;
    assertThat(store.getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.IN_PROGRESS);
    final var completedManifest = Map.copyOf(manifests);

    // when
    final var marked = store.markFailedIfInProgress(backup.id(), "leader changed");

    // then - the stored manifest stays completed
    assertThat(marked).succeedsWithin(WAIT);
    assertThat(manifests).isEqualTo(completedManifest);
    manifestReplicationStatus = ReplicationStatus.COMPLETED;
    assertThat(store.getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.COMPLETED);
  }

  @Test
  void shouldMarkStoredInProgressManifestFailedIfInProgress() throws IOException {
    // given
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();

    // when
    final var marked = store.markFailedIfInProgress(backup.id(), "leader changed");

    // then
    assertThat(marked).succeedsWithin(WAIT);
    final var status = store.getStatus(backup.id()).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.FAILED);
    assertThat(status.failureReason()).hasValue("leader changed");
  }

  @ParameterizedTest
  @EnumSource(
      value = BackupStatusCode.class,
      names = {"FAILED", "DELETED"})
  void shouldLeaveManifestReplacedAfterItWasReadInProgress(final BackupStatusCode replacement)
      throws IOException {
    // given - a new leader read the IN_PROGRESS manifest before a former leader completed it and
    // it was then failed or deleted
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();
    store.saveInProgress(backup).join();
    final var staleRead = store.readVersionedManifest(backup.id()).join();
    store.completeInProgress(CompletingInProgressBackup.finalized(backup)).join();
    manifests.replaceAll((key, manifest) -> replaced(manifest, replacement));
    final var replacedManifest = Map.copyOf(manifests);

    // when
    final var marked = store.failIfInProgress(backup.id(), staleRead, "leader changed");

    // then - the conditional write is rejected without failing the caller
    assertThat(marked).succeedsWithin(WAIT);
    assertThat(manifests).isEqualTo(replacedManifest);
  }

  @Test
  void shouldNotCreateManifestWhenMarkingMissingBackupFailedIfInProgress() {
    // given
    store = storeWaitingForReplication(WAIT);
    final var backup = TestBackupProvider.manifestOnlyBackup();

    // when
    final var marked = store.markFailedIfInProgress(backup.id(), "leader changed");

    // then
    assertThat(marked).succeedsWithin(WAIT);
    assertThat(manifests).isEmpty();
  }

  private S3BackupStore storeWaitingForReplication(final Duration timeout) {
    final var config =
        new S3BackupConfig.Builder()
            .withBucketName("bucket")
            .withWaitForReplication(true)
            .withReplicationPollInterval(Duration.ofMillis(10))
            .withReplicationTimeout(timeout)
            .build();
    return new S3BackupStore(config, client);
  }

  private static byte[] replaced(
      final byte[] completedManifest, final BackupStatusCode replacement) {
    try {
      final var completed =
          (CompletedBackupManifest)
              S3BackupStore.MAPPER.readValue(completedManifest, ValidBackupManifest.class);
      final ValidBackupManifest replaced =
          switch (replacement) {
            case FAILED -> completed.asFailed("leader changed");
            case DELETED -> completed.asDeleted();
            default -> throw new IllegalArgumentException(replacement.name());
          };
      return S3BackupStore.MAPPER.writeValueAsBytes(replaced);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] deleted(final byte[] completedManifest) {
    try {
      final var completed =
          (CompletedBackupManifest)
              S3BackupStore.MAPPER.readValue(completedManifest, ValidBackupManifest.class);
      return S3BackupStore.MAPPER.writeValueAsBytes(completed.asDeleted());
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static PutObjectRequest putRequest(final Consumer<PutObjectRequest.Builder> request) {
    final var builder = PutObjectRequest.builder();
    request.accept(builder);
    return builder.build();
  }

  private static @Nullable String eTagOf(final byte @Nullable [] content) {
    return content == null ? null : "\"" + Integer.toHexString(Arrays.hashCode(content)) + "\"";
  }

  private static String getKey(final Consumer<GetObjectRequest.Builder> request) {
    final var builder = GetObjectRequest.builder();
    request.accept(builder);
    return builder.build().key();
  }

  private static String headKey(final Consumer<HeadObjectRequest.Builder> request) {
    final var builder = HeadObjectRequest.builder();
    request.accept(builder);
    return builder.build().key();
  }

  private static byte[] read(final AsyncRequestBody body) {
    final var out = new ByteArrayOutputStream();
    body.subscribe(
            buffer -> {
              final var bytes = new byte[buffer.remaining()];
              buffer.get(bytes);
              out.writeBytes(bytes);
            })
        .join();
    return out.toByteArray();
  }

  @FunctionalInterface
  private interface ReplicationFake {
    ReplicationStatus status(String key, int previousPolls);
  }
}
