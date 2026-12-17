/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.process.test.impl.runtime;

import static io.camunda.process.test.impl.runtime.util.PropertiesUtil.getPropertyOrDefault;

import io.camunda.process.test.api.CamundaClientBuilderFactory;
import io.camunda.process.test.api.CamundaProcessTestRuntimeMode;
import io.camunda.process.test.api.DataDeletionMode;
import io.camunda.process.test.impl.runtime.properties.AssertionProperties;
import io.camunda.process.test.impl.runtime.properties.CamundaContainerRuntimeProperties;
import io.camunda.process.test.impl.runtime.properties.CamundaProcessTestClientProperties;
import io.camunda.process.test.impl.runtime.properties.ConnectorsContainerRuntimeProperties;
import io.camunda.process.test.impl.runtime.properties.CoverageReportProperties;
import io.camunda.process.test.impl.runtime.properties.JudgeProperties;
import io.camunda.process.test.impl.runtime.properties.RemoteRuntimeProperties;
import io.camunda.process.test.impl.runtime.properties.SemanticSimilarityProperties;
import io.camunda.process.test.impl.runtime.util.VersionedPropertiesUtil;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ContainerRuntimePropertiesUtil {

  public static final Logger LOGGER = LoggerFactory.getLogger(ContainerRuntimePropertiesUtil.class);

  public static final String RUNTIME_VERSION_PROPERTIES_FILE =
      "camunda-container-runtime-version.properties";
  public static final String USER_RUNTIME_PROPERTIES_FILE = "camunda-container-runtime.properties";

  public static final String PROPERTY_NAME_RUNTIME_MODE = "runtimeMode";
  public static final String PROPERTY_NAME_ELASTICSEARCH_VERSION = "elasticsearch.version";
  public static final String PROPERTY_NAME_MULTI_TENANCY_ENABLED = "multiTenancyEnabled";
  public static final String PROPERTY_NAME_CLOCK_RESET_ENABLED = "clockResetEnabled";
  public static final String PROPERTY_NAME_DATA_DELETION_MODE = "dataDeletionMode";
  public static final String PROPERTY_NAME_QUERY_PAGE_LIMIT = "queryPageLimit";

  private static final String BASE_DIR = "/";

  private final CamundaContainerRuntimeProperties camundaContainerRuntimeProperties;
  private final ConnectorsContainerRuntimeProperties connectorsContainerRuntimeProperties;
  private final RemoteRuntimeProperties remoteRuntimeProperties;
  private final CoverageReportProperties coverageReportProperties;
  private final JudgeProperties judgeProperties;
  private final SemanticSimilarityProperties semanticSimilarityProperties;
  private final CamundaProcessTestClientProperties camundaProcessTestClientProperties;
  private final AssertionProperties assertionProperties;

  private final CamundaProcessTestRuntimeMode runtimeMode;
  private final boolean multiTenancyEnabled;
  private final boolean clockResetEnabled;
  private final DataDeletionMode dataDeletionMode;
  private final int queryPageLimit;

  private final String elasticsearchVersion;

  public ContainerRuntimePropertiesUtil(final Properties properties) {

    final VersionedPropertiesUtil versionedPropsReader = new VersionedPropertiesUtil();

    elasticsearchVersion =
        getPropertyOrDefault(
            properties,
            PROPERTY_NAME_ELASTICSEARCH_VERSION,
            CamundaProcessTestRuntimeDefaults.DEFAULT_ELASTICSEARCH_VERSION);

    camundaContainerRuntimeProperties =
        new CamundaContainerRuntimeProperties(properties, versionedPropsReader);
    connectorsContainerRuntimeProperties =
        new ConnectorsContainerRuntimeProperties(properties, versionedPropsReader);
    remoteRuntimeProperties = new RemoteRuntimeProperties(properties);
    coverageReportProperties = new CoverageReportProperties(properties);
    judgeProperties = new JudgeProperties(properties);
    semanticSimilarityProperties = new SemanticSimilarityProperties(properties);
    camundaProcessTestClientProperties = new CamundaProcessTestClientProperties(properties);
    assertionProperties = new AssertionProperties(properties);

    runtimeMode =
        getPropertyOrDefault(
            properties,
            PROPERTY_NAME_RUNTIME_MODE,
            v -> parseRuntimeModeOrDefault(v, CamundaProcessTestRuntimeMode.MANAGED),
            CamundaProcessTestRuntimeMode.MANAGED);

    multiTenancyEnabled =
        getPropertyOrDefault(properties, PROPERTY_NAME_MULTI_TENANCY_ENABLED, "false")
            .trim()
            .equalsIgnoreCase("true");

    clockResetEnabled =
        getPropertyOrDefault(properties, PROPERTY_NAME_CLOCK_RESET_ENABLED, "true")
            .trim()
            .equalsIgnoreCase("true");

    dataDeletionMode =
        getPropertyOrDefault(
            properties,
            PROPERTY_NAME_DATA_DELETION_MODE,
            value -> parseDataDeletionModeOrDefault(value, DataDeletionMode.CLUSTER_PURGE),
            DataDeletionMode.CLUSTER_PURGE);

    queryPageLimit =
        getPropertyOrDefault(
            properties,
            PROPERTY_NAME_QUERY_PAGE_LIMIT,
            Integer::parseInt,
            CamundaProcessTestRuntimeDefaults.DEFAULT_QUERY_PAGE_LIMIT);
  }

  public static ContainerRuntimePropertiesUtil readProperties() {
    return new ContainerRuntimePropertiesUtil(readPropertiesFileWithUserOverrides(BASE_DIR));
  }

  static ContainerRuntimePropertiesUtil readProperties(final String directoryOverride) {
    return new ContainerRuntimePropertiesUtil(
        readPropertiesFileWithUserOverrides(directoryOverride));
  }

  private static Properties readPropertiesFileWithUserOverrides(final String dir) {
    try (final InputStream versionPropertiesFileStream =
            ContainerRuntimePropertiesUtil.class.getResourceAsStream(
                dir + RUNTIME_VERSION_PROPERTIES_FILE);
        final InputStream userOverridePropertiesFileStream =
            readFileOrNull(dir + USER_RUNTIME_PROPERTIES_FILE)) {

      final Properties properties = new Properties();
      properties.load(versionPropertiesFileStream);

      if (userOverridePropertiesFileStream != null) {
        properties.load(userOverridePropertiesFileStream);
      }

      return properties;

    } catch (final IOException e) {
      LOGGER.warn("Can't read required properties file: {}", RUNTIME_VERSION_PROPERTIES_FILE, e);
    }
    return new Properties();
  }

  private static InputStream readFileOrNull(final String fileName) {
    try {
      return ContainerRuntimePropertiesUtil.class.getResourceAsStream(fileName);
    } catch (final Throwable t) {
      LOGGER.warn("Can't read properties file: {}. Skipping.", fileName, t);
      return null;
    }
  }

  private static CamundaProcessTestRuntimeMode parseRuntimeModeOrDefault(
      final String value, final CamundaProcessTestRuntimeMode defaultValue) {

    try {
      return CamundaProcessTestRuntimeMode.valueOf(value.trim().toUpperCase());
    } catch (final IllegalArgumentException e) {
      return defaultValue;
    }
  }

  private static DataDeletionMode parseDataDeletionModeOrDefault(
      final String value, final DataDeletionMode defaultValue) {
    try {
      return DataDeletionMode.valueOf(value.trim().toUpperCase());
    } catch (final IllegalArgumentException e) {
      return defaultValue;
    }
  }

  public String getElasticsearchVersion() {
    return elasticsearchVersion;
  }

  public String getCamundaDockerImageName() {
    return camundaContainerRuntimeProperties.getCamundaDockerImageName();
  }

  public String getCamundaDockerImageVersion() {
    return camundaContainerRuntimeProperties.getCamundaDockerImageVersion();
  }

  public Map<String, String> getCamundaEnvVars() {
    return camundaContainerRuntimeProperties.getCamundaEnvVars();
  }

  public List<Integer> getCamundaExposedPorts() {
    return camundaContainerRuntimeProperties.getCamundaExposedPorts();
  }

  public String getCamundaLoggerName() {
    return camundaContainerRuntimeProperties.getCamundaLoggerName();
  }

  public String getConnectorsLoggerName() {
    return camundaContainerRuntimeProperties.getConnectorsLoggerName();
  }

  public String getConnectorsDockerImageName() {
    return connectorsContainerRuntimeProperties.getConnectorsDockerImageName();
  }

  public String getConnectorsDockerImageVersion() {
    return connectorsContainerRuntimeProperties.getConnectorsDockerImageVersion();
  }

  public boolean isConnectorsEnabled() {
    return connectorsContainerRuntimeProperties.isConnectorsEnabled();
  }

  public Map<String, String> getConnectorsEnvVars() {
    return connectorsContainerRuntimeProperties.getConnectorsEnvVars();
  }

  public boolean isManagedScriptsEnabled() {
    return connectorsContainerRuntimeProperties.isManagedScriptsEnabled();
  }

  public String getManagedScriptsPythonVersion() {
    return connectorsContainerRuntimeProperties.getManagedScriptsPythonVersion();
  }

  public String getManagedScriptsNodeVersion() {
    return connectorsContainerRuntimeProperties.getManagedScriptsNodeVersion();
  }

  public Map<String, String> getConnectorsSecrets() {
    return connectorsContainerRuntimeProperties.getConnectorsSecrets();
  }

  public List<Integer> getConnectorsExposedPorts() {
    return connectorsContainerRuntimeProperties.getConnectorsExposedPorts();
  }

  public Map<String, String> getClusterSecrets() {
    return camundaContainerRuntimeProperties.getClusterSecrets();
  }

  public URI getRemoteCamundaMonitoringApiAddress() {
    return remoteRuntimeProperties.getCamundaMonitoringApiAddress();
  }

  public URI getRemoteConnectorsRestApiAddress() {
    return remoteRuntimeProperties.getConnectorsRestApiAddress();
  }

  public Duration getRemoteRuntimeConnectionTimeout() {
    return remoteRuntimeProperties.getRuntimeConnectionTimeout();
  }

  public String getRemotePhysicalTenantId() {
    return remoteRuntimeProperties.getPhysicalTenantId();
  }

  public CamundaProcessTestRuntimeMode getRuntimeMode() {
    return runtimeMode;
  }

  /**
   * Returns a {@link CamundaClientBuilderFactory} that applies all standard {@link
   * io.camunda.client.ClientProperties} from the loaded properties file (e.g. {@code
   * camunda-container-runtime.properties}), with backwards-compatible overrides for remote client
   * addresses from {@code remote.client.grpcAddress} and {@code remote.client.restAddress}.
   */
  public CamundaClientBuilderFactory getCamundaClientBuilderFactory() {
    return camundaProcessTestClientProperties.createCamundaClientBuilderFactory();
  }

  public RemoteRuntimeProperties getRemoteRuntimeProperties() {
    return remoteRuntimeProperties;
  }

  public boolean isMultiTenancyEnabled() {
    return multiTenancyEnabled;
  }

  public boolean isClockResetEnabled() {
    return clockResetEnabled;
  }

  public DataDeletionMode getDataDeletionMode() {
    return dataDeletionMode;
  }

  public int getQueryPageLimit() {
    return queryPageLimit;
  }

  public CoverageReportProperties getCoverageReportProperties() {
    return coverageReportProperties;
  }

  public JudgeProperties getJudgeProperties() {
    return judgeProperties;
  }

  public AssertionProperties getAssertionProperties() {
    return assertionProperties;
  }

  public SemanticSimilarityProperties getSemanticSimilarityProperties() {
    return semanticSimilarityProperties;
  }
}
