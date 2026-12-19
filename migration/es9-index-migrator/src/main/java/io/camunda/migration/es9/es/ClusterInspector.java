/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Bytes;
import co.elastic.clients.elasticsearch._types.ExpandWildcard;
import co.elastic.clients.elasticsearch._types.Level;
import co.elastic.clients.elasticsearch._types.ShardStatistics;
import co.elastic.clients.elasticsearch.cat.indices.IndicesRecord;
import co.elastic.clients.elasticsearch.indices.DataStream;
import co.elastic.clients.elasticsearch.indices.IndexSettings;
import co.elastic.clients.elasticsearch.indices.IndexState;
import co.elastic.clients.elasticsearch.indices.stats.IndicesStats;
import co.elastic.clients.elasticsearch.indices.stats.ShardSequenceNumber;
import co.elastic.clients.elasticsearch.indices.stats.ShardStats;
import co.elastic.clients.json.JsonData;
import io.camunda.migration.es9.model.IndexInfo;
import io.camunda.migration.es9.model.TmpCopy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Reads what {@code prepare} needs from Elasticsearch. */
@NullMarked
public final class ClusterInspector {

  /** {@code index.version.created} of the first 8.x release, {@code 8.0.0}. */
  private static final int FIRST_ES8_INDEX_VERSION = 8_000_000;

  private static final int DEFAULT_MAX_SHARDS_PER_NODE = 1000;

  /** Node role letters of {@code _cat/nodes} that hold data, the frozen tier ({@code f}) apart. */
  private static final String NON_FROZEN_DATA_ROLES = "dhswc";

  private static final Logger LOG = LoggerFactory.getLogger(ClusterInspector.class);

  private final ElasticsearchClient client;
  private final Retrier retrier;

  public ClusterInspector(final ElasticsearchClient client, final Retrier retrier) {
    this.client = client;
    this.retrier = retrier;
  }

  /** The version number of the server, for example {@code 8.19.23}. */
  public String serverVersion() throws IOException {
    return retrier.call("read the server version", this::readServerVersion);
  }

  private String readServerVersion() throws IOException {
    return client.info().version().number();
  }

  /** Every index created before ES 8, closed, hidden and system ones included. */
  public List<IndexInfo> pre8Indices() throws IOException {
    final var cat =
        retrier
            .call(
                "list the indices",
                () ->
                    client
                        .cat()
                        .indices(
                            r ->
                                r.index("*").expandWildcards(ExpandWildcard.All).bytes(Bytes.Bytes))
                        .indices())
            .stream()
            .collect(Collectors.toMap(IndicesRecord::index, r -> r));
    final var systemIndices = systemIndices();
    final var indices = new ArrayList<IndexInfo>();
    final var response =
        retrier
            .call(
                "read the index settings",
                () -> client.indices().get(g -> g.index("*").expandWildcards(ExpandWildcard.All)))
            .indices();
    for (final var entry : response.entrySet()) {
      final var name = entry.getKey();
      final var indexSettings = indexSettings(name, entry.getValue());
      if (createdVersion(name, indexSettings) >= FIRST_ES8_INDEX_VERSION) {
        continue;
      }
      final var record = cat.get(name);
      final var closed = record != null && "close".equals(record.status());
      final var unreadable = record != null && "red".equals(record.health());
      final var system = systemIndices.contains(name);
      indices.add(
          new IndexInfo(
              name,
              closed,
              unreadable,
              system,
              closed || unreadable || system ? -1 : exactDocCount(name),
              closed || unreadable || system ? -1 : sizeBytes(record),
              !entry.getValue().aliases().isEmpty()));
    }
    LOG.debug("scanned {} indices, {} created before ES 8", response.size(), indices.size());
    return indices;
  }

  /** The size of the primary shards; ES counts it per cat call, so it can lag by seconds. */
  static long sizeBytes(final @Nullable IndicesRecord record) {
    final var size = record == null ? null : record.priStoreSize();
    return size == null ? -1 : Long.parseLong(size);
  }

