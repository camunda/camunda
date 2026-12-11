/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mcp.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * MCP-specific user task search query that hides the {@code includeVariables} field from the MCP
 * JSON schema while keeping the underlying mapping code intact.
 */
// TODO: expose includeVariables once camunda/camunda#72353 serves it, and decide the size limits
// for agents first
@JsonIgnoreProperties("includeVariables")
public interface McpUserTaskSearchQuery {}
