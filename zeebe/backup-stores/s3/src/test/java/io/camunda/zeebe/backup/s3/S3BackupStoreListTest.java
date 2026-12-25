/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.spy;

import io.atomix.cluster.BrokerMemberId;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard.CheckpointPattern;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.ListOptions;
import io.camunda.zeebe.backup.api.ListOptions.Order;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.s3.manifest.NoBackupManifest;
import io.camunda.zeebe.backup.testkit.support.TestBackupProvider;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.CommonPrefix;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Lists a bucket that holds current-layout manifests for checkpoints 0 to 16 and 999 of partition
 * 1, plus two legacy backups for checkpoints 500 and 700, where checkpoint 700 was stored by two
 * brokers. Cross-partition listings also include checkpoints from other partitions and streaming
 * segments. The mocked client answers list requests and records every request, so the tests can
 * assert which listings and which manifest reads a page costs.
 */
@ExtendWith(MockitoExtension.class)
final class S3BackupStoreListTest {

  private static final int CURRENT_FIRST_PAGE = 17;

  private static final BackupIdentifierWildcardImpl EXACT_CHECKPOINT =
      new BackupIdentifierWildcardImpl(Optional.empty(), Optional.of(1), CheckpointPattern.of(700));

  @Mock private S3AsyncClient client;

  private final List<ListObjectsV2Request> requests = new CopyOnWriteArrayList<>();
  private final Set<BackupIdentifier> readManifests = ConcurrentHashMap.newKeySet();
  private final Set<BackupIdentifier> vanishedManifests = ConcurrentHashMap.newKeySet();
  private final List<String> foreignCurrentKeys = new ArrayList<>();
  private final Map<Long, List<Integer>> legacyMembers =
      new TreeMap<>(Map.of(500L, List.of(0), 700L, List.of(0, 2)));
  private Map<String, CompletableFuture<Void>> listingGates = Map.of();
  private S3BackupStore store;

  @BeforeEach
  void setUp() {
    final var config = new S3BackupConfig.Builder().withBucketName("test-bucket").build();
    store = spy(new S3BackupStore(config, client));

    lenient()
        .when(client.listObjectsV2(ArgumentMatchers.<Consumer<ListObjectsV2Request.Builder>>any()))
        .thenAnswer(
            invocation -> {
              final Consumer<ListObjectsV2Request.Builder> configurer = invocation.getArgument(0);
              final var builder = ListObjectsV2Request.builder();
              configurer.accept(builder);
              final var request = builder.build();
              requests.add(request);
              return listingGates
                  .getOrDefault(request.prefix(), CompletableFuture.completedFuture(null))
                  .thenApply(ignored -> respondTo(request));
            });

    lenient()
        .doAnswer(
            invocation -> {
              final BackupIdentifier id = invocation.getArgument(0);
              readManifests.add(id);
              final var noBackup = new NoBackupManifest(BackupIdentifierImpl.from(id));
              if (vanishedManifests.contains(id)) {
                return CompletableFuture.completedFuture(noBackup.toStatus());
              }
              return CompletableFuture.completedFuture(
                  noBackup.asInProgress(backupWithId(id)).toStatus());
            })
        .when(store)
        .readStatus(any());
  }

  @Test
  void shouldReadOnlyManifestsOfTheSelectedPage() {
    // when
    final var page =
        store
            .list(partition(1), ListOptions.newestFirst(OptionalLong.empty(), OptionalInt.of(3)))
            .join();

    // then
    assertThat(page)
        .extracting(status -> status.id().checkpointId())
        .containsExactly(999L, 700L, 700L, 500L);
    assertThat(readManifests)
        .containsExactlyInAnyOrder(id(1, 999), id(0, 700), id(2, 700), id(0, 500));
  }

