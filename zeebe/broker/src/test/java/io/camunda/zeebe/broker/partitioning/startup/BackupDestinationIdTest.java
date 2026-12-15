/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.partitioning.startup;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.backup.azure.SasTokenConfig;
import io.camunda.zeebe.backup.azure.SasTokenType;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg.BackupStoreType;
import io.camunda.zeebe.broker.system.configuration.backup.GcsBackupStoreConfig.GcsBackupStoreAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class BackupDestinationIdTest {
  private final BackupCfg cfg = new BackupCfg();

  @ParameterizedTest
  @CsvSource({
    "aws.endpointUrlS3, https://store-a, https://store-b",
    "aws.region, us-east-1, us-west-2"
  })
  @ResourceLock(Resources.SYSTEM_PROPERTIES)
  void shouldDistinguishExternalS3Overrides(
      final String property, final String first, final String second) {
    // given
    cfg.setStore(BackupStoreType.S3);
    final var s3 = cfg.getS3();
    s3.setBucketName("bucket");
    if (!"aws.region".equals(property)) {
      s3.setRegion("us-east-1");
    }
    final var previous = System.setProperty(property, first);
    try {
      s3.validateAndResolve(null, null);
      final var original = BackupDestinationId.from(cfg);

      // when the broker starts again with a different SDK override
      System.setProperty(property, second);
      s3.validateAndResolve(null, null);

      // then
      assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
    } finally {
      if (previous == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, previous);
      }
    }
  }

  @ParameterizedTest
  @CsvSource({"prefix, /prefix/", ", /"})
  void shouldMatchEquivalentPrefixes(final String prefix, final String equivalent) {
    // given
    cfg.setStore(BackupStoreType.S3);
    cfg.getS3().setBasePath(prefix);
    final var s3 = BackupDestinationId.from(cfg);
    cfg.setStore(BackupStoreType.GCS);
    cfg.getGcs().setBasePath(prefix);
    final var gcs = BackupDestinationId.from(cfg);

    // when / then
    cfg.getGcs().setBasePath(equivalent);
    assertThat(BackupDestinationId.from(cfg)).isEqualTo(gcs);
    cfg.setStore(BackupStoreType.S3);
    cfg.getS3().setBasePath(equivalent);
    assertThat(BackupDestinationId.from(cfg)).isEqualTo(s3);
  }

  @Test
  void shouldDistinguishS3LocationsButIgnoreCredentialAndEncryptionKeyRotation() {
    // given
    cfg.setStore(BackupStoreType.S3);
    final var s3 = cfg.getS3();
    s3.setBucketName("bucket-a");
    s3.setEndpoint("https://user:old@store-a:9000?token=old");
    s3.setRegion("region-a");
    s3.setBasePath("prefix-a");
    s3.setAccessKey("old-access");
    s3.setSecretKey("old-secret");
    s3.setSsecKey("old-ssec");
    final var original = BackupDestinationId.from(cfg);

    // when
    s3.setAccessKey("new-access");
    s3.setSecretKey("new-secret");
    s3.setSsecKey("new-ssec");
    s3.setEndpoint("https://store-a:9000");

    // then
    assertThat(BackupDestinationId.from(cfg)).isEqualTo(original);
    s3.setBucketName("bucket-b");
    assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
    s3.setBucketName("bucket-a");
    s3.setEndpoint("https://store-b:9000");
    assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
    s3.setEndpoint("https://store-a:9000");
    s3.setRegion("region-b");
    assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
    s3.setRegion("region-a");
    s3.setBasePath("prefix-b");
    assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
  }

  @Test
  void shouldDistinguishGcsLocationsAndStoreTypesButIgnoreAuth() {
    // given
    cfg.setStore(BackupStoreType.GCS);
    final var gcs = cfg.getGcs();
    gcs.setBucketName("bucket-a");
    gcs.setHost("//user:old@localhost:8080");
    gcs.setBasePath("prefix-a");
    final var original = BackupDestinationId.from(cfg);

    // when / then
    gcs.setAuth(GcsBackupStoreAuth.NONE);
    gcs.setHost("//localhost:8080");
    assertThat(BackupDestinationId.from(cfg)).isEqualTo(original);
    gcs.setHost("//localhost:8081");
    assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
    gcs.setHost("//localhost:8080");
    gcs.setBucketName("bucket-b");
    assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
    gcs.setBucketName("bucket-a");
    gcs.setBasePath("prefix-b");
    assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
    cfg.setStore(BackupStoreType.S3);
    cfg.getS3().setBucketName("bucket-a");
    cfg.getS3().setEndpoint("//localhost:8080");
    cfg.getS3().setBasePath("prefix-a");
    assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
  }

  @Test
  void shouldMatchAzureConnectionStringAndSas() {
    // given
    cfg.setStore(BackupStoreType.AZURE);
    final var azure = cfg.getAzure();
    azure.setBasePath("container");
    azure.setConnectionString(
        "DefaultEndpointsProtocol=https;AccountName=accounta;AccountKey=YWJjZA==;EndpointSuffix=core.windows.net");
    final var original = BackupDestinationId.from(cfg);

    // when
    azure.setConnectionString(null);
    azure.setEndpoint("https://accounta.blob.core.windows.net/");
    azure.setSasToken(new SasTokenConfig("sig=token", SasTokenType.ACCOUNT));

    // then
    assertThat(BackupDestinationId.from(cfg)).isEqualTo(original);
  }

  @Test
  void shouldDistinguishAzureLocationsButIgnoreAccountKeysAndSasTokens() {
    // given
    cfg.setStore(BackupStoreType.AZURE);
    final var azure = cfg.getAzure();
    azure.setBasePath("container-a");
    azure.setAccountName("accounta");
    azure.setEndpoint("https://accounta.blob.core.windows.net");
    azure.setAccountKey("old-key");
    final var original = BackupDestinationId.from(cfg);

    // when / then
    azure.setAccountKey("new-key");
    assertThat(BackupDestinationId.from(cfg)).isEqualTo(original);
    azure.setAccountKey(null);
    azure.setSasToken(new SasTokenConfig("old-sas", SasTokenType.ACCOUNT));
    assertThat(BackupDestinationId.from(cfg)).isEqualTo(original);
    // With SAS the client uses the configured endpoint, even alongside a connection string.
    azure.setConnectionString("AccountName=ignored;BlobEndpoint=https://ignored");
    azure.setSasToken(new SasTokenConfig("new-sas", SasTokenType.ACCOUNT));
    assertThat(BackupDestinationId.from(cfg)).isEqualTo(original);
    azure.setEndpoint("https://accountb.blob.core.windows.net");
    assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
    azure.setEndpoint("https://accounta.blob.core.windows.net");
    azure.setAccountName(null);
    assertThat(BackupDestinationId.from(cfg)).isEqualTo(original);
    azure.setBasePath("container-b");
    assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
  }

  @ParameterizedTest
  @CsvSource({
    "AccountName=accounta;AccountKey=YWJjZA==, EndpointSuffix=core.example",
    "AccountName=accounta;AccountKey=YWJjZA==, DefaultEndpointsProtocol=http",
    "UseDevelopmentStorage=true, DevelopmentStorageProxyUri=http://localhost:9000"
  })
  void shouldDistinguishAzureEndpointSettings(final String connection, final String setting) {
    // given
    cfg.setStore(BackupStoreType.AZURE);
    cfg.getAzure().setConnectionString(connection);
    final var original = BackupDestinationId.from(cfg);

    // when
    cfg.getAzure().setConnectionString(connection + ";" + setting);

    // then
    assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
  }

  @ParameterizedTest
  @CsvSource({
    "AccountKey=YWJjZA==, AccountKey=ZWZnaA==",
    "SharedAccessSignature=sig=old, SharedAccessSignature=sig=new"
  })
  void shouldOnlyUseLocatorsFromAzureConnectionStrings(
      final String credential, final String rotated) {
    // given
    cfg.setStore(BackupStoreType.AZURE);
    final var azure = cfg.getAzure();
    azure.setBasePath("container-a");
    azure.setConnectionString(
        "AccountName=accounta;"
            + credential
            + ";BlobEndpoint=https://accounta.blob.core.windows.net?sig=old");
    final var original = BackupDestinationId.from(cfg);

    // when / then
    azure.setConnectionString(
        "BlobEndpoint=https://accounta.blob.core.windows.net?sig=new;AccountName=accounta;"
            + rotated);
    assertThat(BackupDestinationId.from(cfg)).isEqualTo(original);

    azure.setConnectionString(
        "AccountName=accounta;AccountKey=YWJjZA==;BlobEndpoint=https://accountb.blob.core.windows.net");
    assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
    azure.setConnectionString(
        "AccountName=accounta;AccountKey=YWJjZA==;BlobEndpoint=https://accounta.blob.core.windows.net");
    azure.setBasePath("container-b");
    assertThat(BackupDestinationId.from(cfg)).isNotEqualTo(original);
  }
}