  /**
   * The indices ES reports as system indices: those of the system features, and the backing indices
   * of data streams.
   */
  private Set<String> systemIndices() throws IOException {
    final var names = new HashSet<String>();
    retrier
        .call("read the system features", () -> client.migration().getFeatureUpgradeStatus())
        .features()
        .forEach(f -> f.indices().forEach(i -> names.add(i.index())));
    retrier
        .call(
            "read the data streams",
            () ->
                client
                    .indices()
                    .getDataStream(g -> g.name("*").expandWildcards(ExpandWildcard.All)))
        .dataStreams()
        .forEach(s -> s.indices().forEach(i -> names.add(i.indexName())));
    LOG.debug("system indices reported by ES: {}", names);
    return names;
  }

  private static IndexSettings indexSettings(final String name, final IndexState state) {
    final var settings = state.settings();
    final var index = settings == null ? null : settings.index();
    if (index == null) {
      throw missingSetting(name, "index");
    }
    return index;
  }

  private static int createdVersion(final String name, final IndexSettings index) {
    final var versioning = index.version();
    if (versioning == null) {
      throw missingSetting(name, "index.version.created");
    }
    return intSetting(name, "index.version.created", versioning.created());
  }

  /**
   * An index whose settings cannot be read must not be skipped silently: it could be a pre-8 index
   * that would then escape every blocker. The Job crashes and Kubernetes retries it.
   */
  private static int intSetting(
      final String index, final String setting, final @Nullable String value) {
    if (value == null) {
      throw missingSetting(index, setting);
    }
    return Integer.parseInt(value);
  }

  private static IllegalStateException missingSetting(final String index, final String setting) {
    return new IllegalStateException(
        "Elasticsearch returned no " + setting + " for index " + index);
  }

  /**
   * A closed or unreadable index cannot be counted; it is a blocker anyway, so its count does not
   * matter. Nor does that of a system index, which a user may not be allowed to refresh. A refresh
   * or count that failed on a shard still answers with HTTP 200 and would count too few documents,
   * so it is retried like a transient error instead of being trusted.
   */
  public long exactDocCount(final String index) throws IOException {
    return retrier.call(
        "count " + index,
        () -> {
          requireNoFailedShards(client.indices().refresh(r -> r.index(index)).shards(), index);
          final var count = client.count(c -> c.index(index));
          requireNoFailedShards(count.shards(), index);
          return count.count();
        });
  }

  static void requireNoFailedShards(final @Nullable ShardStatistics shards, final String index)
      throws IOException {
    if (shards != null && shards.failed().intValue() > 0) {
      throw new IOException(
          "%d of %d shards of %s failed to answer"
              .formatted(shards.failed().intValue(), shards.total().intValue(), index));
    }
  }

  /** Streams with at least one backing index in {@code pre8Names}, by stream name. */
  public Set<String> streamsWithPre8Backing(final Set<String> pre8Names) throws IOException {
    return retrier.call("scan the data streams", () -> readStreamsWithPre8Backing(pre8Names));
  }

  private Set<String> readStreamsWithPre8Backing(final Set<String> pre8Names) throws IOException {
    return client
        .indices()
        .getDataStream(g -> g.name("*").expandWildcards(ExpandWildcard.All))
        .dataStreams()
        .stream()
        .filter(s -> s.indices().stream().anyMatch(i -> pre8Names.contains(i.indexName())))
        .map(DataStream::name)
        .collect(Collectors.toSet());
  }

  /**
   * The indices whose marker is ours, meaning it is readable and names the index itself as its
   * source, and the temporary copies with what their marker says.
   */
  public MarkerScan markers() throws IOException {
    return retrier.call("scan the markers", this::readMarkers);
  }

  private MarkerScan readMarkers() throws IOException {
    final var mappings =
        client
            .indices()
            .getMapping(g -> g.index("*").expandWildcards(ExpandWildcard.All))
            .mappings();
    final var marked = new HashSet<String>();
    final var copies = new ArrayList<TmpMarked>();
    for (final var entry : mappings.entrySet()) {
      final var name = entry.getKey();
      final var meta = entry.getValue().mappings().meta();
      final var raw = meta.get(TmpCopy.Marker.KEY);
      final var isCopy = name.startsWith(TmpCopy.TMP_PREFIX);
      if (isCopy) {
        copies.add(new TmpMarked(name, raw == null ? null : parseMarker(raw)));
      } else if (isSourceOf(name, raw == null ? null : parseMarker(raw))) {
        marked.add(name);
      }
    }
    return new MarkerScan(marked, copies);
  }

