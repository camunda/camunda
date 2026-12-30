/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth.requiredpermissions;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.it.auth.requiredpermissions.RequiredPermissionsSpec.SpecOperation;
import io.camunda.it.auth.requiredpermissions.seeds.DriftContext;
import io.camunda.it.auth.requiredpermissions.seeds.Seeds;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.Yaml;

/**
 * The two lists the drift guard works from:
 *
 * <ul>
 *   <li>{@link #RECIPES}: per operationId, how to call it. Read from {@code
 *       required-permissions-drift/operations/<operationId>.yaml}. The drift IT derives its cases
 *       (permission is enough, permission is required) from the spec, so a recipe says nothing
 *       about permissions.
 *   <li>{@link #exclusions()}: operations the IT can't call, each with a reason, read from {@code
 *       required-permissions-drift/exclusions.txt}.
 * </ul>
 *
 * <p>A recipe has one key, {@code request}, with {@code method}, {@code path} and an optional
 * {@code body} (YAML, sent as JSON). Path and body may use placeholders:
 *
 * <ul>
 *   <li>{@code {uuid}}: a new random UUID on every call, for names that must be unique;
 *   <li>{@code {<seed>.<field>}}: a field of test data created once per run by one of the {@link
 *       Seeds#ALL} and shared by every case, for example {@code {admin.username}};
 *   <li>{@code {fresh.<seed>.<field>}}: the same, but created again for every case, for calls that
 *       use the data up (delete, cancel, complete). Within one case, every {@code fresh.<seed>} is
 *       the same entity.
 * </ul>
 *
 * <p>{@link RequiredPermissionsDriftCoverageIT} fails if a spec operation is in neither list, or if
 * an entry names an operation the spec no longer has.
 */
final class RequiredPermissionsDriftRecipes {

  static final String OPERATIONS_RESOURCE = "/required-permissions-drift/operations";
  static final String EXCLUSIONS_RESOURCE = "/required-permissions-drift/exclusions.txt";
  static final String RECIPE_SUFFIX = ".yaml";

  /** Spec paths are relative to the server URL, which ends in {@code /v2}. */
  static final String API_PREFIX = "/v2";

  static final Map<String, Recipe> RECIPES;

  private static final Pattern PLACEHOLDER =
      Pattern.compile("\\{(fresh\\.)?([A-Za-z]+)(?:\\.([A-Za-z]+))?}");
  private static final Set<String> RECIPE_KEYS = Set.of("request");
  private static final Set<String> REQUEST_KEYS = Set.of("method", "path", "body");
  private static final ObjectMapper JSON = new ObjectMapper();

  static {
    // After the constants above: loading uses them.
    RECIPES = loadRecipes();
  }

  private RequiredPermissionsDriftRecipes() {}

  // ---------------------------------------------------------------- recipes

