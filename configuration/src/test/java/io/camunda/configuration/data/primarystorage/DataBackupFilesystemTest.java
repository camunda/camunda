/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.data.primarystorage;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.beanoverrides.BrokerBasedPropertiesOverride;
import io.camunda.configuration.beans.BrokerBasedProperties;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

@SpringJUnitConfig({
  UnifiedConfiguration.class,
  BrokerBasedPropertiesOverride.class,
  UnifiedConfigurationHelper.class
})
@ActiveProfiles("broker")
public class DataBackupFilesystemTest {
  @Nested
  @TestPropertySource(
      properties = {
        "camunda.data.backup.filesystem.base-path=basePathNew",
      })
  class WithOnlyUnifiedConfigSet {
    final BrokerBasedProperties brokerCfg;

    WithOnlyUnifiedConfigSet(@Autowired final BrokerBasedProperties brokerCfg) {
      this.brokerCfg = brokerCfg;
    }

    @Test
    void shouldSetBasePath() {
      assertThat(brokerCfg.getData().getBackup().getFilesystem().getBasePath())
          .isEqualTo("basePathNew");
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        "zeebe.broker.data.backup.filesystem.basePath=basePathLegacy",
      })
  class WithOnlyLegacySet {
    final BrokerBasedProperties brokerCfg;

    WithOnlyLegacySet(@Autowired final BrokerBasedProperties brokerCfg) {
      this.brokerCfg = brokerCfg;
    }

    @Test
    void shouldSetBasePath() {
      assertThat(brokerCfg.getData().getBackup().getFilesystem().getBasePath())
          .isEqualTo("basePathLegacy");
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        // new
        "camunda.data.backup.filesystem.base-path=basePathNew",
        // legacy
        "zeebe.broker.data.backup.filesystem.basePath=basePathLegacy",
      })
  class WithNewAndLegacySet {
    final BrokerBasedProperties brokerCfg;

    WithNewAndLegacySet(@Autowired final BrokerBasedProperties brokerCfg) {
      this.brokerCfg = brokerCfg;
    }

    @Test
    void shouldSetBasePathFromNew() {
      assertThat(brokerCfg.getData().getBackup().getFilesystem().getBasePath())
          .isEqualTo("basePathNew");
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        "camunda.data.primary-storage.backup.filesystem.base-path=basePathPrimaryStorage",
        "camunda.data.primary-storage.backup.filesystem.max-concurrent-transfers=3",
      })
  class WithOnlyPrimaryStorageConfigSet {
    final BrokerBasedProperties brokerCfg;

    WithOnlyPrimaryStorageConfigSet(@Autowired final BrokerBasedProperties brokerCfg) {
      this.brokerCfg = brokerCfg;
    }

    @Test
    void shouldSetBasePath() {
      assertThat(brokerCfg.getData().getBackup().getFilesystem().getBasePath())
          .isEqualTo("basePathPrimaryStorage");
      assertThat(brokerCfg.getData().getBackup().getFilesystem().getMaxConcurrentTransfers())
          .isEqualTo(3);
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        // primary-storage
        "camunda.data.primary-storage.backup.filesystem.base-path=basePathPrimaryStorage",
        // backup (unified)
        "camunda.data.backup.filesystem.base-path=basePathNew",
      })
  class WithPrimaryStorageAndBackupSet {
    final BrokerBasedProperties brokerCfg;

    WithPrimaryStorageAndBackupSet(@Autowired final BrokerBasedProperties brokerCfg) {
      this.brokerCfg = brokerCfg;
    }

    @Test
    void shouldSetBasePathFromPrimaryStorage() {
      assertThat(brokerCfg.getData().getBackup().getFilesystem().getBasePath())
          .isEqualTo("basePathPrimaryStorage");
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        // primary-storage
        "camunda.data.primary-storage.backup.filesystem.base-path=basePathPrimaryStorage",
        // legacy
        "zeebe.broker.data.backup.filesystem.basePath=basePathLegacy",
      })
  class WithPrimaryStorageAndLegacySet {
    final BrokerBasedProperties brokerCfg;

    WithPrimaryStorageAndLegacySet(@Autowired final BrokerBasedProperties brokerCfg) {
      this.brokerCfg = brokerCfg;
    }

    @Test
    void shouldSetBasePathFromPrimaryStorage() {
      assertThat(brokerCfg.getData().getBackup().getFilesystem().getBasePath())
          .isEqualTo("basePathPrimaryStorage");
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        // primary-storage
        "camunda.data.primary-storage.backup.filesystem.base-path=basePathPrimaryStorage",
        // backup (unified)
        "camunda.data.backup.filesystem.base-path=basePathNew",
        // legacy
        "zeebe.broker.data.backup.filesystem.basePath=basePathLegacy",
      })
  class WithAllThreeConfigsSet {
    final BrokerBasedProperties brokerCfg;

    WithAllThreeConfigsSet(@Autowired final BrokerBasedProperties brokerCfg) {
      this.brokerCfg = brokerCfg;
    }

    @Test
    void shouldSetBasePathFromPrimaryStorage() {
      assertThat(brokerCfg.getData().getBackup().getFilesystem().getBasePath())
          .isEqualTo("basePathPrimaryStorage");
    }
  }
}
