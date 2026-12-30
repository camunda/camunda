/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth.requiredpermissions;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.Yaml;

/**
 * Reads every operation of the v2 REST API from the spec on the classpath (the gateway-protocol
 * jar), starting at {@code /v2/rest-api.yaml} and following each path's {@code $ref}, together with
 * its {@code x-required-permissions}, its {@code x-permission-enforcement} and whether its request
 * body is {@code multipart/form-data}.
 */
final class RequiredPermissionsSpec {

  static final String MULTIPART = "multipart/form-data";

  private static final Set<String> HTTP_METHODS =
      Set.of("get", "put", "post", "delete", "patch", "head", "options");

  private static Map<String, SpecOperation> operations;

  private RequiredPermissionsSpec() {}

  static synchronized Map<String, SpecOperation> operations() {
    if (operations == null) {
      operations = load();
    }
    return operations;
  }

  static SpecOperation operation(final String operationId) {
    final var operation = operations().get(operationId);
    if (operation == null) {
      throw new IllegalArgumentException("operation not in the spec: " + operationId);
    }
    return operation;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, SpecOperation> load() {
    final Map<String, Map<String, Object>> files = new HashMap<>();
    final var root = loadFile("rest-api.yaml");
    final var paths = (Map<String, Map<String, Object>>) root.get("paths");
    final Map<String, SpecOperation> result = new LinkedHashMap<>();
    for (final var entry : paths.entrySet()) {
      final var pathItem = resolve(entry.getValue(), files);
      for (final var methodEntry : pathItem.entrySet()) {
        if (!HTTP_METHODS.contains(methodEntry.getKey())) {
          continue;
        }
        final var op = (Map<String, Object>) methodEntry.getValue();
        final var operationId = (String) op.get("operationId");
        final var previous =
            result.put(
                operationId,
                new SpecOperation(
                    operationId,
                    methodEntry.getKey().toUpperCase(),
                    entry.getKey(),
                    parseRequirements(op.get("x-required-permissions")),
                    isDynamic(op.get("x-required-permissions")),
                    "filter".equals(op.get("x-permission-enforcement")),
                    isMultipart(op.get("requestBody"))));
        if (previous != null) {
          throw new IllegalStateException("duplicate operationId in the spec: " + operationId);
        }
      }
    }
    return result;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> resolve(
      final Map<String, Object> pathItem, final Map<String, Map<String, Object>> files) {
    final var ref = (String) pathItem.get("$ref");
    if (ref == null) {
      return pathItem;
    }
    final var hash = ref.indexOf('#');
    final var file =
        files.computeIfAbsent(ref.substring(0, hash), RequiredPermissionsSpec::loadFile);
    Object node = file;
    for (final var token : ref.substring(hash + 2).split("/")) {
      final var key =
          URLDecoder.decode(token, StandardCharsets.UTF_8).replace("~1", "/").replace("~0", "~");
      node = ((Map<String, Object>) node).get(key);
    }
    return (Map<String, Object>) node;
  }

  private static Map<String, Object> loadFile(final String name) {
    try (final InputStream in = RequiredPermissionsSpec.class.getResourceAsStream("/v2/" + name)) {
      if (in == null) {
        throw new IllegalStateException("spec file not on the classpath: /v2/" + name);
      }
      return new Yaml().load(in);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** AND of anyOf: every inner list must be satisfied by at least one of its pairs. */
  @SuppressWarnings("unchecked")
  private static List<List<Pair>> parseRequirements(final Object declared) {
    final List<List<Pair>> requirements = new ArrayList<>();
    if (declared == null) {
      return requirements;
    }
    for (final var entry : (List<Map<String, Object>>) declared) {
      if (entry.containsKey("anyOf")) {
        requirements.add(
            ((List<Map<String, Object>>) entry.get("anyOf")).stream().map(Pair::of).toList());
      } else if (entry.containsKey("resourceType")) {
        requirements.add(List.of(Pair.of(entry)));
      }
    }
    return requirements;
  }

  @SuppressWarnings("unchecked")
  private static boolean isDynamic(final Object declared) {
    return declared != null
        && ((List<Map<String, Object>>) declared)
            .stream().anyMatch(e -> Boolean.TRUE.equals(e.get("dynamic")));
  }

  private static boolean isMultipart(final Object requestBody) {
    return requestBody instanceof final Map<?, ?> body
        && body.get("content") instanceof final Map<?, ?> content
        && content.containsKey(MULTIPART);
  }

  record SpecOperation(
      String operationId,
      String method,
      String path,
      List<List<Pair>> requirements,
      boolean dynamic,
      boolean filter,
      boolean multipart) {}

  /** One {@code RESOURCE_TYPE:PERMISSION_TYPE} pair, as the spec and the recorder spell it. */
  record Pair(String resourceType, String permissionType) {

    static Pair of(final Map<String, Object> entry) {
      return new Pair((String) entry.get("resourceType"), (String) entry.get("permissionType"));
    }

    @Override
    public String toString() {
      return resourceType + ":" + permissionType;
    }
  }
}
