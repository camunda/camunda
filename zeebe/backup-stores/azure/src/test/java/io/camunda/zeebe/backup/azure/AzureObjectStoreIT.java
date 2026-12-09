/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.azure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.azure.storage.blob.BlobServiceClientBuilder;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.specialized.BlobLeaseClientBuilder;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.testkit.ObjectStoreContractTest;
import io.camunda.zeebe.test.testcontainers.AzuriteContainer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
final class AzureObjectStoreIT implements ObjectStoreContractTest {

  @Container private static final AzuriteContainer AZURITE = new AzuriteContainer();

  private String containerName;
  private AzureBackupStore store;

  @BeforeEach
  void setUp() {
    containerName = UUID.randomUUID().toString();
    final var config =
        new AzureBackupConfig.Builder()
            .withConnectionString(AZURITE.externalConnectionString())
            .withContainerName(containerName)
            .build();
    store = new AzureBackupStore(config);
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
  @Disabled("Azurite lists blobs in UTF-16 code unit order, whereas Azure uses UTF-8 byte order")
  public void shouldListInUtf8ByteOrder() {}

  @Test
  void shouldHandleMissingContainerGracefullyOnReadListAndDelete(@TempDir final Path tempDir) {
    // when / then
    assertThat(store().get("a/b")).isEmpty();
    assertThat(store().openStream("a/b")).isEmpty();
    assertThat(store().getRange("a/b", 0, 10)).isEmpty();
    assertThat(store().openRange("a/b", 0, 10)).isEmpty();
    assertThat(store().head("a/b")).isEmpty();
    assertThat(store().getToFile("a/b", tempDir.resolve("out.bin"))).isFalse();
    assertThat(store().list("a/", null, 10)).isEmpty();
    store().delete("a/b");
    store().deletePrefix("a/");
  }

  @Test
  void shouldRoundTripChunkedUploadAboveSingleUploadThreshold(@TempDir final Path tempDir)
      throws IOException {
    // given - 9 MiB exceeds AzureObjectStore's 8 MiB single-upload threshold (4 MiB blocks)
    final var payload = new byte[9 * 1024 * 1024 + 123];
    new Random(99L).nextBytes(payload);
    final var source = tempDir.resolve("large.bin");
    Files.write(source, payload);
    final var target = tempDir.resolve("downloaded.bin");
    final int offset = 8 * 1024 * 1024 + 50;
    final var expectedSlice = new byte[256];
    System.arraycopy(payload, offset, expectedSlice, 0, 256);

    // when
    store().putFile("rollups/l1.seg", source);
    final boolean downloaded = store().getToFile("rollups/l1.seg", target);

    // then
    assertThat(downloaded).isTrue();
    assertThat(Files.readAllBytes(target)).isEqualTo(payload);
    try (final var slice = store().openRange("rollups/l1.seg", offset, 256).orElseThrow()) {
      assertThat(slice.readAllBytes()).isEqualTo(expectedSlice);
    }
  }

  @Test
  void shouldFailDeletePrefixWhenBlobIsLeased() {
    // given
    store().put("leased/a", new byte[] {1});
    store().put("leased/b", new byte[] {2});
    final var blobClient =
        new BlobServiceClientBuilder()
            .connectionString(AZURITE.externalConnectionString())
            .buildClient()
            .getBlobContainerClient(containerName)
            .getBlobClient(AzureBackupStore.STREAMING_DIRECTORY_NAME + "/leased/a");
    new BlobLeaseClientBuilder().blobClient(blobClient).buildClient().acquireLease(60);

    // when / then
    assertThatThrownBy(() -> store().deletePrefix("leased/"))
        .isInstanceOf(BlobStorageException.class);
  }
}