  @Test
  void shouldEnumerateLegacyBackupsByCheckpointWithoutWalkingTheirContents() {
    // when
    store
        .list(partition(1), ListOptions.newestFirst(OptionalLong.empty(), OptionalInt.of(3)))
        .join();

    // then: current manifests are listed page by page under their own prefix
    assertThat(requests)
        .filteredOn(request -> request.prefix().equals("manifests/1/"))
        .extracting(ListObjectsV2Request::continuationToken)
        .containsExactly(null, "current-page-2");
    // legacy checkpoints are listed as common prefixes, never as objects
    assertThat(requests)
        .filteredOn(request -> request.prefix().equals("1/"))
        .allSatisfy(request -> assertThat(request.delimiter()).isEqualTo("/"))
        .extracting(ListObjectsV2Request::continuationToken)
        .containsExactly(null, "legacy-page-2");
    // only the selected legacy checkpoints are listed for their member copies
    assertThat(requests)
        .filteredOn(request -> request.prefix().matches("1/\\d+/"))
        .extracting(ListObjectsV2Request::prefix)
        .containsExactlyInAnyOrder("1/700/", "1/500/");
    assertThat(requests).allSatisfy(request -> assertThat(request.maxKeys()).isEqualTo(1000));
  }

  @Test
  void shouldContinueAfterTheCursor() {
    // when
    final var page =
        store
            .list(partition(1), ListOptions.newestFirst(OptionalLong.of(500), OptionalInt.of(5)))
            .join();

    // then
    assertThat(page)
        .extracting(status -> status.id().checkpointId())
        .containsExactly(16L, 15L, 14L, 13L, 12L);
    assertThat(readManifests)
        .containsExactlyInAnyOrder(id(1, 16), id(1, 15), id(1, 14), id(1, 13), id(1, 12));
    assertThat(requests).noneSatisfy(request -> assertThat(request.prefix()).matches("1/\\d+/"));
  }

  @Test
  void shouldListEverythingNewestFirstWithoutOptions() {
    // when
    final var statuses = store.list(partition(1)).join();

    // then
    final var expectedCheckpointIds = new ArrayList<Long>(List.of(999L, 700L, 700L, 500L));
    IntStream.iterate(CURRENT_FIRST_PAGE - 1, i -> i >= 0, i -> i - 1)
        .forEach(i -> expectedCheckpointIds.add((long) i));
    assertThat(statuses)
        .extracting(status -> status.id().checkpointId())
        .containsExactlyElementsOf(expectedCheckpointIds);
    assertThat(readManifests).hasSize(CURRENT_FIRST_PAGE + 4);
  }

  @Test
  void shouldSkipManifestsDeletedAfterListing() {
    // given
    vanishedManifests.add(id(1, 999));

    // when
    final var page =
        store
            .list(partition(1), ListOptions.newestFirst(OptionalLong.empty(), OptionalInt.of(2)))
            .join();

    // then
    assertThat(page)
        .extracting(status -> status.id().checkpointId())
        .containsExactly(700L, 700L, 500L);
    assertThat(page)
        .extracting(BackupStatus::id)
        .containsExactlyInAnyOrder(id(0, 700), id(2, 700), id(0, 500));
  }

  @Test
  void shouldSkipManifestKeysThatAreNotABackupIdentifier() {
    // given
    foreignCurrentKeys.addAll(
        List.of(
            "manifests/1/998/1x/manifest.json",
            "manifests/1/998/1/nested/manifest.json",
            "manifests/1/998/99999999999/manifest.json",
            "manifests/1/998/%s_1/manifest.json".formatted("a".repeat(64))));

    // when
    final var page =
        store
            .list(partition(1), ListOptions.newestFirst(OptionalLong.empty(), OptionalInt.of(2)))
            .join();

    // then
    assertThat(page)
        .extracting(status -> status.id().checkpointId())
        .containsExactly(999L, 700L, 700L);
  }

  @ParameterizedTest
  @EnumSource(Order.class)
  void shouldFillPageAfterLegacyCheckpointsWithNoMatchingBroker(final Order order) {
    // given
    legacyMembers.put(800L, List.of(1));
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.of(BrokerMemberId.from("2")), Optional.of(1), CheckpointPattern.any());

    // when
    final var page =
        store
            .list(wildcard, new ListOptions(order, OptionalLong.empty(), OptionalInt.of(1)))
            .join();

