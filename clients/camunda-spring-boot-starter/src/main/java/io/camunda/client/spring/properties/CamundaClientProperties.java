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
package io.camunda.client.spring.properties;

import static io.camunda.client.impl.CamundaClientBuilderImpl.*;
import static io.camunda.client.impl.util.ClientPropertiesValidationUtils.checkIfUriIsAbsolute;

import io.camunda.client.api.command.CommandWithTenantStep;
import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.DeprecatedConfigurationProperty;
import org.springframework.boot.context.properties.NestedConfigurationProperty;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties("camunda.client")
public class CamundaClientProperties {

  /** Enable or disable the Camunda client. If disabled, the client bean is not created. */
  private boolean enabled = true;

  /**
   * The client mode to use. If not set, <code>saas</code> mode is detected based on the presence of
   * a <code>camunda.client.cloud.cluster-id</code>.
   */
  private ClientMode mode;

  @NestedConfigurationProperty
  private CamundaClientCloudProperties cloud = new CamundaClientCloudProperties();

  @NestedConfigurationProperty
  private CamundaClientAuthProperties auth = new CamundaClientAuthProperties();

  @NestedConfigurationProperty
  private CamundaClientMtlsProperties mtls = new CamundaClientMtlsProperties();

  /** The number of threads for invocation of job workers. */
  private Integer executionThreads = DEFAULT_NUM_JOB_WORKER_EXECUTION_THREADS;

  /** The default time-to-live for a message when no value is provided. */
  private Duration messageTimeToLive = DEFAULT_MESSAGE_TTL;

  /**
   * A custom <code>maxMessageSize</code> sets the maximum inbound message size the client can
   * receive from Camunda. It specifies the <code>maxInboundMessageSize</code> of the gRPC channel.
   * For document downloads, it is the size of the buffer that holds the content until the
   * application reads it, not a limit on the document size. The buffer can grow larger if the
   * application reads more slowly than the network delivers the content.
   */
  private DataSize maxMessageSize = DataSize.ofBytes(DEFAULT_MAX_MESSAGE_SIZE);

  /**
   * A custom <code>maxMetadataSize</code> sets the maximum inbound metadata size the client can
   * receive from Camunda. It specifies the <code>maxInboundMetadataSize</code> of the gRPC channel.
   */
  private DataSize maxMetadataSize = DataSize.ofBytes(DEFAULT_MAX_METADATA_SIZE);

  /**
   * The path to a root Certificate Authority (CA) certificate to use instead of the certificate in
   * the default store.
   */
  private String caCertificatePath;

  /** The time interval between keep-alive messages sent to the gateway. */
  private Duration keepAlive = DEFAULT_KEEP_ALIVE;

  /**
   * The maximum time to establish a connection to one address of the REST API. An address that does
   * not answer, for example the one of a deleted pod, blocks a request until this time has passed.
   * The same limit applies to the TLS handshake that follows. Zero disables the limit of the
   * connect and of the TLS handshake, so that only the timeout of the operating system applies to
   * the connect and a handshake can wait forever. Must not be negative or longer than 1 hour. Does
   * not apply to gRPC.
   */
  private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;

  /**
   * Overrides the authority used with TLS virtual hosting to change hostname verification during
   * the TLS handshake. It does not change the actual host connected to.
   */
  private String overrideAuthority;

  @NestedConfigurationProperty
  private CamundaClientWorkerProperties worker = new CamundaClientWorkerProperties();

  /** If <code>true</code>, prefers REST over gRPC for operations supported by both protocols. */
  private boolean preferRestOverGrpc = DEFAULT_PREFER_REST_OVER_GRPC;

  /**
   * The gRPC address of Camunda that the client can connect to. The address must be an absolute
   * URL, including the scheme. An alternative default is set by both <code>camunda.client.mode
   * </code>.
   */
  private URI grpcAddress = DEFAULT_GRPC_ADDRESS;

  /**
   * The REST API address of the Camunda instance that the client can connect to. The address must
   * be an absolute URL, including the scheme. An alternative default is set by both <code>
   * camunda.client.mode</code>.
   */
  private URI restAddress = DEFAULT_REST_ADDRESS;

  @NestedConfigurationProperty
  private CamundaClientDeploymentProperties deployment = new CamundaClientDeploymentProperties();

  @NestedConfigurationProperty
  private CamundaClientClusterVariablesProperties clusterVariables =
      new CamundaClientClusterVariablesProperties();

  /** The tenant ID used for tenant-aware commands when no tenant ID is set. */
  private String tenantId = CommandWithTenantStep.DEFAULT_TENANT_IDENTIFIER;