  /** Null when the marker is not ours or malformed; {@code migrate} deletes such a copy. */
  static TmpCopy.@Nullable Marker parseMarker(final JsonData json) {
    final Map<?, ?> entry;
    try {
      entry = json.to(Map.class);
    } catch (final RuntimeException e) {
      return null;
    }
    return TmpCopy.Marker.parse(entry);
  }

  /**
   * What exists under the name of a source index that a copy points at. An alias or data stream of
   * that name is not the source. A closed or unreadable source cannot be counted or compared, so it
   * is assumed non-empty and changed, which makes the copy a blocker.
   */
  public TmpCopy.Source inspectSource(final TmpCopy.Marker marker, final Set<String> markedIndices)
      throws IOException {
    return inspectSource(
        marker.sourceName(), marker.baselines(), markedIndices.contains(marker.sourceName()));
  }

  /**
   * What an earlier run left of the copy of one source: the temporary copy with its marker, and
   * what exists under the source's name.
   */
  public CopyState copyState(final String source) throws IOException {
    final var tmp = TmpCopy.tmpName(source);
    final var copyExists = nameInUse(tmp);
    final var marker = copyExists ? markerOf(tmp) : null;
    final var sourceState =
        inspectSource(
            source,
            marker == null ? null : marker.baselines(),
            isSourceOf(source, markerOf(source)));
    return new CopyState(marker, copyExists, sourceState);
  }

  private static boolean isSourceOf(final String index, final TmpCopy.@Nullable Marker marker) {
    return marker != null && marker.sourceName().equals(index);
  }

  /** The readable marker of the index, or null when it has none or the index is missing. */
  private TmpCopy.@Nullable Marker markerOf(final String index) throws IOException {
    final var mappings =
        retrier
            .call(
                "read the marker of " + index,
                () ->
                    client
                        .indices()
                        .getMapping(
                            g ->
                                g.index(index)
                                    .expandWildcards(ExpandWildcard.All)
                                    .ignoreUnavailable(true)))
            .mappings()
            .get(index);
    final var raw = mappings == null ? null : mappings.mappings().meta().get(TmpCopy.Marker.KEY);
    return raw == null ? null : parseMarker(raw);
  }

  /**
   * @param baselines those of the copy's marker; without them nothing can be compared, so the
   *     source counts as unchanged
   * @param hasOwnMarker whether the source's own mapping carries a marker that names it
   */
  private TmpCopy.Source inspectSource(
      final String name, final @Nullable Map<String, Long> baselines, final boolean hasOwnMarker)
      throws IOException {
    final boolean indexExists = nameInUse(name);
    final var state =
        indexExists
            ? retrier
                .call("read " + name, () -> client.indices().get(g -> g.index(name)))
                .indices()
                .get(name)
            : null;
    if (state == null) {
      return TmpCopy.Source.missing();
    }
    final var pre8 = createdVersion(name, indexSettings(name, state)) < FIRST_ES8_INDEX_VERSION;
    // a clone whose shards have not started has no mapping yet, so no marker, but it names its
    // source: it is still ours
    final var cloneOfTheCopy =
        hasOwnMarker || isResizedFrom(indexSettings(name, state), TmpCopy.tmpName(name));
    if (isClosedOrUnreadable(name)) {
      LOG.warn(
          "source index {} of a temporary copy is closed or unreadable, assuming it changed", name);
      return TmpCopy.Source.unreadable(pre8, cloneOfTheCopy);
    }
    return TmpCopy.Source.builder()
        .exists(true)
        .pre8(pre8)
        .nonEmpty(exactDocCount(name) > 0)
        .cloneOfTheCopy(cloneOfTheCopy)
        .changedSinceBaselines(pre8 && baselines != null && changedSince(name, baselines))
        .build();
  }

