/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.s3;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.s3.S3BackupConfig.Builder;
import io.camunda.zeebe.backup.s3.util.S3TestBackupProvider;
import io.camunda.zeebe.test.testcontainers.S3MockTestContainer;
import io.camunda.zeebe.util.VersionUtil;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.List;
import org.apache.commons.lang3.RandomStringUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;

@Testcontainers
public class S3MockLegacyMd5IT implements S3BackupStoreTests {
  private static final Logger LOG = LoggerFactory.getLogger(S3MockLegacyMd5IT.class);
  private static final String BUCKET_NAME = RandomStringUtils.randomAlphabetic(10).toLowerCase();

  @Container private static final S3MockTestContainer S3 = new S3MockTestContainer();

  private final S3RequestRecorder observer = new S3RequestRecorder();
  private S3AsyncClient client;
  private S3BackupStore store;
  private S3BackupConfig config;

  @BeforeAll
  static void setupBucket() {
    final var config =
        new Builder()
            .withBucketName(BUCKET_NAME)
            .withEndpoint(S3.externalEndpoint())
            .withRegion(S3.region())
            .withCredentials(S3.accessKey(), S3.secretKey())
            .forcePathStyleAccess(true)
            .build();
    try (final var client = S3BackupStore.buildClient(config)) {
      client.createBucket(CreateBucketRequest.builder().bucket(config.bucketName()).build()).join();
    }
  }

  @BeforeEach
  void setup(final TestInfo testInfo) {
    final String basePath = RandomStringUtils.randomAlphabetic(10).toLowerCase();
    config =
        new Builder()
            .withBucketName(BUCKET_NAME)
            .withBasePath(basePath)
            .withEndpoint(S3.externalEndpoint())
            .withRegion(S3.region())
            .withCredentials(S3.accessKey(), S3.secretKey())
            .forcePathStyleAccess(true)
            .withSupportLegacyMd5(true)
            .build();
    client = S3BackupStore.buildClient(config, List.of(observer));
    store = new S3BackupStore(config, client);

    LOG.info("{} is running with base path {}", testInfo.getDisplayName(), basePath);
  }

  @AfterEach
  void tearDown() {
    store.closeAsync().join();
  }

  @Test
  void shouldSendContentMd5HeaderOnDeleteObjects() throws IOException {
    // given
    final var backup =
        S3TestBackupProvider.simpleBackupWithId(
            new BackupIdentifierImpl(1, 2, 3), VersionUtil.getVersion());
    store.save(backup).join();
    store.markDeleted(backup.id()).join();

    // when
    store.delete(backup.id()).join();

    // then - uploads no longer send Content-MD5, even with LegacyMd5Plugin enabled
    assertThat(observer.requests)
        .filteredOn(sent -> sent.operation().equals("DeleteObjects"))
        .isNotEmpty()
        .allSatisfy(sent -> assertThat(sent.http().firstMatchingHeader("Content-MD5")).isPresent());
  }

  @Override
  public S3AsyncClient getClient() {
    return client;
  }

  @Override
  public S3BackupConfig getConfig() {
    return config;
  }

  @Override
  public S3BackupStore getStore() {
    return store;
  }

  @Override
  public Class<? extends Exception> getFileNotFoundExceptionClass() {
    return NoSuchFileException.class;
  }
}