  /**
   * The physical tenant ID sent as the {@code Camunda-Physical-Tenant} gRPC header on every
   * outgoing call. When {@code null} the header is omitted.
   */
  private String physicalTenantId;

  /**
   * If true, prefixes the REST base path with the physical tenant path when a physical tenant ID is
   * set. Set to false to use the configured REST address as is, for example behind a reverse proxy
   * that already routes to the physical tenant.
   */
  private boolean prefixPhysicalTenantPath = DEFAULT_PREFIX_PHYSICAL_TENANT_PATH;

  /** The request timeout to use when not overridden by a specific command. */
  private Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;

  /**
   * The request timeout client offset applies to commands that also pass the request timeout to the
   * server. It ensures the client timeout occurs after the server timeout. For these commands, the
   * client-side timeout equals the request timeout plus the offset.
   */
  private Duration requestTimeoutOffset = DEFAULT_REQUEST_TIMEOUT_OFFSET;

  /** The maximum number of concurrent HTTP connections the client can open. */
  private int maxHttpConnections = DEFAULT_MAX_HTTP_CONNECTIONS;

  /**
   * If <code>true</code>, enables client-side load balancing by using DNS-based resolution and
   * distributing requests across all resolved addresses. Useful for setups without an external load
   * balancer, such as Docker Compose, Testcontainers, or Kubernetes headless services.
   */
  private boolean useClientSideLoadBalancing = DEFAULT_CLIENT_SIDE_LOAD_BALANCING;

  /**
   * If true, the default Camunda JSON mapper is used where earlier 8.9 and 8.10 patches used it,
   * instead of the application's Spring-managed Jackson 2 ObjectMapper. An own ObjectMapper or
   * JsonMapper bean is still used.
   */
  private boolean useBareObjectMapper = false;

  public CamundaClientCloudProperties getCloud() {
    return cloud;
  }

  public void setCloud(final CamundaClientCloudProperties cloud) {
    this.cloud = cloud;
  }

  public Duration getRequestTimeout() {
    return requestTimeout;
  }

  public void setRequestTimeout(final Duration requestTimeout) {
    this.requestTimeout = requestTimeout;
  }

  public Duration getRequestTimeoutOffset() {
    return requestTimeoutOffset;
  }

  public void setRequestTimeoutOffset(final Duration requestTimeoutOffset) {
    this.requestTimeoutOffset = requestTimeoutOffset;
  }

  public String getTenantId() {
    return tenantId;
  }

  public void setTenantId(final String tenantId) {
    this.tenantId = tenantId;
  }

  public String getPhysicalTenantId() {
    return physicalTenantId;
  }

  public void setPhysicalTenantId(final String physicalTenantId) {
    this.physicalTenantId = physicalTenantId;
  }

  public boolean getPrefixPhysicalTenantPath() {
    return prefixPhysicalTenantPath;
  }

  public void setPrefixPhysicalTenantPath(final boolean prefixPhysicalTenantPath) {
    this.prefixPhysicalTenantPath = prefixPhysicalTenantPath;
  }

  public CamundaClientWorkerProperties getWorker() {
    return worker;
  }

  public void setWorker(final CamundaClientWorkerProperties worker) {
    this.worker = worker;
  }

  public Integer getExecutionThreads() {
    return executionThreads;
  }

  public void setExecutionThreads(final Integer executionThreads) {
    this.executionThreads = executionThreads;
  }

  public Duration getMessageTimeToLive() {
    return messageTimeToLive;
  }

  public void setMessageTimeToLive(final Duration messageTimeToLive) {
    this.messageTimeToLive = messageTimeToLive;
  }

  public String getCaCertificatePath() {
    return caCertificatePath;
  }

  public void setCaCertificatePath(final String caCertificatePath) {
    this.caCertificatePath = caCertificatePath;
  }

  public Duration getKeepAlive() {
    return keepAlive;
  }

  public void setKeepAlive(final Duration keepAlive) {
    this.keepAlive = keepAlive;
  }

  public Duration getConnectTimeout() {
    return connectTimeout;
  }

  public void setConnectTimeout(final Duration connectTimeout) {
    this.connectTimeout = connectTimeout;
  }

  public String getOverrideAuthority() {
    return overrideAuthority;
  }

  public void setOverrideAuthority(final String overrideAuthority) {
    this.overrideAuthority = overrideAuthority;
  }

  public DataSize getMaxMessageSize() {
    return maxMessageSize;
  }

  public void setMaxMessageSize(final DataSize maxMessageSize) {
    this.maxMessageSize = maxMessageSize;
  }