    // then
    assertThat(page).extracting(BackupStatus::id).containsExactly(id(2, 700));
    assertThat(readManifests).containsExactly(id(2, 700));
    assertThat(requests)
        .filteredOn(request -> request.prefix().matches("1/\\d+/"))
        .extracting(ListObjectsV2Request::prefix)
        .containsExactly(order == Order.ASCENDING ? "1/500/" : "1/800/", "1/700/");
  }

  @ParameterizedTest
  @EnumSource(Order.class)
  void shouldFillPageAfterLegacyCheckpointsWithoutManifests(final Order order) {
    // given
    legacyMembers.put(800L, List.of(0));
    vanishedManifests.addAll(List.of(id(0, 500), id(0, 700), id(2, 700)));
    final var cursor = OptionalLong.of(order == Order.ASCENDING ? 16 : 999);

    // when
    final var page =
        store.list(partition(1), new ListOptions(order, cursor, OptionalInt.of(2))).join();

    // then
    assertThat(page)
        .extracting(status -> status.id().checkpointId())
        .containsExactlyElementsOf(
            order == Order.ASCENDING ? List.of(800L, 999L) : List.of(800L, 16L));
    assertThat(readManifests)
        .containsExactlyInAnyOrder(
            id(0, 500),
            id(0, 700),
            id(2, 700),
            id(0, 800),
            id(1, order == Order.ASCENDING ? 999 : 16));
  }

  @Test
  void shouldNotRefillForMissingCopyOfExistingCheckpoint() {
    // given
    vanishedManifests.add(id(0, 700));

    // when
    final var page =
        store
            .list(partition(1), ListOptions.newestFirst(OptionalLong.of(999), OptionalInt.of(1)))
            .join();

    // then
    assertThat(page).extracting(BackupStatus::id).containsExactly(id(2, 700));
    assertThat(readManifests).containsExactlyInAnyOrder(id(0, 700), id(2, 700));
  }

  @ParameterizedTest
  @EnumSource(Order.class)
  void shouldReturnEmptyWhenNoMatchingLegacyManifestExists(final Order order) {
    // given
    vanishedManifests.add(id(2, 700));
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.of(BrokerMemberId.from("2")), Optional.of(1), CheckpointPattern.any());

    // when
    final var page =
        store
            .list(wildcard, new ListOptions(order, OptionalLong.empty(), OptionalInt.of(1)))
            .join();

    // then
    assertThat(page).isEmpty();
    assertThat(readManifests).containsExactly(id(2, 700));
    assertThat(requests)
        .filteredOn(request -> request.prefix().matches("1/\\d+/"))
        .extracting(ListObjectsV2Request::prefix)
        .containsExactlyInAnyOrder("1/500/", "1/700/");
  }

  @ParameterizedTest
  @EnumSource(Order.class)
  void shouldReturnShortPageOnlyAfterExhaustingCandidates(final Order order) {
    // given
    legacyMembers.put(800L, List.of(1));
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.of(BrokerMemberId.from("2")), Optional.of(1), CheckpointPattern.any());

    // when
    final var page =
        store
            .list(wildcard, new ListOptions(order, OptionalLong.empty(), OptionalInt.of(2)))
            .join();

    // then
    assertThat(page).extracting(BackupStatus::id).containsExactly(id(2, 700));
    assertThat(readManifests).containsExactly(id(2, 700));
    assertThat(requests)
        .filteredOn(request -> request.prefix().matches("1/\\d+/"))
        .extracting(ListObjectsV2Request::prefix)
        .containsExactlyInAnyOrder("1/500/", "1/700/", "1/800/");
    assertThat(requests)
        .filteredOn(request -> request.prefix().equals("1/"))
        .extracting(ListObjectsV2Request::continuationToken)
        .containsExactly(null, "legacy-page-2");
  }

  @Test
  void shouldPropagateManifestReadFailureWhenRefillingPage() {
    // given
    vanishedManifests.addAll(List.of(id(0, 700), id(2, 700)));
    final var failure = new RuntimeException("Cannot read manifest");
    doReturn(CompletableFuture.failedFuture(failure)).when(store).readStatus(id(0, 500));

    // when
    final var page =
        store.list(partition(1), ListOptions.newestFirst(OptionalLong.of(999), OptionalInt.of(1)));

    // then
    assertThatThrownBy(page::join).hasRootCause(failure);
  }

  @ParameterizedTest
  @CsvSource({"ASCENDING,700", "ASCENDING,701", "DESCENDING,699", "DESCENDING,700"})
  void shouldSkipListingsWhenCursorExcludesExactCheckpoint(final Order order, final long cursor) {
    // when
    final var page =
        store
            .list(
                EXACT_CHECKPOINT,
                new ListOptions(order, OptionalLong.of(cursor), OptionalInt.empty()))
            .join();

    // then
    assertThat(page).isEmpty();
    assertThat(requests).isEmpty();
    assertThat(readManifests).isEmpty();
  }

  @Test
  void shouldFailListingWhenSubmittingTheFirstPageThrows() {
    // given
    final var failure = new IllegalStateException("Client closed");
    doThrow(failure)
        .when(client)
        .listObjectsV2(ArgumentMatchers.<Consumer<ListObjectsV2Request.Builder>>any());

    // when
    final var statuses = store.list(EXACT_CHECKPOINT);

    // then
    assertThatThrownBy(() -> statuses.get(5, TimeUnit.SECONDS)).hasRootCause(failure);
  }

  @ParameterizedTest
  @ValueSource(strings = {"manifests/1/700/", "1/700/"})
  void shouldPropagateExactListingFailureWithoutWaitingForOtherLayout(final String failingPrefix) {
    // given
    listingGates =
        Map.of("manifests/1/700/", new CompletableFuture<>(), "1/700/", new CompletableFuture<>());
    final var failure = new RuntimeException("Cannot list backups");

    // when
    final var statuses = store.list(EXACT_CHECKPOINT);
    awaitBothListings();
    listingGates.get(failingPrefix).completeExceptionally(failure);

    // then
    assertThatThrownBy(() -> statuses.get(5, TimeUnit.SECONDS)).hasRootCause(failure);
    assertThat(readManifests).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldPropagateCurrentFailureWhileSubmittingFirstLegacyRequest(final boolean knownPartition)
      throws Exception {
    // given
    final var wildcard =
        knownPartition
            ? EXACT_CHECKPOINT
            : new BackupIdentifierWildcardImpl(
                Optional.empty(), Optional.empty(), CheckpointPattern.of(700));
    final var current = new CompletableFuture<ListObjectsV2Response>();
    final var submitting = new CompletableFuture<Void>();
    final var release = new CompletableFuture<Void>();
    doReturn(current)
        .doAnswer(
            invocation -> {
              submitting.complete(null);
              release.join();
              return CompletableFuture.completedFuture(prefixes(List.of(), null));
            })
        .when(client)
        .listObjectsV2(ArgumentMatchers.<Consumer<ListObjectsV2Request.Builder>>any());

    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        // when
        final var lookup = executor.submit(() -> store.list(wildcard));
        submitting.get(5, TimeUnit.SECONDS);
        final var failure = new RuntimeException("Cannot list current backups");
        executor.submit(() -> current.completeExceptionally(failure));

        // then
        final var statuses = lookup.get(5, TimeUnit.SECONDS);
        assertThatThrownBy(() -> statuses.get(5, TimeUnit.SECONDS)).hasRootCause(failure);
      } finally {
        release.complete(null);
      }
    }
  }

  @Test
  void shouldPropagateLegacyFailureWhileSubmittingCurrentContinuation() throws Exception {
    // given
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.empty(), CheckpointPattern.of(700));
    final var current = new CompletableFuture<Void>();
    final var legacy = new CompletableFuture<Void>();
    listingGates = Map.of("manifests/", current, "", legacy);
    final var statuses = store.list(wildcard);
    awaitBothListings();
    final var submitting = new CompletableFuture<Void>();
    final var release = new CompletableFuture<Void>();
    doAnswer(
            invocation -> {
              submitting.complete(null);
              release.join();
              return CompletableFuture.completedFuture(objects(List.of(), null));
            })
        .when(client)
        .listObjectsV2(ArgumentMatchers.<Consumer<ListObjectsV2Request.Builder>>any());

    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        // when
        executor.submit(() -> current.complete(null));
        submitting.get(5, TimeUnit.SECONDS);
        final var failure = new RuntimeException("Cannot list legacy backups");
        executor.submit(() -> legacy.completeExceptionally(failure));

        // then
        assertThatThrownBy(() -> statuses.get(5, TimeUnit.SECONDS)).hasRootCause(failure);
      } finally {
        release.complete(null);
      }
    }
  }

  @Test
  void shouldNotStartLegacyMembersWhenCurrentListingHasAlreadyFailed() {
    // given
    final var failure = new RuntimeException("Cannot list backups");
    listingGates = Map.of("manifests/1/700/", CompletableFuture.failedFuture(failure));

    // when
    final var statuses = store.list(EXACT_CHECKPOINT);

    // then
    assertThatThrownBy(() -> statuses.get(5, TimeUnit.SECONDS)).hasRootCause(failure);
    assertThat(requests)
        .extracting(ListObjectsV2Request::prefix)
        .containsExactly("manifests/1/700/");
  }

  @ParameterizedTest
  @CsvSource({"manifests/,''", "'',manifests/"})
  void shouldStopExactListingsAfterEitherLayoutFails(
      final String failingPrefix, final String pendingPrefix) {
    // given
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.empty(), CheckpointPattern.of(700));
    final var failed = new CompletableFuture<Void>();
    final var pending = new CompletableFuture<Void>();
    listingGates = Map.of(failingPrefix, failed, pendingPrefix, pending);
    final var failure = new RuntimeException("Cannot list backups");

    // when
    final var statuses = store.list(wildcard);
    awaitBothListings();
    failed.completeExceptionally(failure);
    assertThatThrownBy(() -> statuses.get(5, TimeUnit.SECONDS)).hasRootCause(failure);
    pending.complete(null);

    // then: neither a continuation page nor a member listing should start
    assertThat(requests)
        .extracting(ListObjectsV2Request::prefix)
        .containsExactlyInAnyOrder("manifests/", "");
    assertThat(readManifests).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"ASCENDING,699", "DESCENDING,701"})
  void shouldListBothLayoutsConcurrentlyForAnExactCheckpoint(final Order order, final long cursor) {
    // given
    final var releaseListings = new CompletableFuture<Void>();
    listingGates = Map.of("manifests/1/700/", releaseListings, "1/700/", releaseListings);

    // when
    final var statuses =
        store.list(
            EXACT_CHECKPOINT, new ListOptions(order, OptionalLong.of(cursor), OptionalInt.empty()));

    // then: both requests have started before either response is available
    awaitBothListings();
    assertThat(requests)
        .extracting(ListObjectsV2Request::prefix)
        .containsExactlyInAnyOrder("manifests/1/700/", "1/700/");
    releaseListings.complete(null);
    assertThat(statuses.join())
        .extracting(BackupStatus::id)
        .containsExactlyInAnyOrder(id(0, 700), id(1, 700), id(2, 700));
  }

  @Test
  void shouldSkipStreamingPagesWhenLookingUpACheckpointAcrossPartitions() {
    // given
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.empty(), CheckpointPattern.of(700));

    // when
    final var statuses = store.list(wildcard).join();

    // then: two current pages, two root pages and one member listing per legacy partition
    assertThat(statuses)
        .extracting(BackupStatus::id)
        .containsExactlyInAnyOrder(
            id(0, 700),
            id(2, 700),
            new BackupIdentifierImpl(0, 2, 700),
            new BackupIdentifierImpl(1, 3, 700));
    assertThat(requests)
        .extracting(ListObjectsV2Request::prefix)
        .containsExactlyInAnyOrder("manifests/", "manifests/", "", "", "1/700/", "2/700/");
  }

  @Test
  void shouldKeepAllPartitionsOfTheSelectedLegacyCheckpoint() {
    // given
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.empty(), CheckpointPattern.any());

    // when
    final var statuses =
        store
            .list(wildcard, ListOptions.newestFirst(OptionalLong.empty(), OptionalInt.of(1)))
            .join();

    // then
    assertThat(statuses)
        .extracting(BackupStatus::id)
        .containsExactlyInAnyOrder(
            id(0, 700),
            id(2, 700),
            new BackupIdentifierImpl(0, 2, 700),
            new BackupIdentifierImpl(1, 3, 700));
    assertThat(requests)
        .extracting(ListObjectsV2Request::prefix)
        .containsExactlyInAnyOrder(
            "manifests/", "manifests/", "", "", "1/", "1/", "2/", "1/700/", "2/700/");
  }

  private void awaitBothListings() {
    Awaitility.await().untilAsserted(() -> assertThat(requests).hasSize(2));
  }

  private ListObjectsV2Response respondTo(final ListObjectsV2Request request) {
    final var prefix = request.prefix();
    final var delimited = "/".equals(request.delimiter());
    final var token = request.continuationToken();
    if (prefix.equals("manifests/1/700/") && !delimited) {
      return objects(List.of("manifests/1/700/1/manifest.json"), null);
    }
    if (prefix.equals("manifests/1/") && !delimited) {
      if (token == null) {
        return objects(
            IntStream.range(0, CURRENT_FIRST_PAGE)
                .mapToObj("manifests/1/%d/1/manifest.json"::formatted)
                .toList(),
            "current-page-2");
      }
      final var keys = new ArrayList<>(foreignCurrentKeys);
      keys.add("manifests/1/999/1/manifest.json");
      return objects(keys, null);
    }
    if (prefix.equals("1/") && delimited) {
      final var checkpoints = legacyMembers.keySet().stream().map("1/%d/"::formatted).toList();
      return token == null
          ? prefixes(checkpoints.subList(0, 1), "legacy-page-2")
          : prefixes(checkpoints.subList(1, checkpoints.size()), null);
    }
    if (delimited) {
      for (final var checkpoint : legacyMembers.entrySet()) {
        if (prefix.equals("1/%d/".formatted(checkpoint.getKey()))) {
          return prefixes(
              checkpoint.getValue().stream().map(member -> prefix + member + "/").toList(), null);
        }
      }
    }
    if (prefix.equals("manifests/") && !delimited) {
      return token == null
          ? objects(List.of("manifests/1/0/1/manifest.json"), "current-page-2")
          : objects(
              List.of(
                  "manifests/1/700/0/manifest.json", // also present in the legacy layout
                  "manifests/3/700/1/manifest.json"),
              null);
    }
    if (prefix.isEmpty() && delimited) {
      return token == null
          ? prefixes(List.of("1/"), "root-page-2")
          : prefixes(
              List.of(
                  "2/",
                  "2x/",
                  "99999999999/",
                  "contents/",
                  "manifests/",
                  "metadata/",
                  "other/",
                  "streaming/"),
              null);
    }
    if (prefix.equals("2/") && delimited) {
      return prefixes(List.of("2/700/"), null);
    }
    if (prefix.equals("2/700/") && delimited) {
      return prefixes(List.of("2/700/0/", "2/700/1x/"), null);
    }
    if (prefix.isEmpty() && !delimited) {
      if (token == null) {
        return objects(
            List.of("1/700/0/manifest.json", "1/700/2/manifest.json", "2/700/0/manifest.json"),
            "0");
      }
      final int start = Integer.parseInt(token);
      final int end = Math.min(start + request.maxKeys(), 10_000);
      return objects(
          IntStream.range(start, end).mapToObj("streaming/1/%d.seg"::formatted).toList(),
          end < 10_000 ? Integer.toString(end) : null);
    }
    throw new AssertionError("Unexpected listing request: " + request);
  }

  private static ListObjectsV2Response objects(final List<String> keys, final String nextToken) {
    return ListObjectsV2Response.builder()
        .contents(keys.stream().map(key -> S3Object.builder().key(key).build()).toList())
        .nextContinuationToken(nextToken)
        .build();
  }

  private static ListObjectsV2Response prefixes(
      final List<String> commonPrefixes, final String nextToken) {
    return ListObjectsV2Response.builder()
        .commonPrefixes(
            commonPrefixes.stream()
                .map(prefix -> CommonPrefix.builder().prefix(prefix).build())
                .toList())
        .nextContinuationToken(nextToken)
        .build();
  }

  private static BackupIdentifierWildcardImpl partition(final int partitionId) {
    return new BackupIdentifierWildcardImpl(
        Optional.empty(), Optional.of(partitionId), CheckpointPattern.any());
  }

  private static BackupIdentifierImpl id(final int nodeId, final long checkpointId) {
    return new BackupIdentifierImpl(nodeId, 1, checkpointId);
  }

  private static io.camunda.zeebe.backup.api.Backup backupWithId(final BackupIdentifier id) {
    try {
      return TestBackupProvider.minimalBackupWithId(BackupIdentifierImpl.from(id));
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