  /** Whether the index is a clone or shrink of the named index, as its settings say. */
  static boolean isResizedFrom(final IndexSettings index, final String source) {
    final var resize = index.otherSettings().get("resize");
    if (resize == null) {
      return false;
    }
    final var name = resize.toJson().asJsonObject().getJsonObject("source");
    return name != null && source.equals(name.getString("name", null));
  }

  /** Whether an index, alias or data stream of that name exists. */
  private boolean nameInUse(final String name) throws IOException {
    return retrier
        .call("check that " + name + " exists", () -> client.indices().exists(e -> e.index(name)))
        .value();
  }

  /** Whether the index exists, is open and is red, which a node restart can cause for a while. */
  public boolean isRed(final String index) throws IOException {
    return nameInUse(index)
        && retrier
            .call(
                "list " + index,
                () ->
                    client
                        .cat()
                        .indices(r -> r.index(index).expandWildcards(ExpandWildcard.All))
                        .indices())
            .stream()
            .anyMatch(r -> "red".equals(r.health()) && !"close".equals(r.status()));
  }

  public boolean isClosedOrUnreadable(final String index) throws IOException {
    return catIndices(index).stream()
        .anyMatch(r -> "close".equals(r.status()) || "red".equals(r.health()));
  }

  public boolean isClosed(final String index) throws IOException {
    return catIndices(index).stream().anyMatch(r -> "close".equals(r.status()));
  }

  private List<IndicesRecord> catIndices(final String index) throws IOException {
    return retrier.call(
        "list " + index,
        () ->
            client
                .cat()
                .indices(r -> r.index(index).expandWildcards(ExpandWildcard.All))
                .indices());
  }

  /** The highest sequence number of every primary shard of an index, by shard number. */
  public Map<String, Long> seqNoBaselines(final String index) throws IOException {
    final var stats = shardStats(index);
    if (stats == null) {
      throw new IllegalStateException("Elasticsearch returned no stats for index " + index);
    }
    return baselines(stats.shards(), index);
  }

  static Map<String, Long> baselines(
      final Map<String, List<ShardStats>> shards, final String index) {
    final var baselines = new HashMap<String, Long>();
    shards.forEach((shard, copies) -> primarySeqNo(copies).ifPresent(n -> baselines.put(shard, n)));
    if (baselines.size() != shards.size()) {
      throw new IllegalStateException(
          "Elasticsearch returned no sequence number for a shard of " + index);
    }
    return baselines;
  }

  /**
   * Whether the highest sequence number of any primary shard differs from the stored baseline. A
   * shard that is missing from the answer cannot be compared, so it counts as changed.
   */
  public boolean changedSince(final String index, final Map<String, Long> baselines)
      throws IOException {
    final var stats = shardStats(index);
    return stats == null || differs(stats.shards(), baselines);
  }

  static boolean differs(
      final Map<String, List<ShardStats>> shards, final Map<String, Long> baselines) {
    return !shards.keySet().equals(baselines.keySet())
        || shards.entrySet().stream()
            .anyMatch(
                shard ->
                    !primarySeqNo(shard.getValue())
                        .equals(Optional.ofNullable(baselines.get(shard.getKey()))));
  }

  private @Nullable IndicesStats shardStats(final String index) throws IOException {
    return retrier
        .call(
            "read the stats of " + index,
            () -> {
              final var response = client.indices().stats(s -> s.index(index).level(Level.Shards));
              requireNoFailedShards(response.shards(), index);
              return response;
            })
        .indices()
        .get(index);
  }

  private static Optional<Long> primarySeqNo(final List<ShardStats> stats) {
    final var primaries =
        stats.stream().filter(c -> c.routing() == null || c.routing().primary()).toList();
    if (primaries.size() > 1) {
      throw new IllegalStateException(
          "Elasticsearch returned " + primaries.size() + " primary copies of one shard");
    }
    return primaries.stream()
        .map(ShardStats::seqNo)
        .filter(Objects::nonNull)
        .findFirst()
        .map(ShardSequenceNumber::maxSeqNo);
  }

