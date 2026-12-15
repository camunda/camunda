/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning.startup;

import com.azure.storage.blob.BlobServiceClientBuilder;
import com.google.common.hash.Hashing;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupStorePaths;
import io.camunda.zeebe.broker.system.configuration.backup.AzureBackupStoreConfig;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Fingerprints only destination locators, never credentials or transfer settings. */
@NullMarked
final class BackupDestinationId {

  private BackupDestinationId() {}

  static String from(final BackupCfg cfg) {
    return switch (cfg.getStore()) {
      case S3 -> {
        final var s3 = cfg.getS3();
        yield fingerprint(
            "S3",
            s3.getBucketName(),
            endpoint(s3.effectiveEndpoint()),
            s3.effectiveRegion(),
            BackupStorePaths.sanitizeBasePath(s3.getBasePath()).orElse(""));
      }
      case GCS -> {
        final var gcs = cfg.getGcs();
        yield fingerprint(
            "GCS",
            gcs.getBucketName(),
            endpoint(gcs.getHost()),
            BackupStorePaths.sanitizeBasePath(gcs.getBasePath()).orElse(""));
      }
      case AZURE -> azure(cfg.getAzure());
      case FILESYSTEM -> {
        final var root = Path.of(cfg.getFilesystem().getBasePath()).toAbsolutePath().normalize();
        try {
          // The store creates missing directories lazily; resolve links in the existing path.
          yield fingerprint(
              "FILESYSTEM",
              root.resolve(BackupStore.STREAMING_DIRECTORY_NAME).toFile().getCanonicalPath());
        } catch (final IOException e) {
          throw new UncheckedIOException("Cannot resolve backup directory", e);
        }
      }
      case NONE -> "NONE";
    };
  }

  private static String azure(final AzureBackupStoreConfig azure) {
    // Match AzureBackupStore.buildClient: SAS takes precedence over a connection string.
    final var builder = new BlobServiceClientBuilder();
    if (azure.getSasToken() == null && azure.getConnectionString() != null) {
      builder.connectionString(azure.getConnectionString());
    } else {
      builder.endpoint(azure.getEndpoint());
    }
    return fingerprint(
        "AZURE", azure.getBasePath(), endpoint(builder.buildClient().getAccountUrl()));
  }

  // Drop query strings (including SAS), fragments and user info before hashing.
  private static @Nullable String endpoint(final @Nullable String endpoint) {
    if (endpoint == null) {
      return null;
    }
    final var address = endpoint.split("[?#]", 2)[0];
    final int scheme = address.indexOf("://");
    final int authority = address.startsWith("//") ? 2 : (scheme < 0 ? 0 : scheme + 3);
    final int path = address.indexOf('/', authority);
    final int at = address.lastIndexOf('@', path < 0 ? address.length() : path);
    return at < 0 ? address : address.substring(0, authority) + address.substring(at + 1);
  }

  private static String fingerprint(final @Nullable String... parts) {
    final var hash = Hashing.sha256().newHasher();
    // Frame fields so delimiters in bucket names or paths cannot alias another destination.
    for (final var part : parts) {
      if (part == null) {
        hash.putInt(-1);
      } else {
        hash.putInt(part.length()).putString(part, StandardCharsets.UTF_8);
      }
    }
    return hash.hash().toString();
  }
}