  public DataSize getMaxMetadataSize() {
    return maxMetadataSize;
  }

  public void setMaxMetadataSize(final DataSize maxMetadataSize) {
    this.maxMetadataSize = maxMetadataSize;
  }

  public boolean getPreferRestOverGrpc() {
    return preferRestOverGrpc;
  }

  public void setPreferRestOverGrpc(final boolean preferRestOverGrpc) {
    this.preferRestOverGrpc = preferRestOverGrpc;
  }

  public URI getGrpcAddress() {
    return grpcAddress;
  }

  public void setGrpcAddress(final URI grpcAddress) {
    checkIfUriIsAbsolute(grpcAddress, "grpcAddress");
    this.grpcAddress = grpcAddress;
  }

  public URI getRestAddress() {
    return restAddress;
  }

  public void setRestAddress(final URI restAddress) {
    checkIfUriIsAbsolute(restAddress, "restAddress");
    this.restAddress = restAddress;
  }

  public CamundaClientDeploymentProperties getDeployment() {
    return deployment;
  }

  public void setDeployment(final CamundaClientDeploymentProperties deployment) {
    this.deployment = deployment;
  }

  public CamundaClientClusterVariablesProperties getClusterVariables() {
    return clusterVariables;
  }

  public void setClusterVariables(final CamundaClientClusterVariablesProperties clusterVariables) {
    this.clusterVariables = clusterVariables;
  }

  public ClientMode getMode() {
    return mode;
  }

  public void setMode(final ClientMode mode) {
    this.mode = mode;
  }

  public CamundaClientAuthProperties getAuth() {
    return auth;
  }

  public void setAuth(final CamundaClientAuthProperties auth) {
    this.auth = auth;
  }

  public CamundaClientMtlsProperties getMtls() {
    return mtls;
  }

  public void setMtls(final CamundaClientMtlsProperties mtls) {
    this.mtls = mtls;
  }

  public boolean getEnabled() {
    return enabled;
  }

  public void setEnabled(final boolean enabled) {
    this.enabled = enabled;
  }

  public int getMaxHttpConnections() {
    return maxHttpConnections;
  }

  public void setMaxHttpConnections(final int maxHttpConnections) {
    this.maxHttpConnections = maxHttpConnections;
  }

  public boolean isUseClientSideLoadBalancing() {
    return useClientSideLoadBalancing;
  }

  public void setUseClientSideLoadBalancing(final boolean useClientSideLoadBalancing) {
    this.useClientSideLoadBalancing = useClientSideLoadBalancing;
  }

  @Deprecated(since = "8.9", forRemoval = true)
  @DeprecatedConfigurationProperty(
      reason =
          "Only keeps the JSON format of earlier 8.9 and 8.10 patches. Removed in 8.11, which always"
              + " uses the application's ObjectMapper.",
      since = "8.9")
  public boolean isUseBareObjectMapper() {
    return useBareObjectMapper;
  }

  @Deprecated(since = "8.9", forRemoval = true)
  public void setUseBareObjectMapper(final boolean useBareObjectMapper) {
    this.useBareObjectMapper = useBareObjectMapper;
  }

  @Override
  public String toString() {
    return "CamundaClientProperties{"
        + "enabled="
        + enabled
        + ", mode="
        + mode
        + ", cloud="
        + cloud
        + ", auth="
        + auth
        + ", executionThreads="
        + executionThreads
        + ", messageTimeToLive="
        + messageTimeToLive
        + ", maxMessageSize="
        + maxMessageSize
        + ", maxMetadataSize="
        + maxMetadataSize
        + ", caCertificatePath='"
        + caCertificatePath
        + '\''
        + ", keepAlive="
        + keepAlive
        + ", connectTimeout="
        + connectTimeout
        + ", overrideAuthority='"
        + overrideAuthority
        + '\''
        + ", worker="
        + worker
        + ", preferRestOverGrpc="
        + preferRestOverGrpc
        + ", maxHttpConnections="
        + maxHttpConnections
        + ", useClientSideLoadBalancing="
        + useClientSideLoadBalancing
        + ", useBareObjectMapper="
        + useBareObjectMapper
        + ", grpcAddress="
        + grpcAddress
        + ", restAddress="
        + restAddress
        + ", deployment="
        + deployment
        + ", clusterVariables="
        + clusterVariables
        + ", tenantId='"
        + tenantId
        + '\''
        + ", requestTimeout="
        + requestTimeout
        + '}';
  }

  public enum ClientMode {
    selfManaged,
    saas
  }
}
