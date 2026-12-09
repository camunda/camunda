/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.gcs;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.cloud.storage.BucketInfo;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.gcs.util.GcsContainer;
import io.camunda.zeebe.backup.testkit.ObjectStoreContractTest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.apache.commons.lang3.RandomStringUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
final class GcsObjectStoreIT {

  @Container private static final GcsContainer GCS = new GcsContainer();

  private static void createBucket(final String bucketName) {
    final var config =
        new GcsBackupConfig.Builder()
            .withBucketName(bucketName)
            .withHost(GCS.externalEndpoint())
            .withoutAuthentication()
            .build();
    try (final var client = GcsBackupStore.buildClient(config)) {
      client.create(BucketInfo.of(bucketName));
    } catch (final Exception e) {
      throw new RuntimeException(e);
    }
  }

  @Nested
  final class WithBasePath implements ObjectStoreContractTest {

    private static final String BUCKET_NAME = RandomStringUtils.randomAlphabetic(10).toLowerCase();
    private GcsBackupStore store;

    @BeforeAll
    static void setupBucket() {
      createBucket(BUCKET_NAME);
    }

    @BeforeEach
    void setUp() {
      store =
          new GcsBackupStore(
              new GcsBackupConfig.Builder()
                  .withBucketName(BUCKET_NAME)
                  .withBasePath(RandomStringUtils.randomAlphabetic(10).toLowerCase())
                  .withHost(GCS.externalEndpoint())
                  .withoutAuthentication()
                  .build());
    }

    @AfterEach
    void tearDown() {
      store.closeAsync().join();
    }

    @Override
    public ObjectStore store() {
      return store.objectStore();
    }
  }

  @Nested
  final class WithoutBasePath implements ObjectStoreContractTest {

    private GcsBackupStore store;

    @BeforeEach
    void setUp() {
      final var bucketName = RandomStringUtils.randomAlphabetic(10).toLowerCase();
      createBucket(bucketName);
      store =
          new GcsBackupStore(
              new GcsBackupConfig.Builder()
                  .withBucketName(bucketName)
                  .withHost(GCS.externalEndpoint())
                  .withoutAuthentication()
                  .build());
    }

    @AfterEach
    void tearDown() {
      store.closeAsync().join();
    }

    @Override
    public ObjectStore store() {
      return store.objectStore();
    }
  }

  @Nested
  final class WithResumableUpload {

    private static final int BUFFER_SIZE = 256 * 1024;

    private GcsBackupStore store;

    @BeforeEach
    void setUp() {
      final var bucketName = RandomStringUtils.randomAlphabetic(10).toLowerCase();
      createBucket(bucketName);
      store =
          new GcsBackupStore(
              new GcsBackupConfig.Builder()
                  .withBucketName(bucketName)
                  .withBufferSize(BUFFER_SIZE)
                  .withHost(GCS.externalEndpoint())
                  .withoutAuthentication()
                  .build());
    }

    @AfterEach
    void tearDown() {
      store.closeAsync().join();
    }

    @Test
    void shouldUploadFileLargerThanBufferSizeInChunks(@TempDir final Path tempDir)
        throws IOException {
      // given
      final var payload = new byte[3 * BUFFER_SIZE + 123];
      new Random(42).nextBytes(payload);
      final var file = Files.write(tempDir.resolve("large.bin"), payload);

      // when
      store.objectStore().putFile("large/object.bin", file);

      // then
      assertThat(store.objectStore().get("large/object.bin")).hasValue(payload);
    }
  }
}
