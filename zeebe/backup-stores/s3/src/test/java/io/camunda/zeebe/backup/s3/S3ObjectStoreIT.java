/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.s3;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.s3.S3BackupConfig.Builder;
import io.camunda.zeebe.backup.testkit.ObjectStoreContractTest;
import io.camunda.zeebe.test.testcontainers.S3MockTestContainer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.apache.commons.lang3.RandomStringUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.core.async.AsyncResponseTransformer;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

@Testcontainers
final class S3ObjectStoreIT {

  @Container private static final S3MockTestContainer S3 = new S3MockTestContainer();

  private static final String S3MOCK_UTF16_ORDER =
      "S3Mock lists keys in UTF-16 code unit order, whereas S3 lists them in UTF-8 byte order";

  private static S3BackupConfig configFor(final String bucket, final String basePath) {
    final var builder =
        new Builder()
            .withBucketName(bucket)
            .withEndpoint(S3.externalEndpoint())
            .withRegion(S3.region())
            .withCredentials(S3.accessKey(), S3.secretKey())
            .forcePathStyleAccess(true);
    if (basePath != null) {
      builder.withBasePath(basePath);
    }
    return builder.build();
  }

  private static void createBucket(final String bucket) {
    final var config = configFor(bucket, null);
    try (final var client = S3BackupStore.buildClient(config)) {
      client.createBucket(CreateBucketRequest.builder().bucket(bucket).build()).join();
    }
  }

  @Test
  void shouldBypassLegacyS3CompressionEvenWhenConfigured(@TempDir final Path tempDir)
      throws IOException {
    // given - > 8 MiB exceeds FileSetManager's compression threshold
    final var bucket = RandomStringUtils.randomAlphabetic(10).toLowerCase();
    final var basePath = "compressed-tenant";
    createBucket(bucket);
    final var config =
        new Builder()
            .withBucketName(bucket)
            .withBasePath(basePath)
            .withCompressionAlgorithm("zstd")
            .withEndpoint(S3.externalEndpoint())
            .withRegion(S3.region())
            .withCredentials(S3.accessKey(), S3.secretKey())
            .forcePathStyleAccess(true)
            .build();
    final var client = S3BackupStore.buildClient(config);
    final var store = new S3BackupStore(config, client);
    try {
      final var payload = new byte[9 * 1024 * 1024];
      for (int i = 0; i < payload.length; i++) {
        payload[i] = (byte) (i % 251);
      }
      final var file = tempDir.resolve("raw.bin");
      Files.write(file, payload);

      // when
      store.objectStore().putFile("raw/object.bin", file);
      final var rawInS3 =
          client
              .getObject(
                  req ->
                      req.bucket(bucket)
                          .key(
                              basePath
                                  + "/"
                                  + S3BackupStore.STREAMING_DIRECTORY_NAME
                                  + "/raw/object.bin"),
                  AsyncResponseTransformer.toBytes())
              .orTimeout(60, TimeUnit.SECONDS)
              .join()
              .asByteArray();
      final int offset = 8 * 1024 * 1024 + 17;
      final var range = store.objectStore().getRange("raw/object.bin", offset, 128).orElseThrow();

      // then - stored uncompressed and ranged read sees exact raw offsets
      assertThat(rawInS3).isEqualTo(payload);
      final var expected = new byte[128];
      System.arraycopy(payload, offset, expected, 0, 128);
      assertThat(range).isEqualTo(expected);
    } finally {
      store.closeAsync().join();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldRoundTripMultipartUploadAgainstS3(
      final boolean rateLimited, @TempDir final Path tempDir) throws IOException {
    // given - 5 MiB threshold and parts on a ~5.5 MiB file
    final var bucket = RandomStringUtils.randomAlphabetic(10).toLowerCase();
    createBucket(bucket);
    final var config = configFor(bucket, "mp-tenant");
    final var client = S3BackupStore.buildClient(config);
    try {
      final long fiveMiB = 5L * 1024 * 1024;
      final var objectStore =
          new S3ObjectStore(
              client,
              bucket,
              "mp-tenant/",
              ReplicationAwaiter.NONE,
              new Semaphore(2),
              rateLimited ? BackupReadRateLimiter.of(1L << 40) : BackupReadRateLimiter.unlimited(),
              Optional.of(Duration.ofMinutes(1)),
              fiveMiB,
              fiveMiB,
              2);
      final var payload = new byte[(int) (fiveMiB + 512 * 1024 + 73)];
      new Random(42L).nextBytes(payload);
      final var source = tempDir.resolve("multipart.bin");
      Files.write(source, payload);
      final var downloaded = tempDir.resolve("downloaded.bin");

      // when
      objectStore.putFile("rollups/l1.seg", source);
      final boolean found = objectStore.getToFile("rollups/l1.seg", downloaded);

      // then
      assertThat(found).isTrue();
      assertThat(Files.readAllBytes(downloaded)).isEqualTo(payload);
      objectStore.close();
    } finally {
      client.close();
    }
  }

  @Nested
  final class WithBasePath implements ObjectStoreContractTest {

    private static final String BUCKET_NAME = RandomStringUtils.randomAlphabetic(10).toLowerCase();
    private S3BackupStore store;

    @BeforeAll
    static void setupBucket() {
      createBucket(BUCKET_NAME);
    }

    @BeforeEach
    void setUp() {
      final var basePath = RandomStringUtils.randomAlphabetic(10).toLowerCase();
      store = new S3BackupStore(configFor(BUCKET_NAME, basePath));
    }

    @AfterEach
    void tearDown() {
      store.closeAsync().join();
    }

    @Override
    public ObjectStore store() {
      return store.objectStore();
    }

    @Override
    @Test
    @Disabled(S3MOCK_UTF16_ORDER)
    public void shouldListInUtf8ByteOrder() {}
  }

  @Nested
  final class WithoutBasePath implements ObjectStoreContractTest {

    private S3BackupStore store;

    @BeforeEach
    void setUp() {
      final var bucketName = RandomStringUtils.randomAlphabetic(10).toLowerCase();
      createBucket(bucketName);
      store = new S3BackupStore(configFor(bucketName, null));
    }

    @AfterEach
    void tearDown() {
      store.closeAsync().join();
    }

    @Override
    public ObjectStore store() {
      return store.objectStore();
    }

    @Override
    @Test
    @Disabled(S3MOCK_UTF16_ORDER)
    public void shouldListInUtf8ByteOrder() {}
  }
}
