/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import io.camunda.configuration.Secrets.AwsSecretsManagerStore;
import io.camunda.configuration.Secrets.AzureKeyVaultStore;
import io.camunda.configuration.Secrets.EnvStore;
import io.camunda.configuration.Secrets.FileStore;
import io.camunda.configuration.Secrets.GcpSecretManagerStore;
import io.camunda.configuration.Secrets.HashiCorpVaultStore;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The secret ids a store can read: every id that starts with its prefix, or only its container
 * secret if it has one.
 *
 * @param backend the backend the store reads, such as an AWS region; {@code null} if left to the
 *     environment, which may match any other
 * @param prefix the prefix of every secret id the store reads
 * @param container the one secret the store reads, if it reads secrets out of a container
 * @param alias one more secret the store can read, when its prefix is the start of a full ARN
 * @param directory the directory a file store reads, which a bind mount can also reach at a path
 *     its real form doesn't show; {@code null} for every other store type
 */
record StoreScope(
    @Nullable String backend,
    String prefix,
    @Nullable String container,
    @Nullable String alias,
    @Nullable Path directory) {

  private static final int HTTPS_PORT = 443;
  private static final int HTTP_PORT = 80;
  private static final int MAX_DIRECTORIES_WALKED = 1_000;
  private static final Pattern PROJECT_NUMBER = Pattern.compile("[0-9]+");
  private static final Pattern SECRET_ARN =
      Pattern.compile("arn:[^:]+:secretsmanager:[^:]*:[^:]*:secret:(.*)");
  private static final Pattern ARN_SUFFIX = Pattern.compile("-[0-9A-Za-z]{6}$");
  private static final Pattern PARTIAL_ARN_SUFFIX = Pattern.compile("(.*)-[0-9A-Za-z]{0,5}");

  StoreScope(
      final @Nullable String backend, final String prefix, final @Nullable String container) {
    this(backend, prefix, container, null, null);
  }

  StoreScope(
      final @Nullable String backend,
      final String prefix,
      final @Nullable String container,
      final @Nullable String alias) {
    this(backend, prefix, container, alias, null);
  }

  static StoreScope of(final FileStore store) {
    final var directory = realPath(Path.of(store.getPath()));
    final var prefix = directory.toString();
    return new StoreScope(
        null,
        prefix.endsWith(File.separator) ? prefix : prefix + File.separator,
        null,
        null,
        directory);
  }

  static StoreScope of(final EnvStore store) {
    return new StoreScope(null, store.getPrefix().toUpperCase(Locale.ROOT), null);
  }

  /**
   * A blank region is left to the environment. An ARN is compared as the secret name it ends with,
   * and a full ARN's random suffix can complete a prefix that ends partway into one.
   */
  static StoreScope of(final AwsSecretsManagerStore store) {
    final var region = store.getRegion();
    final var pathPrefix = store.getPathPrefix();
    final var container = store.getContainerSecretId();
    final var prefix = pathPrefix == null || pathPrefix.isBlank() ? "" : pathPrefix;
    final var backend = region == null || region.isBlank() ? null : region;
    if (container != null) {
      return new StoreScope(backend, "", containerName(prefix + container));
    }
    final var name = secretName(prefix);
    final var partialSuffix = PARTIAL_ARN_SUFFIX.matcher(name);
    final var alias =
        SECRET_ARN.matcher(prefix).matches() && partialSuffix.matches()
            ? partialSuffix.group(1)
            : null;
    return new StoreScope(backend, name, null, alias);
  }

  static StoreScope of(final GcpSecretManagerStore store) {
    return new StoreScope(
        project(store.getProjectId()),
        Objects.requireNonNullElse(store.getPathPrefix(), ""),
        store.getContainerSecretId());
  }

  /** Key Vault secret names are case-insensitive, so they are compared in lower case. */
  static StoreScope of(final AzureKeyVaultStore store) {
    final var vaultUrl = store.getVaultUrl();
    final var container = store.getContainerSecretId();
    return new StoreScope(
        vaultUrl == null ? null : vault(vaultUrl),
        Objects.requireNonNullElse(store.getPathPrefix(), "").toLowerCase(Locale.ROOT),
        container == null ? null : container.toLowerCase(Locale.ROOT));
  }

  /**
   * The backend is the server; the prefix is the path Vault is asked for, so that two stores that
   * spell one path differently are compared: namespace, mount, {@code data/} for KV version 2, then
   * the path prefix. Vault reads a namespace as part of the request path and routes a path to the
   * longest mount it starts with, so namespace {@code team} with mount {@code kv} reads what mount
   * {@code team/kv} reads, a version 1 store with mount {@code kv} and prefix {@code a/} reads what
   * one with mount {@code kv/a} reads, and one with prefix {@code data/} reads a version 2 store's
   * entries. Listing a version 2 store asks for {@code metadata/}, which holds no secret value.
   * Paths are case-sensitive, so they are compared as written.
   *
   * <p>Limits, as a check without network calls can't see them: a hostname and its IP address, and
   * another name, port, proxy route or replica serving the same data, count as different locations.
   */
  static StoreScope of(final HashiCorpVaultStore store) {
    final var address = store.getAddress();
    final var namespace = store.getNamespace();
    final var mount = namespace == null ? store.getMount() : namespace + "/" + store.getMount();
    final var engine = store.getKvVersion() == 2 ? "data/" : "";
    return new StoreScope(
        address == null ? null : server(address),
        mount + "/" + engine + Objects.requireNonNullElse(store.getPathPrefix(), ""),
        store.getContainerPath());
  }

  /** Whether the two stores, of the same type, can read a secret in common. */
  boolean overlaps(final StoreScope other) {
    if (backend != null && other.backend != null && !backend.equals(other.backend)) {
      return false;
    }
    if (reaches(other.alias) || other.reaches(alias)) {
      return true;
    }
    if (container != null && other.container != null) {
      return (prefix + container).equals(other.prefix + other.container);
    }
    if (container != null) {
      return (prefix + container).startsWith(other.prefix);
    }
    if (other.container != null) {
      return (other.prefix + other.container).startsWith(prefix);
    }
    return prefix.startsWith(other.prefix)
        || other.prefix.startsWith(prefix)
        || sameFileWithin(directory, other.directory);
  }

  private boolean reaches(final @Nullable String name) {
    if (name == null) {
      return false;
    }
    return container == null ? name.startsWith(prefix) : (prefix + container).equals(name);
  }

  /**
   * Whether one of two directories is the other, or inside it, by file identity rather than by
   * path: a bind mount makes the same directory reachable at several paths, so two disjoint real
   * paths can still be one directory. A directory that doesn't exist yet has no identity, so its
   * stores are told apart by their paths alone.
   */
  private static boolean sameFileWithin(
      final @Nullable Path directory, final @Nullable Path other) {
    return directory != null
        && other != null
        && (containsFile(directory, other) || containsFile(other, directory));
  }

  /**
   * Whether {@code within} is the directory, or lies inside it, following symlinks. Looking up from
   * {@code within} finds a directory that is reached through its own path; looking down from the
   * directory also finds one that is mounted elsewhere, which has no ancestor in common with it.
   */
  private static boolean containsFile(final Path directory, final Path within) {
    for (@Nullable Path path = within; path != null; path = path.getParent()) {
      if (isSameFile(path, directory)) {
        return true;
      }
    }
    return holds(directory, within);
  }

  /**
   * Whether {@code within} is one of the directories below {@code directory}. At most {@link
   * #MAX_DIRECTORIES_WALKED} directories are looked at, so that a store pointed at a large tree
   * doesn't hold up startup; a tree larger than that is rejected rather than taken to be apart, as
   * it could hide a mount of the other directory beyond the ones looked at.
   */
  private static boolean holds(final Path directory, final Path within) {
    final var finder = new DirectoryFinder(within);
    try {
      Files.walkFileTree(directory, finder);
    } catch (final IOException | UncheckedIOException unreadable) {
      return finder.found;
    }
    if (finder.exhausted) {
      throw new IllegalStateException(
          "Can't tell whether the secrets directory %s holds the one at %s, as there are more than %d directories below it; point the store at a directory with fewer below it"
              .formatted(directory, within, MAX_DIRECTORIES_WALKED));
    }
    return finder.found;
  }

  private static boolean isSameFile(final Path one, final Path other) {
    try {
      return Files.isSameFile(one, other);
    } catch (final IOException missing) {
      return false;
    }
  }

  /**
   * The directory a file store reads, with symlinks resolved. Only the part that exists can be
   * resolved, and a {@code ..} is only collapsed after the symlinks before it.
   */
  private static Path realPath(final Path directory) {
    final var absolute = directory.toAbsolutePath();
    @Nullable Path existing = absolute;
    while (existing != null && !Files.exists(existing)) {
      existing = existing.getParent();
    }
    if (existing == null) {
      return absolute.normalize();
    }
    try {
      return existing.toRealPath().resolve(existing.relativize(absolute)).normalize();
    } catch (final IOException unreadable) {
      return absolute.normalize();
    }
  }

  private static String secretName(final String secretId) {
    final var arn = SECRET_ARN.matcher(secretId);
    return arn.matches() ? arn.group(1) : secretId;
  }

  /** The secret name in a container secret id, without the random suffix a full ARN ends in. */
  private static String containerName(final String secretId) {
    final var arn = SECRET_ARN.matcher(secretId);
    return arn.matches() ? ARN_SUFFIX.matcher(arn.group(1)).replaceFirst("") : secretId;
  }

  /**
   * The project a GCP store reads, or {@code null} for a project number, which can't be matched to
   * a project id.
   */
  private static @Nullable String project(final @Nullable String projectId) {
    return projectId == null || PROJECT_NUMBER.matcher(projectId).matches() ? null : projectId;
  }

  /**
   * The vault's host and port, so that URLs differing only in case or an explicit default port
   * match. A URL that doesn't parse is kept as written, and building its store rejects it.
   */
  private static String vault(final String vaultUrl) {
    final URI uri;
    try {
      uri = new URI(vaultUrl);
    } catch (final URISyntaxException invalid) {
      return vaultUrl;
    }
    if (uri.getHost() == null) {
      return vaultUrl;
    }
    return uri.getHost().toLowerCase(Locale.ROOT)
        + ":"
        + (uri.getPort() == -1 ? HTTPS_PORT : uri.getPort());
  }

  /**
   * The server's host, port and path, so that addresses differing only in the scheme, the case of
   * the host, a trailing dot on it, the spelling of an IPv6 address, an explicit default port or a
   * trailing slash match. The scheme is left out, as only the port tells two listeners apart. The
   * path is kept, as a reverse proxy can route paths of one host to different Vaults. An address
   * that doesn't parse is kept as written, and building its store rejects it.
   */
  private static String server(final String address) {
    final URI uri;
    try {
      uri = new URI(address);
    } catch (final URISyntaxException invalid) {
      return address;
    }
    if (uri.getHost() == null || uri.getScheme() == null) {
      return address;
    }
    final var scheme = uri.getScheme().toLowerCase(Locale.ROOT);
    final int port =
        uri.getPort() != -1 ? uri.getPort() : "http".equals(scheme) ? HTTP_PORT : HTTPS_PORT;
    final var path = Objects.requireNonNullElse(uri.getRawPath(), "").replaceAll("/+$", "");
    return host(uri.getHost()) + ":" + port + path;
  }

  private static String host(final String host) {
    if (host.startsWith("[")) {
      try {
        // an IPv6 literal is parsed without a lookup
        return "[" + InetAddress.getByName(host).getHostAddress() + "]";
      } catch (final UnknownHostException invalid) {
        return host;
      }
    }
    final var lower = host.toLowerCase(Locale.ROOT);
    return lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
  }

  /** Walks the directories below a directory, without following symlinks, looking for one. */
  private static final class DirectoryFinder extends SimpleFileVisitor<Path> {
    private final Path target;
    private int remaining = MAX_DIRECTORIES_WALKED;
    private boolean found;
    private boolean exhausted;

    private DirectoryFinder(final Path target) {
      this.target = target;
    }

    @Override
    public FileVisitResult preVisitDirectory(
        final Path directory, final BasicFileAttributes attrs) {
      if (isSameFile(directory, target)) {
        found = true;
        return FileVisitResult.TERMINATE;
      }
      if (remaining == 0) {
        exhausted = true;
        return FileVisitResult.TERMINATE;
      }
      remaining--;
      return FileVisitResult.CONTINUE;
    }

    @Override
    public FileVisitResult visitFileFailed(final Path file, final IOException unreadable) {
      return FileVisitResult.CONTINUE;
    }
  }
}