  private static Map<String, Recipe> loadRecipes() {
    final Map<String, Recipe> recipes = new TreeMap<>();
    try (final Stream<Path> files = Files.list(operationsFolder())) {
      files
          .filter(Files::isRegularFile)
          .forEach(
              file -> {
                final var name = file.getFileName().toString();
                if (!name.endsWith(RECIPE_SUFFIX)) {
                  throw new IllegalStateException(
                      OPERATIONS_RESOURCE + "/" + name + ": recipes must be <operationId>.yaml");
                }
                final var operationId = name.substring(0, name.length() - RECIPE_SUFFIX.length());
                recipes.put(operationId, readRecipe(operationId, file));
              });
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    return Collections.unmodifiableMap(recipes);
  }

  private static Path operationsFolder() {
    final var url = RequiredPermissionsDriftRecipes.class.getResource(OPERATIONS_RESOURCE);
    if (url == null) {
      throw new IllegalStateException("missing test resource folder " + OPERATIONS_RESOURCE);
    }
    try {
      return Path.of(url.toURI());
    } catch (final URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  @SuppressWarnings("unchecked")
  private static Recipe readRecipe(final String operationId, final Path file) {
    final var where = OPERATIONS_RESOURCE + "/" + operationId + RECIPE_SUFFIX;
    if (!Files.isRegularFile(file)) {
      throw new IllegalStateException(where + ": missing");
    }
    final Map<String, Object> recipe;
    try (final InputStream in = Files.newInputStream(file)) {
      recipe = new Yaml().load(in);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    requireOnlyKeys(where, recipe, RECIPE_KEYS);
    if (!(recipe.get("request") instanceof final Map<?, ?> rawRequest)) {
      throw new IllegalStateException(where + ": 'request' is missing or not a map");
    }
    final var request = (Map<String, Object>) rawRequest;
    requireOnlyKeys(where + " request", request, REQUEST_KEYS);
    final var method = requireString(where, request, "method").toUpperCase();
    final var path = requireString(where, request, "path");
    requireSpecOperation(where, operationId, method, path);
    final var body = request.containsKey("body") ? toJson(where, request.get("body")) : null;
    requireKnownSeeds(where, path);
    if (body != null) {
      requireKnownSeeds(where, body);
    }
    return ctx -> {
      final Map<String, Map<String, String>> fresh = new HashMap<>();
      return new Request(
          method,
          fill(where, path, ctx, fresh),
          body == null ? null : fill(where, body, ctx, fresh));
    };
  }

  /**
   * Fails unless the file is named after a spec operation and calls that operation's method and
   * path. Otherwise a recipe could call another endpoint that needs the same permission, and the
   * drift IT would report the named operation as checked.
   */
  private static void requireSpecOperation(
      final String where, final String operationId, final String method, final String path) {
    final var operation = RequiredPermissionsSpec.operations().get(operationId);
    if (operation == null) {
      throw new IllegalStateException(
          where
              + ": the spec has no operation '"
              + operationId
              + "', name the file after the operationId it calls");
    }
    if (!operation.method().equals(method) || !pathPattern(operation).matcher(path).matches()) {
      throw new IllegalStateException(
          where
              + ": calls "
              + method
              + " "
              + path
              + ", but "
              + operationId
              + " is "
              + operation.method()
              + " "
              + API_PREFIX
              + operation.path());
    }
  }

  /**
   * The spec path under {@link #API_PREFIX}: fixed segments as written, each {@code {param}} any
   * one segment (a placeholder or a literal value), then an optional query string.
   */
  static Pattern pathPattern(final SpecOperation operation) {
    final var regex = new StringBuilder(Pattern.quote(API_PREFIX));
    for (final var segment : operation.path().substring(1).split("/", -1)) {
      regex.append('/').append(segment.matches("\\{[^/}]+}") ? "[^/?]+" : Pattern.quote(segment));
    }
    return Pattern.compile(regex + "(\\?.*)?");
  }

  private static void requireOnlyKeys(
      final String where, final @Nullable Map<String, Object> map, final Set<String> allowed) {
    if (map == null) {
      throw new IllegalStateException(where + ": empty");
    }
    for (final var key : map.keySet()) {
      if (!allowed.contains(key)) {
        throw new IllegalStateException(
            where + ": unknown key '" + key + "', allowed keys are " + allowed);
      }
    }
  }

  private static String requireString(
      final String where, final Map<String, Object> request, final String key) {
    if (!(request.get(key) instanceof final String value) || value.isBlank()) {
      throw new IllegalStateException(where + ": request." + key + " is missing");
    }
    return value;
  }

  private static String toJson(final String where, final Object body) {
    try {
      return JSON.writeValueAsString(body);
    } catch (final JsonProcessingException e) {
      throw new IllegalStateException(where + ": body can't be written as JSON", e);
    }
  }

  /** Fails at load time, so a typo in a seed name shows up before any broker starts. */
  private static void requireKnownSeeds(final String where, final String text) {
    final Matcher matcher = PLACEHOLDER.matcher(text);
    while (matcher.find()) {
      final var isFresh = matcher.group(1) != null;
      final var name = matcher.group(2);
      final var field = matcher.group(3);
      if (field == null && (isFresh || !name.equals("uuid"))) {
        throw new IllegalStateException(
            where
                + ": unknown placeholder "
                + matcher.group()
                + ", use {uuid}, {<seed>.<field>} or {fresh.<seed>.<field>}");
      }
      if (field != null && !Seeds.ALL.containsKey(name)) {
        throw new IllegalStateException(
            where
                + ": unknown seed '"
                + name
                + "' in {"
                + name
                + "."
                + field
                + "}, known seeds are "
                + new TreeMap<>(Seeds.ALL).keySet());
      }
    }
  }

  private static String fill(
      final String where,
      final String text,
      final DriftContext ctx,
      final Map<String, Map<String, String>> fresh) {
    final Matcher matcher = PLACEHOLDER.matcher(text);
    final var result = new StringBuilder();
    while (matcher.find()) {
      final var isFresh = matcher.group(1) != null;
      final var name = matcher.group(2);
      final var field = matcher.group(3);
      final String value;
      if (field == null) {
        value = UUID.randomUUID().toString();
      } else {
        final var fields =
            isFresh
                ? fresh.computeIfAbsent(name, n -> Seeds.ALL.get(n).apply(ctx))
                : ctx.seed(name, () -> Seeds.ALL.get(name).apply(ctx));
        value = fields.get(field);
        if (value == null) {
          throw new IllegalStateException(
              where
                  + ": seed '"
                  + name
                  + "' has no field '"
                  + field
                  + "', it has "
                  + fields.keySet());
        }
      }
      matcher.appendReplacement(result, Matcher.quoteReplacement(value));
    }
    matcher.appendTail(result);
    return result.toString();
  }

  // ---------------------------------------------------------------- exclusions

  /** operationId → reason. Blank lines and lines starting with {@code #} are ignored. */
  static Map<String, String> exclusions() {
    final Map<String, String> exclusions = new LinkedHashMap<>();
    try (final var in =
            RequiredPermissionsDriftRecipes.class.getResourceAsStream(EXCLUSIONS_RESOURCE);
        final var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      String line;
      int number = 0;
      while ((line = reader.readLine()) != null) {
        number++;
        line = line.strip();
        if (line.isEmpty() || line.startsWith("#")) {
          continue;
        }
        final var colon = line.indexOf(':');
        final var operationId = colon < 0 ? line : line.substring(0, colon).strip();
        final var reason = colon < 0 ? "" : line.substring(colon + 1).strip();
        if (reason.isEmpty()) {
          throw new IllegalStateException(
              EXCLUSIONS_RESOURCE
                  + ":"
                  + number
                  + ": exclusion of '"
                  + operationId
                  + "' has no reason. Write it as 'operationId: why the drift IT can't call it'");
        }
        if (exclusions.put(operationId, reason) != null) {
          throw new IllegalStateException(
              EXCLUSIONS_RESOURCE + ":" + number + ": '" + operationId + "' is listed twice");
        }
      }
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    return exclusions;
  }

  // ---------------------------------------------------------------- types

  @FunctionalInterface
  interface Recipe {
    /** Creates whatever the call needs and returns the request to send. */
    Request prepare(DriftContext ctx);
  }

  record Request(String method, String path, @Nullable String body) {
    static Request get(final String path) {
      return new Request("GET", path, null);
    }
  }
}
