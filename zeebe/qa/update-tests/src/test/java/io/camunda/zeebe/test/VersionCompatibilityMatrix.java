/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.test;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.zeebe.test.VersionCompatibilityMatrix.GithubAPI.Ref;
import io.camunda.zeebe.util.SemanticVersion;
import io.camunda.zeebe.util.StreamUtil;
import io.camunda.zeebe.util.VersionUtil;
import io.camunda.zeebe.util.VisibleForTesting;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Provides combinations of versions that should be compatible with each other. This matrix is used
 * in {@link RollingUpdateTest}.
 */
@SuppressWarnings("unused")
final class VersionCompatibilityMatrix {

  private static final Logger LOG = LoggerFactory.getLogger(VersionCompatibilityMatrix.class);

  /**
   * Explicitly known incompatible upgrade paths which must be excluded from the compatibility
   * matrix.
   *
   * <p>Each entry encodes a range:
   *
   * <ul>
   *   <li><code>from</code>: the first source patch on a given minor that introduces an
   *       incompatibility (all later patches on that minor are also affected)
   *   <li><code>to</code>: the <strong>first compatible</strong> target patch on the next minor
   *       (all earlier patches on that minor are incompatible)
   * </ul>
   *
   * For example, an entry <code>(8.5.17, 8.6.13)</code> means all upgrades from <code>8.5.[17+]
   * </code> to <code>8.6.0</code> through <code>8.6.12</code> are incompatible.
   */
  private static final List<UpgradePath> INCOMPATIBLE_UPGRADES =
      List.of(
          // https://camunda.slack.com/archives/C013MEVQ4M9/p1763733819656189?thread_ts=1763726918.300319&cid=C013MEVQ4M9
          new UpgradePath(parseVersion("8.5.17"), parseVersion("8.6.13"))
          // add further incompatible combinations here if needed
          );

  /**
   * The minimum supported version. Only versions at or above this are included in the {@link
   * #full()} matrix.
   */
  private static final SemanticVersion MINIMUM_SUPPORTED_VERSION = parseVersion("8.6.0");

  private final VersionProvider versionProvider;
  private VersionCompatibilityConfig config =
      new VersionCompatibilityConfig() {
        @Override
        public SemanticVersion getCurrentVersion() {
          return VersionUtil.getSemanticVersion().orElseThrow();
        }

        @Override
        public Optional<SemanticVersion> getPreviousMinorVersion() {
          return VersionUtil.getPreviousSemanticVersion();
        }
      };

  public VersionCompatibilityMatrix(final VersionProvider versionProvider) {
    this.versionProvider = versionProvider;
  }

  public VersionCompatibilityMatrix(
      final VersionProvider versionProvider, final VersionCompatibilityConfig config) {
    this.versionProvider = versionProvider;
    this.config = config;
  }

  public static VersionCompatibilityMatrix useCached() {
    final var api = new GithubAPI();
    return new VersionCompatibilityMatrix(
        new CachedVersionProvider(
            new ReleaseVerifiedGithubVersionProvider(new GithubVersionProvider(api), api)));
  }

  public static VersionCompatibilityMatrix useUncached() {
    final var api = new GithubAPI();
    return new VersionCompatibilityMatrix(
        new ReleaseVerifiedGithubVersionProvider(new GithubVersionProvider(api), api));
  }

  /**
   * Automatically chooses the matrix to use depending on the environment where tests are run.
   *
   * <ul>
   *   <li>Locally: {@link #fromPreviousMinorToCurrent()} for fast feedback.
   *   <li>CI: {@link #fromFirstAndLastPatchToCurrent()} for extended coverage without taking too
   *       much time.
   *   <li>Periodic tests for current versions: {@link #fromPreviousPatchesToCurrent()} to ensure
   *       that the current version is compatible with all released patches.
   *   <li>Periodic tests for released versions: {@link #full()} for full coverage of all allowed
   *       upgrade paths.
   * </ul>
   */
  static Stream<Arguments> auto() {
    return auto(RollingUpdateTest.class);
  }

