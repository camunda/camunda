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
package io.camunda.client.impl;

import static io.camunda.client.ClientProperties.APPLY_ENVIRONMENT_VARIABLES_OVERRIDES;
import static io.camunda.client.ClientProperties.CA_CERTIFICATE_PATH;
import static io.camunda.client.ClientProperties.CONNECT_TIMEOUT;
import static io.camunda.client.ClientProperties.DEFAULT_JOB_WORKER_NAME;
import static io.camunda.client.ClientProperties.DEFAULT_MESSAGE_TIME_TO_LIVE;
import static io.camunda.client.ClientProperties.DEFAULT_TENANT_ID;
import static io.camunda.client.ClientProperties.GRPC_ADDRESS;
import static io.camunda.client.ClientProperties.JOB_WORKER_EXECUTION_THREADS;
import static io.camunda.client.ClientProperties.JOB_WORKER_MAX_JOBS_ACTIVE;
import static io.camunda.client.ClientProperties.KEEP_ALIVE;
import static io.camunda.client.ClientProperties.MAX_MESSAGE_SIZE;
import static io.camunda.client.ClientProperties.MAX_METADATA_SIZE;
import static io.camunda.client.ClientProperties.MTLS_CA;
import static io.camunda.client.ClientProperties.MTLS_CA_PATH;
import static io.camunda.client.ClientProperties.MTLS_CERT;
import static io.camunda.client.ClientProperties.MTLS_CERT_PATH;
import static io.camunda.client.ClientProperties.MTLS_KEY;
import static io.camunda.client.ClientProperties.MTLS_KEYSTORE_KEY_PASSWORD;
import static io.camunda.client.ClientProperties.MTLS_KEYSTORE_PASSWORD;
import static io.camunda.client.ClientProperties.MTLS_KEYSTORE_PATH;
import static io.camunda.client.ClientProperties.MTLS_KEY_PASSPHRASE;
import static io.camunda.client.ClientProperties.MTLS_KEY_PATH;
import static io.camunda.client.ClientProperties.MTLS_TRUSTSTORE_PASSWORD;
import static io.camunda.client.ClientProperties.MTLS_TRUSTSTORE_PATH;
import static io.camunda.client.ClientProperties.OVERRIDE_AUTHORITY;
import static io.camunda.client.ClientProperties.PHYSICAL_TENANT_ID;
import static io.camunda.client.ClientProperties.PREFER_REST_OVER_GRPC;
import static io.camunda.client.ClientProperties.PREFIX_PHYSICAL_TENANT_PATH;
import static io.camunda.client.ClientProperties.REST_ADDRESS;
import static io.camunda.client.ClientProperties.STREAM_ENABLED;
import static io.camunda.client.ClientProperties.USE_CLIENT_SIDE_LOAD_BALANCING;
import static io.camunda.client.ClientProperties.USE_DEFAULT_RETRY_POLICY;
import static io.camunda.client.impl.BuilderUtils.applyEnvironmentValueIfNotNull;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.BASIC_AUTH_ENV_PASSWORD;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.BASIC_AUTH_ENV_USERNAME;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.CAMUNDA_CLIENT_WORKER_STREAM_ENABLED;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.CA_CERTIFICATE_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.CONNECT_TIMEOUT_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.DEFAULT_JOB_WORKER_TENANT_FILTER_MODE_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.DEFAULT_JOB_WORKER_TENANT_IDS_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.DEFAULT_TENANT_ID_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.GRPC_ADDRESS_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.KEEP_ALIVE_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.MAX_HTTP_CONNECTIONS;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.MTLS_CA_PATH_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.MTLS_CA_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.MTLS_CERT_PATH_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.MTLS_CERT_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.MTLS_KEYSTORE_KEY_PASSWORD_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.MTLS_KEYSTORE_PASSWORD_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.MTLS_KEYSTORE_PATH_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.MTLS_KEY_PASSPHRASE_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.MTLS_KEY_PATH_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.MTLS_KEY_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.MTLS_TRUSTSTORE_PASSWORD_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.MTLS_TRUSTSTORE_PATH_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.OAUTH_ENV_CLIENT_ID;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.OAUTH_ENV_CLIENT_SECRET;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.OVERRIDE_AUTHORITY_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.PHYSICAL_TENANT_ID_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.PREFER_REST_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.PREFIX_PHYSICAL_TENANT_PATH_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.REST_ADDRESS_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.USE_CLIENT_SIDE_LOAD_BALANCING_VAR;
import static io.camunda.client.impl.CamundaClientEnvironmentVariables.USE_DEFAULT_RETRY_POLICY_VAR;
import static io.camunda.client.impl.util.ClientPropertiesValidationUtils.checkIfUriIsAbsolute;
import static io.camunda.client.impl.util.DataSizeUtil.ONE_KB;
import static io.camunda.client.impl.util.DataSizeUtil.ONE_MB;

import io.camunda.client.CamundaClient;
import io.camunda.client.CamundaClientBuilder;
import io.camunda.client.CamundaClientConfiguration;
import io.camunda.client.ClientProperties;
import io.camunda.client.CredentialsProvider;
import io.camunda.client.api.JsonMapper;
import io.camunda.client.api.command.CommandWithTenantStep;
import io.camunda.client.api.command.enums.TenantFilter;
import io.camunda.client.api.worker.JobExceptionHandler;
import io.camunda.client.impl.basicauth.BasicAuthCredentialsProviderBuilder;
import io.camunda.client.impl.oauth.OAuthCredentialsProviderBuilder;
import io.camunda.client.impl.util.DataSizeUtil;
import io.camunda.client.impl.util.Environment;
import io.grpc.ClientInterceptor;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.regex.Pattern;
import org.apache.hc.client5.http.async.AsyncExecChainHandler;