  /** The names of the snapshots that are running now. */
  public List<String> runningSnapshots() throws IOException {
    return retrier
        .call("list the running snapshots", () -> client.snapshot().status(s -> s))
        .snapshots()
        .stream()
        .map(s -> s.repository() + "/" + s.snapshot())
        .toList();
  }

  /**
   * The reindex and by-query tasks that run now and that this migrator did not start, such as the
   * ones Optimize leaves behind in Elasticsearch after its pod is gone. Our own reindex tasks, and
   * their slices, carry an {@code X-Opaque-Id} that starts with {@code es9-migration-}. A child
   * task counts too: its parent may be a task of another action that the listing does not include.
   */
  public List<String> foreignWriteTasks() throws IOException {
    final var listing =
        retrier.call(
            "list the write tasks",
            () -> {
              final var response =
                  client.tasks().list(l -> l.actions("*reindex", "*byquery").detailed(false));
              // a listing with failures can miss a task, and a missed task is a missed writer
              if (!response.nodeFailures().isEmpty() || !response.taskFailures().isEmpty()) {
                throw new IOException(
                    "the list of write tasks is incomplete, node failures: "
                        + response.nodeFailures()
                        + ", task failures: "
                        + response.taskFailures());
              }
              return response;
            });
    return listing.nodes().values().stream()
        .flatMap(node -> node.tasks().values().stream())
        .filter(
            task -> {
              final var opaqueId = task.headers().get("X-Opaque-Id");
              return opaqueId == null || !opaqueId.startsWith("es9-migration-");
            })
        .map(task -> task.action() + " " + task.node() + ":" + task.id())
        .toList();
  }

  /** Whether {@code _migration/system_features} has anything left to migrate. */
  public boolean systemFeaturesNeedMigration() throws IOException {
    return retrier.call("read the system features", this::readSystemFeaturesNeedMigration);
  }

  private boolean readSystemFeaturesNeedMigration() throws IOException {
    return client.migration().getFeatureUpgradeStatus().features().stream()
        .anyMatch(f -> !"NO_MIGRATION_NEEDED".equals(f.migrationStatus().jsonValue()));
  }

  /** Shards that count against the limit now, and the limit of the whole cluster. */
  public ShardBudget shardBudget() throws IOException {
    final var health = retrier.call("read the cluster health", () -> client.cluster().health());
    final var current =
        health.activeShards() + health.initializingShards() + health.unassignedShards();

    final var settings =
        retrier.call(
            "read the cluster settings",
            () -> client.cluster().getSettings(s -> s.includeDefaults(true).flatSettings(true)));
    final int perNode =
        Stream.of(settings.transient_(), settings.persistent(), settings.defaults())
            .map(m -> m.get("cluster.max_shards_per_node"))
            .filter(Objects::nonNull)
            .map(v -> Integer.parseInt(v.to(String.class)))
            .findFirst()
            .orElse(DEFAULT_MAX_SHARDS_PER_NODE);

    final long dataNodes =
        retrier
            .call("list the nodes", () -> client.cat().nodes(n -> n.h("node.role")))
            .nodes()
            .stream()
            .filter(n -> hasNonFrozenDataRole(n.nodeRole()))
            .count();
    LOG.debug(
        "shard budget: {} shards, {} per node, {} non-frozen data nodes",
        current,
        perNode,
        dataNodes);
    return new ShardBudget(current, perNode * (int) dataNodes);
  }

  private static boolean hasNonFrozenDataRole(final @Nullable String roles) {
    return roles != null && roles.chars().anyMatch(c -> NON_FROZEN_DATA_ROLES.indexOf(c) >= 0);
  }

  public record ShardBudget(int currentShards, int limit) {}

  public record CopyState(
      TmpCopy.@Nullable Marker marker, boolean copyExists, TmpCopy.Source source) {}

  public record TmpMarked(String name, TmpCopy.@Nullable Marker marker) {}

  public record MarkerScan(Set<String> markedIndices, List<TmpMarked> copies) {}
}
