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
import io.camunda.zeebe.backup.s3.S3RequestRecorder.SentRequest;
import io.camunda.zeebe.backup.testkit.ObjectStoreContractTest;
import io.camunda.zeebe.test.testcontainers.S3MockTestContainer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.Executors;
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

  private static Builder configFor(final String bucket) {
    return new Builder()
        .withBucketName(bucket)
        .withEndpoint(S3.externalEndpoint())
        .withRegion(S3.region())
        .withCredentials(S3.accessKey(), S3.secretKey())
        .forcePathStyleAccess(true);
  }

  private static void createBucket(final String bucket) {
    final var config = configFor(bucket).build();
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
        configFor(bucket).withBasePath(basePath).withCompressionAlgorithm("zstd").build();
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

  @Test
  void shouldSendSseCHeadersThroughoutMultipartRoundTrip(@TempDir final Path tempDir)
      throws Exception {
    // given - S3Mock can accept requests without SSE-C, so inspect the outgoing HTTP headers
    final var bucket = "ssec-multipart";
    createBucket(bucket);
    final var random = new Random(42L);
    final var rawKey = new byte[32];
    random.nextBytes(rawKey);
    final var key = Base64.getEncoder().encodeToString(rawKey);
    final var keyMd5 =
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(rawKey));
    final var config = configFor(bucket).withSsecKey(key).build();
    final var observer = new S3RequestRecorder();
    final var payload =
        new byte[Math.toIntExact(S3ObjectUploader.DEFAULT_MULTIPART_THRESHOLD_BYTES) + 1];
    random.nextBytes(payload);
    final var source = Files.write(tempDir.resolve("multipart.bin"), payload);
    final var downloaded = tempDir.resolve("downloaded.bin");
    final int offset = Math.toIntExact(S3ObjectUploader.DEFAULT_MULTIPART_PART_SIZE_BYTES) - 32;
    final var store =
        new S3BackupStore(config, S3BackupStore.buildClient(config, List.of(observer)));
    try {
      // when
      final var objects = store.objectStore();
      objects.putFile("rollups/l1.seg", source);
      final var head = objects.head("rollups/l1.seg").orElseThrow();
      final var range = objects.getRange("rollups/l1.seg", offset, 64).orElseThrow();
      final var found = objects.getToFile("rollups/l1.seg", downloaded);

      // then
      assertThat(head.size()).isEqualTo(payload.length);
      assertThat(range).isEqualTo(Arrays.copyOfRange(payload, offset, offset + 64));
      assertThat(found).isTrue();
      assertThat(downloaded).hasSameBinaryContentAs(source);
      assertThat(observer.requests)
          .allSatisfy(sent -> assertSseCHeaders(sent, key, keyMd5))
          .extracting(SentRequest::operation)
          .containsSubsequence(
              "CreateMultipartUpload",
              "UploadPart",
              "UploadPart",
              "CompleteMultipartUpload",
              "HeadObject");
      assertThat(observer.requests)
          .filteredOn(sent -> sent.operation().equals("GetObject"))
          .extracting(sent -> sent.http().firstMatchingHeader("Range"))
          .contains(Optional.of("bytes=%d-%d".formatted(offset, offset + 63)), Optional.empty());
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
    final var config = configFor(bucket).withBasePath("mp-tenant").build();
    try (final var client = S3BackupStore.buildClient(config);
        final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final long fiveMiB = 5L * 1024 * 1024;
      final var objectStore =
          new S3ObjectStore(
              client,
              bucket,
              "mp-tenant/",
              ReplicationAwaiter.NONE,
              executor,
              rateLimited ? BackupReadRateLimiter.of(1L << 40) : BackupReadRateLimiter.unlimited(),
              Optional.of(Duration.ofMinutes(1)),
              fiveMiB,
              fiveMiB);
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
    }
  }

  private static void assertSseCHeaders(
      final SentRequest sent, final String key, final String keyMd5) {
    final var prefix = "x-amz-server-side-encryption-customer-";
    final var http = sent.http();
    assertThat(http.firstMatchingHeader(prefix + "algorithm"))
        .as(sent.operation())
        .contains("AES256");
    assertThat(http.firstMatchingHeader(prefix + "key")).as(sent.operation()).contains(key);
    assertThat(http.firstMatchingHeader(prefix + "key-md5")).as(sent.operation()).contains(keyMd5);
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
      store = new S3BackupStore(configFor(BUCKET_NAME).withBasePath(basePath).build());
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
      store = new S3BackupStore(configFor(bucketName).build());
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
