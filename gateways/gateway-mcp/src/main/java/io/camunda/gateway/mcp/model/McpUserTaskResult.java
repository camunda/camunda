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
 * MCP-specific user task result that leaves the {@code variables} field out of the tool results
 * (search and get), because the {@code includeVariables} request field is not exposed to MCP tools.
 */
// TODO: expose variables with includeVariables, and decide the size limits for agents first
// (camunda/camunda#73262)
@JsonIgnoreProperties("variables")
public interface McpUserTaskResult {}