  /**
   * Like {@link #auto()}, but the cached-result filtering of the {@link #full()} matrix considers
   * the version matrix methods of the given test class, so a version pair is only skipped once
   * that class has passed it.
   */
  static Stream<Arguments> auto(final Class<?> testClass) {
    if (System.getenv("ZEEBE_CI_CHECK_VERSION_COMPATIBILITY") != null) {
      return useCached().full(testClass);
    } else if (System.getenv("ZEEBE_CI_CHECK_CURRENT_VERSION_COMPATIBILITY") != null) {
      return useCached().fromPreviousPatchesToCurrent();
    } else if (System.getenv("CI") != null) {
      return useCached().fromFirstAndLastPatchToCurrent();
    } else {
      return useUncached().fromPreviousMinorToCurrent();
    }
  }

  public Stream<Arguments> fromPreviousMinorToCurrent() {
    final var current = config.getCurrentVersion();
    final var previous =
        config
            .getPreviousMinorVersion()
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "Failed to parse previous version " + VersionUtil.getPreviousVersion()));

    if (!isCompatible(previous, current)) {
      LOG.info(
          "Skipping known incompatible upgrade path from {} to {} in local version matrix.",
          previous,
          current);
      return Stream.empty();
    }

    return Stream.of(Arguments.of(previous.toString(), "CURRENT"));
  }

  public Stream<Arguments> fromPreviousPatchesToCurrent() {
    final var current = config.getCurrentVersion();
    final var allPreviousVersions =
        discoverVersions()
            .map(VersionInfo::version)
            .filter(version -> version.compareTo(current) < 0)
            .toList();

    // Find the highest released minor strictly less than the current minor. This handles the case
    // where the dev version skips a minor (e.g. 8.10.0-SNAPSHOT while 8.8.x is the latest
    // released minor), so that the previous minor is resolved dynamically rather than always being
    // current.minor() - 1.
    final var previousMinor =
        allPreviousVersions.stream()
            .mapToInt(SemanticVersion::minor)
            .filter(minor -> minor < current.minor())
            .max()
            .orElse(-1); // -1 is a sentinel: no previous released minor found

    // Rolling updates are only supported between consecutive minor versions (N -> N+1). If the
    // highest released minor is more than 1 behind the current version (e.g. 8.8 when current is
    // 8.10, because 8.9 was never released), skip cross-minor tests entirely — they would test
    // an unsupported upgrade path and produce false failures.
    if (previousMinor >= 0 && current.minor() - previousMinor > 1) {
      LOG.info(
          "Skipping cross-minor snapshot tests: highest released minor 8.{} is more than 1 minor"
              + " behind current version {}. Only intra-minor upgrades will be tested.",
          previousMinor,
          current);
      return allPreviousVersions.stream()
          .filter(version -> version.minor() == current.minor())
          .filter(version -> isCompatible(version, current))
          .map(version -> Arguments.of(version.toString(), "CURRENT"));
    }

    // Build upgrade paths to CURRENT by:
    // 1. keeping all patch releases from the previous minor (e.g. 8.8.0, 8.8.1, 8.8.2 when
    //    previousMinor == 8), so each of those becomes a starting point for an upgrade to CURRENT.
    // 2. also keeping any already-released patches of the current minor (e.g. 8.10.0 when
    //    current is 8.10.1-SNAPSHOT), covering intra-minor patch upgrades.
    // Then filter to only version pairs that are actually compatible, and map each to an
    // Arguments(fromVersion, "CURRENT") entry for the parameterized test.
    return allPreviousVersions.stream()
        .filter(version -> version.minor() == previousMinor || version.minor() == current.minor())
        .filter(version -> isCompatible(version, current))
        .map(version -> Arguments.of(version.toString(), "CURRENT"));
  }

  public Stream<Arguments> fromFirstAndLastPatchToCurrent() {
    final var current = config.getCurrentVersion();

    final var minAndMaxPatch =
        discoverVersions()
            .map(VersionInfo::version)
            .filter(version -> version.compareTo(current) < 0)
            .filter(version -> current.minor() - version.minor() == 1)
            .filter(version -> isCompatible(version, current))
            .collect(StreamUtil.minMax(Comparator.comparing(SemanticVersion::patch)));

    // If there are no compatible versions, returns an empty stream skipping the test
    return Optional.ofNullable(minAndMaxPatch.min())
        .map(
            ignored ->
                Stream.of(
                    Arguments.of(minAndMaxPatch.min().toString(), "CURRENT"),
                    Arguments.of(minAndMaxPatch.max().toString(), "CURRENT")))
        .orElse(Stream.empty());
  }

  public Stream<Arguments> full() {
    return full(RollingUpdateTest.class);
  }

  public Stream<Arguments> full(final Class<?> testClass) {
    final var versionInfos =
        discoverVersions()
            .filter(info -> info.version().compareTo(MINIMUM_SUPPORTED_VERSION) >= 0)
            .sorted()
            .toList();
    final var combinations =
        versionInfos.stream()
            .filter(info -> info.version().minor() > 0)
            .flatMap(
                info1 ->
                    versionInfos.stream()
                        .filter(info2 -> info1.compareTo(info2) < 0)
                        .filter(info2 -> info2.version().minor() - info1.version().minor() <= 1)
                        .filter(
                            info2 -> {
                              if (info1.version().minor() <= 4
                                  && info2.version().minor() > info1.version().minor()) {
                                // When updating from 8.4 (or earlier) to the next minor, only test
                                // the latest patch.
                                // Only 8.5 and onwards allow updating to a not-latest patch.
                                return info2.isLatest();
                              } else {
                                return true;
                              }
                            })
                        .filter(info2 -> isCompatible(info1.version(), info2.version()))
                        .map(
                            info2 ->
                                Arguments.of(
                                    info1.version().toString(), info2.version().toString())))
            .toList();

    final var index =
        Optional.ofNullable(System.getenv("ZEEBE_CI_CHECK_VERSION_COMPATIBILITY_INDEX"))
            .map(Integer::parseInt)
            .orElse(0);
    final var total =
        Optional.ofNullable(System.getenv("ZEEBE_CI_CHECK_VERSION_COMPATIBILITY_TOTAL"))
            .map(Integer::parseInt)
            .orElse(1);
    return shardPending(
        combinations,
        reportPath(),
        versionMatrixTestMethods(testClass),
        index,
        total);
  }

  private static Path reportPath() {
    return Optional.ofNullable(System.getenv("ZEEBE_CI_CHECK_VERSION_COMPATIBILITY_REPORT"))
        .map(Path::of)
        .orElse(null);
  }

  @VisibleForTesting
  static Stream<Arguments> shardPending(
      final List<Arguments> combinations,
      final Path reportPath,
      final Set<String> expectedMethods,
      final int index,
      final int total) {
    final var cachedMethodsPerPair = readCachedMethodsPerPair(reportPath);
    final var shards =
        IntStream.range(0, total).mapToObj(ignored -> new ArrayList<Arguments>()).toList();
    final var shardWeights = new long[total];

    for (final var combination : combinations) {
      final var pair = combination.get()[0] + "->" + combination.get()[1];
      final var cachedMethods = cachedMethodsPerPair.getOrDefault(pair, Set.of());
      final var missingMethods =
          expectedMethods.stream().filter(method -> !cachedMethods.contains(method)).count();
      if (missingMethods == 0) {
        continue;
      }

      var lightestShard = 0;
      for (int shard = 1; shard < total; shard++) {
        if (shardWeights[shard] < shardWeights[lightestShard]) {
          lightestShard = shard;
        }
      }
      shards.get(lightestShard).add(combination);
      shardWeights[lightestShard] += missingMethods;
    }

    LOG.info(
        "Assigned {} pending version pairs with {} missing test invocations to shard {}/{}",
        shards.get(index).size(),
        shardWeights[index],
        index,
        total);
    return shards.get(index).stream();
  }

  private static Map<String, Set<String>> readCachedMethodsPerPair(final Path reportPath) {
    if (reportPath == null || !Files.exists(reportPath)) {
      return Map.of();
    }
    try {
      return Files.readAllLines(reportPath).stream()
          .filter(line -> line.contains(","))
          .collect(
              Collectors.groupingBy(
                  line -> line.substring(line.indexOf(',') + 1),
                  Collectors.mapping(
                      line -> line.substring(0, line.indexOf(',')), Collectors.toSet())));
    } catch (final IOException e) {
      LOG.warn("Failed to read cache file at {}, proceeding without cached results", reportPath, e);
      return Map.of();
    }
  }

  /**
   * Returns the names of the {@link ParameterizedTest} methods in the given test class that use
   * {@code @MethodSource("versionMatrix")}. A version pair is fully tested only once every one of
   * these methods is cached for it; cached entries of renamed or removed methods don't count.
   */
  @VisibleForTesting
  static Set<String> versionMatrixTestMethods(final Class<?> testClass) {
    return Arrays.stream(testClass.getDeclaredMethods())
        .filter(m -> m.isAnnotationPresent(ParameterizedTest.class))
        .filter(
            m -> {
              final var source = m.getAnnotation(MethodSource.class);
              return source != null && Arrays.asList(source.value()).contains("versionMatrix");
            })
        .map(Method::getName)
        .collect(Collectors.toSet());
  }

  /**
   * Discovers Zeebe versions that aren't pre-releases and are released. Sourced from the GitHub API
   * and can fail on network issues. Includes all versions since 8.0.
   *
   * <p>For the latest patch version of each minor version, verifies that the version has been
   * published as a GitHub release before including it. This ensures that only versions with
   * published artifacts are included in the compatibility matrix.
   *
   * @see <a
   *     href="https://docs.github.com/en/rest/git/refs?apiVersion=2022-11-28#list-matching-references--parameters">GitHub
   *     API</a>
   */
  public Stream<VersionInfo> discoverVersions() {
    return versionProvider.discoverVersions();
  }

  private static SemanticVersion parseVersion(final String version) {
    return SemanticVersion.parse(version)
        .orElseThrow(
            () -> new IllegalArgumentException("Invalid semantic version string: " + version));
  }

  @VisibleForTesting
  static boolean isCompatible(final SemanticVersion from, final SemanticVersion to) {
    // Compatible if no incompatible range matches
    return INCOMPATIBLE_UPGRADES.stream()
        .noneMatch(
            path -> {
              final var lowerBoundFrom = path.from();
              final var firstCompatibleTo = path.to();

              // Source side: same major/minor as lowerBoundFrom, and patch >= lowerBoundFrom.patch
              if (from.major() != lowerBoundFrom.major()
                  || from.minor() != lowerBoundFrom.minor()
                  || from.patch() < lowerBoundFrom.patch()) {
                return false;
              }

              // Target side: same major/minor as firstCompatibleTo, and patch <
              // firstCompatibleTo.patch
              if (to.major() != firstCompatibleTo.major()
                  || to.minor() != firstCompatibleTo.minor()
                  || to.patch() >= firstCompatibleTo.patch()) {
                return false;
              }

              // From >= lowerBoundFrom AND to < firstCompatibleTo => incompatible
              return true;
            });
  }

  static class CachedVersionProvider implements VersionProvider {
    private static final Path CACHE_FILE = getCacheFilePath();

    private final VersionProvider delegate;
    private final Path cacheFile;

    public CachedVersionProvider(final VersionProvider delegate) {
      this(delegate, CACHE_FILE);
    }

    public CachedVersionProvider(final VersionProvider delegate, final Path cacheFile) {
      this.delegate = delegate;
      this.cacheFile = cacheFile;
    }

    private static Path getCacheFilePath() {
      final var workspace = System.getenv("GITHUB_WORKSPACE");
      final var mavenMultiModule = System.getProperty("maven.multiModuleProjectDirectory");
      final var userDir = System.getProperty("user.dir");

      final var baseDir =
          Objects.requireNonNullElse(
              workspace, Objects.requireNonNullElse(mavenMultiModule, userDir));

      LOG.info("Cache base directory resolution:");
      LOG.info("  GITHUB_WORKSPACE = {}", workspace);
      LOG.info("  maven.multiModuleProjectDirectory = {}", mavenMultiModule);
      LOG.info("  user.dir = {}", userDir);

      return Paths.get(baseDir, ".cache/camunda", "camunda-versions.json");
    }

    @Override
    public Stream<VersionInfo> discoverVersions() {
      LOG.debug("Cache file location: {}", cacheFile.toAbsolutePath());

      // Try to load from cache first
      final var cachedVersions = loadFromCache();
      if (cachedVersions.isPresent()) {
        LOG.info("Loaded {} versions from cache file: {}", cachedVersions.get().size(), cacheFile);
        return cachedVersions.get().stream();
      }

      // Delegate to underlying provider and cache the results
      LOG.info("Cache file not found, fetching versions from delegate provider");
      final var versionInfos = delegate.discoverVersions().toList();
      saveToCache(versionInfos);
      return versionInfos.stream();
    }

    private Optional<List<VersionInfo>> loadFromCache() {
      try {
        if (!Files.exists(cacheFile)) {
          return Optional.empty();
        }

        final var json = Files.readString(cacheFile);
        final var mapper = new ObjectMapper();
        final var cachedInfos = mapper.readValue(json, CachedVersionInfo[].class);
        final var versionInfos =
            Stream.of(cachedInfos)
                .map(
                    cached ->
                        SemanticVersion.parse(cached.version())
                            .map(v -> new VersionInfo(v, cached.isReleased(), cached.isLatest()))
                            .orElse(null))
                .filter(Objects::nonNull)
                .toList();
        return Optional.of(versionInfos);
      } catch (final Exception e) {
        LOG.warn("Failed to load versions from cache file: {}", cacheFile, e);
        return Optional.empty();
      }
    }

    private void saveToCache(final List<VersionInfo> versionInfos) {
      try {
        Files.createDirectories(cacheFile.getParent());
        final var cachedInfos =
            versionInfos.stream()
                .map(
                    info ->
                        new CachedVersionInfo(
                            info.version().toString(), info.isReleased(), info.isLatest()))
                .toList();
        final var mapper = new ObjectMapper();
        final var json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(cachedInfos);
        Files.writeString(cacheFile, json);
        LOG.info("Saved {} versions to cache file: {}", versionInfos.size(), cacheFile);
      } catch (final Exception e) {
        LOG.warn("Failed to save versions to cache file: {}", cacheFile, e);
      }
    }

    // Helper record for JSON serialization (Jackson doesn't handle SemanticVersion directly)
    @JsonIgnoreProperties(ignoreUnknown = true)
    record CachedVersionInfo(String version, boolean isReleased, boolean isLatest) {}
  }

  static class ReleaseVerifiedGithubVersionProvider implements VersionProvider {

    private final VersionProvider delegate;
    private final GithubAPI api;

    public ReleaseVerifiedGithubVersionProvider(
        final VersionProvider delegate, final GithubAPI api) {
      this.delegate = delegate;
      this.api = api;
    }

    @Override
    public Stream<VersionInfo> discoverVersions() {
      // Verify every discovered tag has a corresponding GitHub release and exclude those that
      // don't; the previous patch, already present in the discovered tags, then becomes latest
      // via updateLatest() below.
      final var releasedVersions =
          delegate
              .discoverVersions()
              .map(
                  info -> {
                    final var isReleased = api.fetchRelease(info.version()).isPresent();
                    return new VersionInfo(info.version(), isReleased, info.isLatest());
                  })
              .peek(
                  info -> {
                    if (!info.isReleased()) {
                      LOG.warn(
                          "{} has no corresponding GitHub release. Excluding it from the compatibility matrix.",
                          info.version());
                    }
                  })
              .filter(VersionInfo::isReleased)
              .toList();

      // Re-mark latest based on released versions only
      return VersionInfo.updateLatest(releasedVersions).stream();
    }
  }

  static class GithubVersionProvider implements VersionProvider {

    private final GithubAPI api;

    public GithubVersionProvider(final GithubAPI api) {
      this.api = api;
    }

    @Override
    public Stream<VersionInfo> discoverVersions() {
      final var versions =
          api.fetchTags()
              .map(Ref::toSemanticVersion)
              .map(VersionInfo::of)
              .filter(Objects::nonNull) // Filter out null versions
              .filter(VersionInfo::isReleased)
              .toList();

      return VersionInfo.updateLatest(versions).stream();
    }
  }

  @Deprecated
  static class LegacyVersionProvider implements VersionProvider {

    @Override
    public Stream<VersionInfo> discoverVersions() {
      @JsonIgnoreProperties(ignoreUnknown = true)
      record Ref(String ref) {
        SemanticVersion toSemanticVersion() {
          return SemanticVersion.parse(ref.substring("refs/tags/".length())).orElse(null);
        }
      }
      final var endpoint =
          URI.create("https://api.github.com/repos/camunda/camunda/git/matching-refs/tags/8.");
      try (final var httpClient = HttpClient.newHttpClient()) {
        final var retry =
            Retry.of(
                "github-api",
                RetryConfig.custom()
                    .maxAttempts(10)
                    .intervalFunction(IntervalFunction.ofExponentialBackoff())
                    .build());
        final var response =
            retry.executeCallable(
                () ->
                    httpClient.send(
                        HttpRequest.newBuilder().GET().uri(endpoint).build(),
                        BodyHandlers.ofByteArray()));
        final var refs = new ObjectMapper().readValue(response.body(), Ref[].class);
        return Stream.of(refs)
            .map(Ref::toSemanticVersion)
            .filter(version -> version != null && version.preRelease() == null)
            .map(VersionInfo::of);
      } catch (final Exception e) {
        throw new RuntimeException(e);
      }
    }
  }

  record VersionInfo(SemanticVersion version, boolean isReleased, boolean isLatest)
      implements Comparable<VersionInfo> {

    private static Map<Integer, VersionInfo> findLatestPatchPerMinor(
        final List<VersionInfo> versions) {
      return versions.stream()
          .collect(
              Collectors.toMap(
                  VersionInfo::minor,
                  Function.identity(),
                  BinaryOperator.maxBy(Comparator.comparing(VersionInfo::patch))));
    }

    static List<VersionInfo> updateLatest(final List<VersionInfo> versions) {
      final var latestPerMinor = VersionInfo.findLatestPatchPerMinor(versions);

      return versions.stream()
          .map(
              info -> {
                final var isLatest =
                    info.version().equals(latestPerMinor.get(info.version().minor()).version());
                return isLatest ? info.asLatest() : info.asNotLatest();
              })
          .toList();
    }

    public int minor() {
      return version().minor();
    }

    public int patch() {
      return version().patch();
    }

    @Override
    public int compareTo(final VersionInfo other) {
      return version.compareTo(other.version);
    }

    public static VersionInfo of(final String s) {
      return VersionInfo.of(SemanticVersion.parse(s).orElse(null));
    }

    public static VersionInfo of(final SemanticVersion version) {
      if (Objects.isNull(version)) {
        return null;
      }

      return new VersionInfo(version, !version.isPreRelease(), false);
    }

    public VersionInfo asLatest() {
      return new VersionInfo(version(), isReleased(), true);
    }

    private VersionInfo asNotLatest() {
      return new VersionInfo(version(), isReleased(), false);
    }
  }

  static class GithubAPI {

    private final String baseUrl;
    private final Retry retry;

    GithubAPI() {
      this(
          "https://api.github.com",
          Retry.of(
              "github-api",
              RetryConfig.custom()
                  .maxAttempts(10)
                  .intervalFunction(IntervalFunction.ofExponentialBackoff())
                  .build()));
    }

    @VisibleForTesting
    GithubAPI(final String baseUrl, final Retry retry) {
      this.baseUrl = baseUrl;
      this.retry = retry;
    }

    /**
     * Sends the request, retrying on I/O errors and on transient responses (5xx, 429, and 403 rate
     * limits). {@link HttpClient#send} does not throw on an error status, so the retry would
     * otherwise never fire for them.
     */
    private HttpResponse<byte[]> send(final HttpClient httpClient, final URI endpoint)
        throws Exception {
      return retry.executeCallable(
          () -> {
            final var response =
                httpClient.send(
                    createAuthenticatedRequest(endpoint).build(), BodyHandlers.ofByteArray());
            final var statusCode = response.statusCode();
            if (isTransient(response)) {
              final var body = new String(Objects.requireNonNullElse(response.body(), new byte[0]));
              throw new IOException(
                  String.format(
                      "Transient GitHub API failure. Status: %d, Endpoint: %s, Response: %s",
                      statusCode, endpoint, body.isEmpty() ? "<empty>" : body));
            }
            return response;
          });
    }

    /**
     * GitHub reports a primary or secondary rate limit as either 429 or 403; only a 403 carrying
     * {@code retry-after} or {@code x-ratelimit-remaining: 0} is a rate limit, any other 403 is a
     * permanent failure.
     */
    private static boolean isTransient(final HttpResponse<?> response) {
      final var statusCode = response.statusCode();
      if (statusCode >= 500 || statusCode == 429) {
        return true;
      }
      final var headers = response.headers();
      return statusCode == 403
          && (headers.firstValue("retry-after").isPresent()
              || headers.firstValue("x-ratelimit-remaining").filter("0"::equals).isPresent());
    }

    private HttpRequest.Builder createAuthenticatedRequest(final URI endpoint) {
      final var builder = HttpRequest.newBuilder().GET().uri(endpoint);
      final var token = System.getenv("GH_TOKEN");
      if (token != null && !token.isEmpty()) {
        builder.header("Authorization", "Bearer " + token);
      }
      return builder;
    }

    public Optional<Release> fetchRelease(final SemanticVersion tagName) {
      final var endpoint =
          URI.create(baseUrl + "/repos/camunda/camunda/releases/tags/" + tagName.toString());
      try (final var httpClient = HttpClient.newHttpClient()) {
        final var response = send(httpClient, endpoint);

        final var statusCode = response.statusCode();
        if (statusCode == 404) {
          return Optional.empty();
        }

        if (statusCode < 200 || statusCode >= 300) {
          final var body = new String(Objects.requireNonNullElse(response.body(), new byte[0]));
          throw new IOException(
              String.format(
                  "Failed to fetch release from GitHub API. Status: %d, Endpoint: %s, Response: %s",
                  statusCode, endpoint, body.isEmpty() ? "<empty>" : body));
        }

        return Optional.ofNullable(new ObjectMapper().readValue(response.body(), Release.class));
      } catch (final Exception e) {
        throw new RuntimeException(e);
      }
    }

    public Stream<Ref> fetchTags() {
      final var endpoint = URI.create(baseUrl + "/repos/camunda/camunda/git/matching-refs/tags/8.");
      try (final var httpClient = HttpClient.newHttpClient()) {
        final var response = send(httpClient, endpoint);

        final var statusCode = response.statusCode();
        if (statusCode < 200 || statusCode >= 300) {
          final var body = new String(Objects.requireNonNullElse(response.body(), new byte[0]));
          throw new IOException(
              String.format(
                  "Failed to fetch tags from GitHub API. Status: %d, Endpoint: %s, Response: %s",
                  statusCode, endpoint, body.isEmpty() ? "<empty>" : body));
        }

        final var refs = new ObjectMapper().readValue(response.body(), Ref[].class);
        return Stream.of(refs);
      } catch (final Exception e) {
        throw new RuntimeException(e);
      }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Ref(String ref) {
      SemanticVersion toSemanticVersion() {
        return SemanticVersion.parse(ref.substring("refs/tags/".length())).orElse(null);
      }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Release(String tag_name) {
      SemanticVersion toSemanticVersion() {
        return SemanticVersion.parse(tag_name).orElse(null);
      }
    }
  }

  private record UpgradePath(SemanticVersion from, SemanticVersion to) {}

  interface VersionProvider {
    Stream<VersionInfo> discoverVersions();
  }

  interface VersionCompatibilityConfig {
    SemanticVersion getCurrentVersion();

    Optional<SemanticVersion> getPreviousMinorVersion();
  }
}