public final class CamundaClientBuilderImpl
    implements CamundaClientBuilder, CamundaClientConfiguration {
  public static final String DEFAULT_GATEWAY_ADDRESS = "0.0.0.0:26500";
  public static final URI DEFAULT_GRPC_ADDRESS =
      getURIFromString("http://" + DEFAULT_GATEWAY_ADDRESS);
  public static final URI DEFAULT_REST_ADDRESS = getURIFromString("http://0.0.0.0:8080");
  public static final String DEFAULT_JOB_WORKER_NAME_VAR = "default";
  public static final Duration DEFAULT_MESSAGE_TTL = Duration.ofHours(1);
  public static final boolean DEFAULT_PREFER_REST_OVER_GRPC = true;
  public static final boolean DEFAULT_PREFIX_PHYSICAL_TENANT_PATH = true;
  public static final int DEFAULT_NUM_JOB_WORKER_EXECUTION_THREADS = 1;
  public static final int DEFAULT_MAX_MESSAGE_SIZE = 5 * ONE_MB;
  public static final int DEFAULT_MAX_METADATA_SIZE = 16 * ONE_KB;
  public static final Duration DEFAULT_KEEP_ALIVE = Duration.ofSeconds(45);
  public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
  public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(10);
  public static final Duration DEFAULT_REQUEST_TIMEOUT_OFFSET = Duration.ofSeconds(1);
  public static final List<String> DEFAULT_JOB_WORKER_TENANT_IDS =
      Collections.singletonList(CommandWithTenantStep.DEFAULT_TENANT_IDENTIFIER);
  public static final TenantFilter DEFAULT_JOB_WORKER_TENANT_FILTER = TenantFilter.PROVIDED;
  public static final Duration DEFAULT_JOB_TIMEOUT = Duration.ofMinutes(5);
  public static final int DEFAULT_MAX_JOBS_ACTIVE = 32;
  public static final Duration DEFAULT_JOB_POLL_INTERVAL = Duration.ofMillis(100);
  public static final boolean DEFAULT_STREAM_ENABLED = false;
  public static final int DEFAULT_MAX_HTTP_CONNECTIONS = 100;
  public static final JobExceptionHandler DEFAULT_JOB_EXCEPTION_HANDLER =
      JobExceptionHandler.createDefault();
  public static final boolean DEFAULT_CLIENT_SIDE_LOAD_BALANCING = false;
  private static final Pattern PRINTABLE_ASCII = Pattern.compile("\\p{Print}*");
  private static final String TENANT_ID_LIST_SEPARATOR = ",";
  private boolean applyEnvironmentVariableOverrides = true;

  private final List<ClientInterceptor> interceptors = new ArrayList<>();
  private final List<AsyncExecChainHandler> chainHandlers = new ArrayList<>();
  private URI restAddress = DEFAULT_REST_ADDRESS;
  private URI grpcAddress = DEFAULT_GRPC_ADDRESS;
  private boolean preferRestOverGrpc = DEFAULT_PREFER_REST_OVER_GRPC;
  private String defaultTenantId = CommandWithTenantStep.DEFAULT_TENANT_IDENTIFIER;
  private String physicalTenantId;
  private boolean prefixPhysicalTenantPath = DEFAULT_PREFIX_PHYSICAL_TENANT_PATH;
  private List<String> defaultJobWorkerTenantIds =
      Collections.singletonList(CommandWithTenantStep.DEFAULT_TENANT_IDENTIFIER);
  private TenantFilter defaultJobWorkerTenantFilter = DEFAULT_JOB_WORKER_TENANT_FILTER;
  private int jobWorkerMaxJobsActive = DEFAULT_MAX_JOBS_ACTIVE;
  private int numJobWorkerExecutionThreads = DEFAULT_NUM_JOB_WORKER_EXECUTION_THREADS;
  private String defaultJobWorkerName = DEFAULT_JOB_WORKER_NAME_VAR;
  private Duration defaultJobTimeout = DEFAULT_JOB_TIMEOUT;
  private Duration defaultJobPollInterval = DEFAULT_JOB_POLL_INTERVAL;
  private Duration defaultMessageTimeToLive = DEFAULT_MESSAGE_TTL;
  private Duration defaultRequestTimeout = DEFAULT_REQUEST_TIMEOUT;
  private Duration defaultRequestTimeoutOffset = DEFAULT_REQUEST_TIMEOUT_OFFSET;
  private String certificatePath;
  private String mtlsCertPath;
  private String mtlsCert;
  private String mtlsKeyPath;
  private String mtlsKey;
  private String mtlsKeyPassphrase;
  private String mtlsCaPath;
  private String mtlsCa;
  private String mtlsKeystorePath;
  private String mtlsKeystorePassword;
  private String mtlsKeystoreKeyPassword;
  private String mtlsTruststorePath;
  private String mtlsTruststorePassword;
  private CredentialsProvider credentialsProvider;
  private Duration keepAlive = DEFAULT_KEEP_ALIVE;
  private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
  private JsonMapper jsonMapper = new CamundaObjectMapper();
  private String overrideAuthority;
  private int maxMessageSize = DEFAULT_MAX_MESSAGE_SIZE;
  private int maxMetadataSize = DEFAULT_MAX_METADATA_SIZE;
  private boolean streamEnabled = DEFAULT_STREAM_ENABLED;
  private ScheduledExecutorService jobWorkerSchedulingExecutor;
  private boolean ownsJobWorkerExecutor;
  private ExecutorService jobHandlingExecutor;
  private boolean ownsJobHandlingExecutor;
  private boolean useDefaultRetryPolicy;
  private boolean useClientSideLoadBalancing = DEFAULT_CLIENT_SIDE_LOAD_BALANCING;
  private int maxHttpConnections = DEFAULT_MAX_HTTP_CONNECTIONS;
  private JobExceptionHandler jobExceptionHandler = DEFAULT_JOB_EXCEPTION_HANDLER;
  private String baseUserAgent = CamundaClientConfiguration.super.getUserAgent();
  private String appendedUserAgent = "";

  @Override
  public URI getRestAddress() {
    return restAddress;
  }

  @Override
  public URI getGrpcAddress() {
    return grpcAddress;
  }

  @Override
  public String getDefaultTenantId() {
    return defaultTenantId;
  }

  @Override
  public String getPhysicalTenantId() {
    return physicalTenantId;
  }

  @Override
  public boolean prefixPhysicalTenantPath() {
    return prefixPhysicalTenantPath;
  }

  @Override
  public List<String> getDefaultJobWorkerTenantIds() {
    return defaultJobWorkerTenantIds;
  }

  @Override
  public TenantFilter getDefaultJobWorkerTenantFilter() {
    return defaultJobWorkerTenantFilter;
  }

  @Override
  public int getNumJobWorkerExecutionThreads() {
    return numJobWorkerExecutionThreads;
  }

  @Override
  public int getDefaultJobWorkerMaxJobsActive() {
    return jobWorkerMaxJobsActive;
  }

  @Override
  public String getDefaultJobWorkerName() {
    return defaultJobWorkerName;
  }

  @Override
  public Duration getDefaultJobTimeout() {
    return defaultJobTimeout;
  }

  @Override
  public Duration getDefaultJobPollInterval() {
    return defaultJobPollInterval;
  }

  @Override
  public Duration getDefaultMessageTimeToLive() {
    return defaultMessageTimeToLive;
  }

  @Override
  public Duration getDefaultRequestTimeout() {
    return defaultRequestTimeout;
  }

  @Override
  public Duration getDefaultRequestTimeoutOffset() {
    return defaultRequestTimeoutOffset;
  }

  @Override
  public String getCaCertificatePath() {
    return certificatePath;
  }

  @Override
  public String getMtlsCertPath() {
    return mtlsCertPath;
  }

  @Override
  public String getMtlsCert() {
    return mtlsCert;
  }

  @Override
  public String getMtlsKeyPath() {
    return mtlsKeyPath;
  }

  @Override
  public String getMtlsKey() {
    return mtlsKey;
  }

  @Override
  public String getMtlsKeyPassphrase() {
    return mtlsKeyPassphrase;
  }

  @Override
  public String getMtlsCaPath() {
    return mtlsCaPath;
  }

  @Override
  public String getMtlsCa() {
    return mtlsCa;
  }

  @Override
  public String getMtlsKeystorePath() {
    return mtlsKeystorePath;
  }

  @Override
  public String getMtlsKeystorePassword() {
    return mtlsKeystorePassword;
  }

  @Override
  public String getMtlsKeystoreKeyPassword() {
    return mtlsKeystoreKeyPassword;
  }

  @Override
  public String getMtlsTruststorePath() {
    return mtlsTruststorePath;
  }

  @Override
  public String getMtlsTruststorePassword() {
    return mtlsTruststorePassword;
  }

  @Override
  public CredentialsProvider getCredentialsProvider() {
    return credentialsProvider;
  }

  @Override
  public Duration getKeepAlive() {
    return keepAlive;
  }

  @Override
  public Duration getConnectTimeout() {
    return connectTimeout;
  }

  @Override
  public List<ClientInterceptor> getInterceptors() {
    return interceptors;
  }

  @Override
  public List<AsyncExecChainHandler> getChainHandlers() {
    return chainHandlers;
  }

  @Override
  public JsonMapper getJsonMapper() {
    return jsonMapper;
  }

  @Override
  public String getOverrideAuthority() {
    return overrideAuthority;
  }

  @Override
  public int getMaxMessageSize() {
    return maxMessageSize;
  }

  @Override
  public int getMaxMetadataSize() {
    return maxMetadataSize;
  }

  @Override
  public ScheduledExecutorService jobWorkerExecutor() {
    return jobWorkerSchedulingExecutor;
  }

  @Override
  public boolean ownsJobWorkerExecutor() {
    return ownsJobWorkerExecutor;
  }

  @Override
  public ScheduledExecutorService jobWorkerSchedulingExecutor() {
    return jobWorkerSchedulingExecutor;
  }

  @Override
  public boolean ownsJobWorkerSchedulingExecutor() {
    return ownsJobWorkerExecutor;
  }

  @Override
  public ExecutorService jobHandlingExecutor() {
    return jobHandlingExecutor;
  }

  @Override
  public boolean ownsJobHandlingExecutor() {
    return ownsJobHandlingExecutor;
  }

  @Override
  public boolean getDefaultJobWorkerStreamEnabled() {
    return streamEnabled;
  }

  @Override
  public boolean useDefaultRetryPolicy() {
    return useDefaultRetryPolicy;
  }

  @Override
  public JobExceptionHandler getDefaultJobWorkerExceptionHandler() {
    return jobExceptionHandler;
  }

  @Override
  public boolean preferRestOverGrpc() {
    return preferRestOverGrpc;
  }

  @Override
  public int getMaxHttpConnections() {
    return maxHttpConnections;
  }

  @Override
  public boolean useClientSideLoadBalancing() {
    return useClientSideLoadBalancing;
  }

  @Override
  public String getUserAgent() {
    return baseUserAgent + appendedUserAgent;
  }

  @Override
  public CamundaClientBuilder withProperties(final Properties properties) {
    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> applyEnvironmentVariableOverrides(Boolean.parseBoolean(value)),
        APPLY_ENVIRONMENT_VARIABLES_OVERRIDES);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties, value -> grpcAddress(getURIFromString(value)), GRPC_ADDRESS);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties, value -> restAddress(getURIFromString(value)), REST_ADDRESS);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> preferRestOverGrpc(Boolean.parseBoolean(value)),
        PREFER_REST_OVER_GRPC);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> maxHttpConnections(Integer.parseInt(value)),
        ClientProperties.MAX_HTTP_CONNECTIONS);

    BuilderUtils.applyPropertyValueIfNotNull(properties, this::defaultTenantId, DEFAULT_TENANT_ID);
    BuilderUtils.applyPropertyValueIfNotNull(
        properties, this::physicalTenantId, PHYSICAL_TENANT_ID);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> prefixPhysicalTenantPath(Boolean.parseBoolean(value)),
        PREFIX_PHYSICAL_TENANT_PATH);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value ->
            defaultJobWorkerTenantIds(
                value.isEmpty()
                    ? Collections.emptyList()
                    : Arrays.asList(value.split(TENANT_ID_LIST_SEPARATOR))),
        io.camunda.client.ClientProperties.DEFAULT_JOB_WORKER_TENANT_IDS);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> defaultJobWorkerTenantFilter(TenantFilter.from(value)),
        io.camunda.client.ClientProperties.DEFAULT_JOB_WORKER_TENANT_FILTER_MODE);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> numJobWorkerExecutionThreads(Integer.parseInt(value)),
        JOB_WORKER_EXECUTION_THREADS);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> defaultJobWorkerMaxJobsActive(Integer.parseInt(value)),
        JOB_WORKER_MAX_JOBS_ACTIVE);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties, this::defaultJobWorkerName, DEFAULT_JOB_WORKER_NAME);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> defaultJobTimeout(Duration.ofMillis(Long.parseLong(value))),
        io.camunda.client.ClientProperties.DEFAULT_JOB_TIMEOUT);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> defaultJobPollInterval(Duration.ofMillis(Long.parseLong(value))),
        io.camunda.client.ClientProperties.DEFAULT_JOB_POLL_INTERVAL);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> defaultMessageTimeToLive(Duration.ofMillis(Long.parseLong(value))),
        DEFAULT_MESSAGE_TIME_TO_LIVE);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> defaultRequestTimeout(Duration.ofMillis(Long.parseLong(value))),
        io.camunda.client.ClientProperties.DEFAULT_REQUEST_TIMEOUT);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> defaultRequestTimeoutOffset(Duration.ofMillis(Long.parseLong(value))),
        io.camunda.client.ClientProperties.DEFAULT_REQUEST_TIMEOUT_OFFSET);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties, this::caCertificatePath, CA_CERTIFICATE_PATH);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties, value -> mtlsCertPath = value, MTLS_CERT_PATH);
    BuilderUtils.applyPropertyValueIfNotNull(properties, value -> mtlsCert = value, MTLS_CERT);
    BuilderUtils.applyPropertyValueIfNotNull(
        properties, value -> mtlsKeyPath = value, MTLS_KEY_PATH);
    BuilderUtils.applyPropertyValueIfNotNull(properties, value -> mtlsKey = value, MTLS_KEY);
    BuilderUtils.applyPropertyValueIfNotNull(
        properties, value -> mtlsKeyPassphrase = value, MTLS_KEY_PASSPHRASE);
    BuilderUtils.applyPropertyValueIfNotNull(properties, value -> mtlsCaPath = value, MTLS_CA_PATH);
    BuilderUtils.applyPropertyValueIfNotNull(properties, value -> mtlsCa = value, MTLS_CA);
    BuilderUtils.applyPropertyValueIfNotNull(
        properties, value -> mtlsKeystorePath = value, MTLS_KEYSTORE_PATH);
    BuilderUtils.applyPropertyValueIfNotNull(
        properties, value -> mtlsKeystorePassword = value, MTLS_KEYSTORE_PASSWORD);
    BuilderUtils.applyPropertyValueIfNotNull(
        properties, value -> mtlsKeystoreKeyPassword = value, MTLS_KEYSTORE_KEY_PASSWORD);
    BuilderUtils.applyPropertyValueIfNotNull(
        properties, value -> mtlsTruststorePath = value, MTLS_TRUSTSTORE_PATH);
    BuilderUtils.applyPropertyValueIfNotNull(
        properties, value -> mtlsTruststorePassword = value, MTLS_TRUSTSTORE_PASSWORD);

    BuilderUtils.applyPropertyValueIfNotNull(properties, this::keepAlive, KEEP_ALIVE);
    BuilderUtils.applyPropertyValueIfNotNull(properties, this::connectTimeout, CONNECT_TIMEOUT);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties, this::overrideAuthority, OVERRIDE_AUTHORITY);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties, value -> maxMessageSize(DataSizeUtil.parse(value)), MAX_MESSAGE_SIZE);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties, value -> maxMetadataSize(DataSizeUtil.parse(value)), MAX_METADATA_SIZE);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> defaultJobWorkerStreamEnabled(Boolean.parseBoolean(value)),
        STREAM_ENABLED);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> useDefaultRetryPolicy(Boolean.parseBoolean(value)),
        USE_DEFAULT_RETRY_POLICY);

    BuilderUtils.applyPropertyValueIfNotNull(
        properties,
        value -> useClientSideLoadBalancing(Boolean.parseBoolean(value)),
        USE_CLIENT_SIDE_LOAD_BALANCING);

    return this;
  }

  @Override
  public CamundaClientBuilderImpl withConfiguration(
      final CamundaClientConfiguration configuration) {
    final Properties properties = toProperties(configuration);
    withProperties(properties);

    // Properties not representable as string key-value pairs
    if (configuration.getCredentialsProvider() != null) {
      credentialsProvider(configuration.getCredentialsProvider());
    }
    if (configuration.getJsonMapper() != null) {
      withJsonMapper(configuration.getJsonMapper());
    }
    if (configuration.getInterceptors() != null) {
      configuration.getInterceptors().forEach(this::withInterceptors);
    }
    if (configuration.getChainHandlers() != null) {
      configuration.getChainHandlers().forEach(this::withChainHandlers);
    }
    if (configuration.jobWorkerSchedulingExecutor() != null) {
      jobWorkerSchedulingExecutor(
          configuration.jobWorkerSchedulingExecutor(),
          configuration.ownsJobWorkerSchedulingExecutor());
    }
    if (configuration.jobHandlingExecutor() != null) {
      jobHandlingExecutor(
          configuration.jobHandlingExecutor(), configuration.ownsJobHandlingExecutor());
    }
    if (configuration.getDefaultJobWorkerExceptionHandler() != null) {
      defaultJobWorkerExceptionHandler(configuration.getDefaultJobWorkerExceptionHandler());
    }
    if (configuration.getUserAgent() != null) {
      baseUserAgent = configuration.getUserAgent();
    }
    return this;
  }

  @Override
  public CamundaClientBuilder applyEnvironmentVariableOverrides(
      final boolean applyEnvironmentVariableOverrides) {
    this.applyEnvironmentVariableOverrides = applyEnvironmentVariableOverrides;
    return this;
  }

  @Override
  public CamundaClientBuilder restAddress(final URI restAddress) {
    checkIfUriIsAbsolute(restAddress, "restAddress");
    this.restAddress = restAddress;
    return this;
  }

  @Override
  public CamundaClientBuilder grpcAddress(final URI grpcAddress) {
    checkIfUriIsAbsolute(grpcAddress, "grpcAddress");
    this.grpcAddress = grpcAddress;
    return this;
  }

  @Override
  public CamundaClientBuilder defaultTenantId(final String tenantId) {
    defaultTenantId = tenantId;
    return this;
  }

  @Override
  public CamundaClientBuilder physicalTenantId(final String physicalTenantId) {
    this.physicalTenantId = physicalTenantId;
    return this;
  }

  @Override
  public CamundaClientBuilder prefixPhysicalTenantPath(final boolean prefixPhysicalTenantPath) {
    this.prefixPhysicalTenantPath = prefixPhysicalTenantPath;
    return this;
  }

  @Override
  public CamundaClientBuilder defaultJobWorkerTenantIds(final List<String> tenantIds) {
    defaultJobWorkerTenantIds = tenantIds;
    return this;
  }

  @Override
  public CamundaClientBuilder defaultJobWorkerTenantFilter(final TenantFilter tenantFilter) {
    defaultJobWorkerTenantFilter = tenantFilter;
    return this;
  }

  @Override
  public CamundaClientBuilder defaultJobWorkerMaxJobsActive(final int maxJobsActive) {
    jobWorkerMaxJobsActive = maxJobsActive;
    return this;
  }

  @Override
  public CamundaClientBuilder numJobWorkerExecutionThreads(final int numSubscriptionThreads) {
    numJobWorkerExecutionThreads = numSubscriptionThreads;
    return this;
  }

  @Override
  public CamundaClientBuilder jobWorkerExecutor(
      final ScheduledExecutorService executor, final boolean takeOwnership) {
    return jobWorkerSchedulingExecutor(executor, takeOwnership);
  }

  @Override
  public CamundaClientBuilder jobWorkerSchedulingExecutor(
      final ScheduledExecutorService executor, final boolean takeOwnership) {
    jobWorkerSchedulingExecutor = executor;
    ownsJobWorkerExecutor = takeOwnership;
    return this;
  }

  @Override
  public CamundaClientBuilder jobHandlingExecutor(
      final ExecutorService executor, final boolean takeOwnership) {
    jobHandlingExecutor = executor;
    ownsJobHandlingExecutor = takeOwnership;
    return this;
  }

  @Override
  public CamundaClientBuilder defaultJobWorkerName(final String workerName) {
    if (workerName != null) {
      defaultJobWorkerName = workerName;
    }
    return this;
  }

  @Override
  public CamundaClientBuilder defaultJobTimeout(final Duration timeout) {
    defaultJobTimeout = timeout;
    return this;
  }

  @Override
  public CamundaClientBuilder defaultJobPollInterval(final Duration pollInterval) {
    defaultJobPollInterval = pollInterval;
    return this;
  }

  @Override
  public CamundaClientBuilder defaultMessageTimeToLive(final Duration timeToLive) {
    defaultMessageTimeToLive = timeToLive;
    return this;
  }

  @Override
  public CamundaClientBuilder defaultRequestTimeout(final Duration requestTimeout) {
    defaultRequestTimeout = requestTimeout;
    return this;
  }

  @Override
  public CamundaClientBuilder defaultRequestTimeoutOffset(final Duration requestTimeoutOffset) {
    defaultRequestTimeoutOffset = requestTimeoutOffset;
    return this;
  }

  @Override
  public CamundaClientBuilder caCertificatePath(final String certificatePath) {
    this.certificatePath = certificatePath;
    return this;
  }

  @Override
  public CamundaClientBuilder clientCertificate(
      final String certificateChainPath, final String privateKeyPath) {
    mtlsCertPath = certificateChainPath;
    mtlsKeyPath = privateKeyPath;
    return this;
  }

  @Override
  public CamundaClientBuilder clientCertificateContent(
      final String certificateChainPem, final String privateKeyPem) {
    mtlsCert = certificateChainPem;
    mtlsKey = privateKeyPem;
    return this;
  }

  @Override
  public CamundaClientBuilder clientKeyPassphrase(final String keyPassphrase) {
    mtlsKeyPassphrase = keyPassphrase;
    return this;
  }

  @Override
  public CamundaClientBuilder mtlsCaCertificatePath(final String caPath) {
    mtlsCaPath = caPath;
    return this;
  }

  @Override
  public CamundaClientBuilder mtlsCaCertificateContent(final String caPem) {
    mtlsCa = caPem;
    return this;
  }

  @Override
  public CamundaClientBuilder clientKeystore(
      final String keystorePath, final String keystorePassword, final String keyPassword) {
    mtlsKeystorePath = keystorePath;
    mtlsKeystorePassword = keystorePassword;
    mtlsKeystoreKeyPassword = keyPassword;
    return this;
  }

  @Override
  public CamundaClientBuilder mtlsTruststore(
      final String truststorePath, final String truststorePassword) {
    mtlsTruststorePath = truststorePath;
    mtlsTruststorePassword = truststorePassword;
    return this;
  }

  @Override
  public CamundaClientBuilder credentialsProvider(final CredentialsProvider credentialsProvider) {
    this.credentialsProvider = credentialsProvider;
    return this;
  }

  @Override
  public CamundaClientBuilder keepAlive(final Duration keepAlive) {
    if (keepAlive.isNegative() || keepAlive.isZero()) {
      throw new IllegalArgumentException("The keep alive must be a positive number.");
    }

    this.keepAlive = keepAlive;
    return this;
  }

  @Override
  public CamundaClientBuilder connectTimeout(final Duration connectTimeout) {
    ConnectTimeouts.validate(connectTimeout);
    this.connectTimeout = connectTimeout;
    return this;
  }

  @Override
  public CamundaClientBuilder withInterceptors(final ClientInterceptor... interceptors) {
    this.interceptors.addAll(Arrays.asList(interceptors));
    return this;
  }

  @Override
  public CamundaClientBuilder withChainHandlers(final AsyncExecChainHandler... chainHandler) {
    chainHandlers.addAll(Arrays.asList(chainHandler));
    return this;
  }

  @Override
  public CamundaClientBuilder withJsonMapper(final JsonMapper jsonMapper) {
    this.jsonMapper = jsonMapper;
    return this;
  }

  @Override
  public CamundaClientBuilder overrideAuthority(final String authority) {
    overrideAuthority = authority;
    return this;
  }

  @Override
  public CamundaClientBuilder maxMessageSize(final int maxMessageSize) {
    this.maxMessageSize = maxMessageSize;
    return this;
  }

  @Override
  public CamundaClientBuilder maxMetadataSize(final int maxMetadataSize) {
    this.maxMetadataSize = maxMetadataSize;
    return this;
  }

  @Override
  public CamundaClientBuilder defaultJobWorkerStreamEnabled(final boolean streamEnabled) {
    this.streamEnabled = streamEnabled;
    return this;
  }

  @Override
  public CamundaClientBuilder useDefaultRetryPolicy(final boolean useDefaultRetryPolicy) {
    this.useDefaultRetryPolicy = useDefaultRetryPolicy;
    return this;
  }

  @Override
  public CamundaClientBuilder preferRestOverGrpc(final boolean preferRestOverGrpc) {
    this.preferRestOverGrpc = preferRestOverGrpc;
    return this;
  }

  @Override
  public CamundaClientBuilder useClientSideLoadBalancing(final boolean useClientSideLoadBalancing) {
    this.useClientSideLoadBalancing = useClientSideLoadBalancing;
    return this;
  }

  @Override
  public CamundaClientBuilder maxHttpConnections(final int maxConnections) {
    maxHttpConnections = maxConnections;
    return this;
  }

  @Override
  public CamundaClientBuilder defaultJobWorkerExceptionHandler(
      final JobExceptionHandler jobExceptionHandler) {
    this.jobExceptionHandler = jobExceptionHandler;
    return this;
  }

  @Override
  public CamundaClientBuilder appendUserAgent(final String userAgent) {
    if (userAgent == null) {
      return this;
    }
    if (!PRINTABLE_ASCII.matcher(userAgent).matches()) {
      throw new IllegalArgumentException(
          "User-Agent token must contain only printable ASCII characters");
    }
    final String token = userAgent.trim();
    if (!token.isEmpty()) {
      appendedUserAgent += " " + token;
    }
    return this;
  }

  @Override
  public CamundaClient build() {
    if (applyEnvironmentVariableOverrides) {
      applyOverrides();
    }
    return new CamundaClientImpl(this);
  }

  private void keepAlive(final String keepAlive) {
    keepAlive(Duration.ofMillis(Long.parseUnsignedLong(keepAlive)));
  }

  private void connectTimeout(final String connectTimeout) {
    connectTimeout(Duration.ofMillis(Long.parseUnsignedLong(connectTimeout)));
  }

  private void applyOverrides() {
    applyEnvironmentValueIfNotNull(this::caCertificatePath, CA_CERTIFICATE_VAR);
    // A path from the environment replaces inline content from the builder (inline content would
    // otherwise win over any path), so that the environment overrides programmatic configuration.
    applyEnvironmentValueIfNotNull(
        value -> {
          mtlsCertPath = value;
          mtlsCert = null;
        },
        MTLS_CERT_PATH_VAR);
    applyEnvironmentValueIfNotNull(value -> mtlsCert = value, MTLS_CERT_VAR);
    applyEnvironmentValueIfNotNull(
        value -> {
          mtlsKeyPath = value;
          mtlsKey = null;
        },
        MTLS_KEY_PATH_VAR);
    applyEnvironmentValueIfNotNull(value -> mtlsKey = value, MTLS_KEY_VAR);
    applyEnvironmentValueIfNotNull(value -> mtlsKeyPassphrase = value, MTLS_KEY_PASSPHRASE_VAR);
    applyEnvironmentValueIfNotNull(
        value -> {
          mtlsCaPath = value;
          mtlsCa = null;
        },
        MTLS_CA_PATH_VAR);
    applyEnvironmentValueIfNotNull(value -> mtlsCa = value, MTLS_CA_VAR);
    applyEnvironmentValueIfNotNull(value -> mtlsKeystorePath = value, MTLS_KEYSTORE_PATH_VAR);
    applyEnvironmentValueIfNotNull(
        value -> mtlsKeystorePassword = value, MTLS_KEYSTORE_PASSWORD_VAR);
    applyEnvironmentValueIfNotNull(
        value -> mtlsKeystoreKeyPassword = value, MTLS_KEYSTORE_KEY_PASSWORD_VAR);
    applyEnvironmentValueIfNotNull(value -> mtlsTruststorePath = value, MTLS_TRUSTSTORE_PATH_VAR);
    applyEnvironmentValueIfNotNull(
        value -> mtlsTruststorePassword = value, MTLS_TRUSTSTORE_PASSWORD_VAR);
    applyEnvironmentValueIfNotNull(this::keepAlive, KEEP_ALIVE_VAR);
    applyEnvironmentValueIfNotNull(this::connectTimeout, CONNECT_TIMEOUT_VAR);
    applyEnvironmentValueIfNotNull(this::overrideAuthority, OVERRIDE_AUTHORITY_VAR);
    if (shouldUseOAuthCredentialsProvider()) {
      credentialsProvider = createOAuthCredentialsProvider();
    }
    if (shouldUseBasicAuthCredentialsProvider()) {
      credentialsProvider = createBasicAuthCredentialsProvider();
    }
    applyEnvironmentValueIfNotNull(value -> grpcAddress(getURIFromString(value)), GRPC_ADDRESS_VAR);
    applyEnvironmentValueIfNotNull(value -> restAddress(getURIFromString(value)), REST_ADDRESS_VAR);
    applyEnvironmentValueIfNotNull(
        value -> preferRestOverGrpc(Boolean.parseBoolean(value)), PREFER_REST_VAR);
    applyEnvironmentValueIfNotNull(
        value -> maxHttpConnections(Integer.parseInt(value)), MAX_HTTP_CONNECTIONS);
    applyEnvironmentValueIfNotNull(this::defaultTenantId, DEFAULT_TENANT_ID_VAR);
    applyEnvironmentValueIfNotNull(this::physicalTenantId, PHYSICAL_TENANT_ID_VAR);
    applyEnvironmentValueIfNotNull(
        value -> prefixPhysicalTenantPath(Boolean.parseBoolean(value)),
        PREFIX_PHYSICAL_TENANT_PATH_VAR);
    applyEnvironmentValueIfNotNull(
        value ->
            defaultJobWorkerTenantIds(
                value.isEmpty()
                    ? Collections.emptyList()
                    : Arrays.asList(value.split(TENANT_ID_LIST_SEPARATOR))),
        DEFAULT_JOB_WORKER_TENANT_IDS_VAR);
    applyEnvironmentValueIfNotNull(
        value -> defaultJobWorkerTenantFilter(TenantFilter.from(value)),
        DEFAULT_JOB_WORKER_TENANT_FILTER_MODE_VAR);
    applyEnvironmentValueIfNotNull(
        value -> defaultJobWorkerStreamEnabled(Boolean.parseBoolean(value)),
        CAMUNDA_CLIENT_WORKER_STREAM_ENABLED);
    applyEnvironmentValueIfNotNull(
        value -> useDefaultRetryPolicy(Boolean.parseBoolean(value)), USE_DEFAULT_RETRY_POLICY_VAR);
    applyEnvironmentValueIfNotNull(
        value -> useClientSideLoadBalancing(Boolean.parseBoolean(value)),
        USE_CLIENT_SIDE_LOAD_BALANCING_VAR);
  }

  @Override
  public String toString() {
    final StringBuilder sb = new StringBuilder();

    BuilderUtils.appendProperty(sb, "grpcAddress", grpcAddress);
    BuilderUtils.appendProperty(sb, "restAddress", restAddress);
    BuilderUtils.appendProperty(sb, "defaultTenantId", defaultTenantId);
    BuilderUtils.appendProperty(sb, "physicalTenantId", physicalTenantId);
    BuilderUtils.appendProperty(sb, "prefixPhysicalTenantPath", prefixPhysicalTenantPath);
    BuilderUtils.appendProperty(sb, "jobWorkerMaxJobsActive", jobWorkerMaxJobsActive);
    BuilderUtils.appendProperty(sb, "numJobWorkerExecutionThreads", numJobWorkerExecutionThreads);
    BuilderUtils.appendProperty(sb, "defaultJobWorkerName", defaultJobWorkerName);
    BuilderUtils.appendProperty(sb, "defaultJobTimeout", defaultJobTimeout);
    BuilderUtils.appendProperty(sb, "defaultJobPollInterval", defaultJobPollInterval);
    BuilderUtils.appendProperty(sb, "defaultMessageTimeToLive", defaultMessageTimeToLive);
    BuilderUtils.appendProperty(sb, "defaultRequestTimeout", defaultRequestTimeout);
    BuilderUtils.appendProperty(sb, "defaultRequestTimeoutOffset", defaultRequestTimeoutOffset);
    BuilderUtils.appendProperty(sb, "connectTimeout", connectTimeout);
    BuilderUtils.appendProperty(sb, "overrideAuthority", overrideAuthority);
    BuilderUtils.appendProperty(sb, "maxMessageSize", maxMessageSize);
    BuilderUtils.appendProperty(sb, "maxMetadataSize", maxMetadataSize);
    BuilderUtils.appendProperty(sb, "jobWorkerExecutor", jobWorkerSchedulingExecutor);
    BuilderUtils.appendProperty(sb, "ownsJobWorkerExecutor", ownsJobWorkerExecutor);
    BuilderUtils.appendProperty(sb, "jobHandlingExecutor", jobHandlingExecutor);
    BuilderUtils.appendProperty(sb, "ownsJobHandlingExecutor", ownsJobHandlingExecutor);
    BuilderUtils.appendProperty(sb, "streamEnabled", streamEnabled);
    BuilderUtils.appendProperty(sb, "preferRestOverGrpc", preferRestOverGrpc);
    BuilderUtils.appendProperty(sb, "useClientSideLoadBalancing", useClientSideLoadBalancing);

    return sb.toString();
  }

  private boolean shouldUseOAuthCredentialsProvider() {
    return credentialsProvider == null
        && Environment.system().isDefined(OAUTH_ENV_CLIENT_ID)
        && Environment.system().isDefined(OAUTH_ENV_CLIENT_SECRET);
  }

  private CredentialsProvider createOAuthCredentialsProvider() {
    final OAuthCredentialsProviderBuilder builder =
        CredentialsProvider.newCredentialsProviderBuilder();
    return builder.build();
  }

  private boolean shouldUseBasicAuthCredentialsProvider() {
    return credentialsProvider == null
        && Environment.system().isDefined(BASIC_AUTH_ENV_USERNAME)
        && Environment.system().isDefined(BASIC_AUTH_ENV_PASSWORD);
  }

  private CredentialsProvider createBasicAuthCredentialsProvider() {
    final BasicAuthCredentialsProviderBuilder builder =
        CredentialsProvider.newBasicAuthCredentialsProviderBuilder();
    return builder.build();
  }

  private static Properties toProperties(final CamundaClientConfiguration configuration) {
    final Properties properties = new Properties();
    setIfNotNull(properties, GRPC_ADDRESS, configuration.getGrpcAddress());
    setIfNotNull(properties, REST_ADDRESS, configuration.getRestAddress());
    setIfNotNull(properties, DEFAULT_TENANT_ID, configuration.getDefaultTenantId());
    setIfNotNull(properties, PHYSICAL_TENANT_ID, configuration.getPhysicalTenantId());
    properties.setProperty(
        PREFIX_PHYSICAL_TENANT_PATH, String.valueOf(configuration.prefixPhysicalTenantPath()));
    if (configuration.getDefaultJobWorkerTenantIds() != null) {
      properties.setProperty(
          ClientProperties.DEFAULT_JOB_WORKER_TENANT_IDS,
          String.join(TENANT_ID_LIST_SEPARATOR, configuration.getDefaultJobWorkerTenantIds()));
    }
    if (configuration.getDefaultJobWorkerTenantFilter() != null) {
      properties.setProperty(
          ClientProperties.DEFAULT_JOB_WORKER_TENANT_FILTER_MODE,
          configuration.getDefaultJobWorkerTenantFilter().name());
    }
    setIfNotNull(
        properties, JOB_WORKER_EXECUTION_THREADS, configuration.getNumJobWorkerExecutionThreads());
    setIfNotNull(
        properties, JOB_WORKER_MAX_JOBS_ACTIVE, configuration.getDefaultJobWorkerMaxJobsActive());
    setIfNotNull(properties, DEFAULT_JOB_WORKER_NAME, configuration.getDefaultJobWorkerName());
    setDurationMillis(
        properties, ClientProperties.DEFAULT_JOB_TIMEOUT, configuration.getDefaultJobTimeout());
    setDurationMillis(
        properties,
        ClientProperties.DEFAULT_JOB_POLL_INTERVAL,
        configuration.getDefaultJobPollInterval());
    setDurationMillis(
        properties, DEFAULT_MESSAGE_TIME_TO_LIVE, configuration.getDefaultMessageTimeToLive());
    setDurationMillis(
        properties,
        ClientProperties.DEFAULT_REQUEST_TIMEOUT,
        configuration.getDefaultRequestTimeout());
    setDurationMillis(
        properties,
        ClientProperties.DEFAULT_REQUEST_TIMEOUT_OFFSET,
        configuration.getDefaultRequestTimeoutOffset());
    setIfNotNull(properties, CA_CERTIFICATE_PATH, configuration.getCaCertificatePath());
    setIfNotNull(properties, MTLS_CERT_PATH, configuration.getMtlsCertPath());
    setIfNotNull(properties, MTLS_CERT, configuration.getMtlsCert());
    setIfNotNull(properties, MTLS_KEY_PATH, configuration.getMtlsKeyPath());
    setIfNotNull(properties, MTLS_KEY, configuration.getMtlsKey());
    setIfNotNull(properties, MTLS_KEY_PASSPHRASE, configuration.getMtlsKeyPassphrase());
    setIfNotNull(properties, MTLS_CA_PATH, configuration.getMtlsCaPath());
    setIfNotNull(properties, MTLS_CA, configuration.getMtlsCa());
    setIfNotNull(properties, MTLS_KEYSTORE_PATH, configuration.getMtlsKeystorePath());
    setIfNotNull(properties, MTLS_KEYSTORE_PASSWORD, configuration.getMtlsKeystorePassword());
    setIfNotNull(
        properties, MTLS_KEYSTORE_KEY_PASSWORD, configuration.getMtlsKeystoreKeyPassword());
    setIfNotNull(properties, MTLS_TRUSTSTORE_PATH, configuration.getMtlsTruststorePath());
    setIfNotNull(properties, MTLS_TRUSTSTORE_PASSWORD, configuration.getMtlsTruststorePassword());
    setDurationMillis(properties, KEEP_ALIVE, configuration.getKeepAlive());
    final Duration connectTimeout = configuration.getConnectTimeout();
    if (connectTimeout != null) {
      // before toMillis(), which throws an ArithmeticException without the guidance for a huge
      // value
      ConnectTimeouts.validate(connectTimeout);
    }
    setDurationMillis(properties, CONNECT_TIMEOUT, connectTimeout);
    setIfNotNull(properties, OVERRIDE_AUTHORITY, configuration.getOverrideAuthority());
    setIfNotNull(properties, MAX_MESSAGE_SIZE, configuration.getMaxMessageSize());
    setIfNotNull(properties, MAX_METADATA_SIZE, configuration.getMaxMetadataSize());
    setIfNotNull(
        properties, ClientProperties.MAX_HTTP_CONNECTIONS, configuration.getMaxHttpConnections());
    properties.setProperty(
        PREFER_REST_OVER_GRPC, String.valueOf(configuration.preferRestOverGrpc()));
    properties.setProperty(
        STREAM_ENABLED, String.valueOf(configuration.getDefaultJobWorkerStreamEnabled()));
    properties.setProperty(
        USE_DEFAULT_RETRY_POLICY, String.valueOf(configuration.useDefaultRetryPolicy()));
    properties.setProperty(
        USE_CLIENT_SIDE_LOAD_BALANCING, String.valueOf(configuration.useClientSideLoadBalancing()));
    return properties;
  }

  private static void setIfNotNull(
      final Properties properties, final String key, final Object value) {
    if (value != null) {
      properties.setProperty(key, String.valueOf(value));
    }
  }

  private static void setDurationMillis(
      final Properties properties, final String key, final Duration value) {
    if (value != null) {
      properties.setProperty(key, String.valueOf(value.toMillis()));
    }
  }

  private static URI getURIFromString(final String uri) {
    try {
      return new URI(uri);
    } catch (final URISyntaxException e) {
      throw new IllegalArgumentException("Failed to parse URI string", e);
    }
  }
}
