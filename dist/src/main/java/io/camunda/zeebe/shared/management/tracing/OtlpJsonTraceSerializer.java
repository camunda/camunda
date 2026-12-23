/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.shared.management.tracing;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.io.JsonStringEncoder;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.sdk.common.InstrumentationScopeInfo;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Serializes {@link SpanData} to standard OTLP/HTTP JSON ({@code ExportTraceServiceRequest}) and
 * streams per-node {@code resourceSpans} arrays straight into a support ZIP bundle without
 * intermediate re-parsing or full-cluster copies.
 *
 * <p>Sensitive attributes (URLs/paths/queries, HTTP/gRPC headers, SQL statements, exception
 * messages/stacktraces, user identifiers, process arguments, and credential/secret keys) across
 * resources, scopes, spans, events, and links as well as free-form {@code status.message} strings
 * are stripped during serialization so exported bundles remain safe to attach to support tickets.
 */
@NullMarked
public final class OtlpJsonTraceSerializer {

  static final byte[] OTLP_PREFIX = "{\"resourceSpans\":[".getBytes(StandardCharsets.UTF_8);
  static final byte[] OTLP_SUFFIX = "]}".getBytes(StandardCharsets.UTF_8);

  private static final JsonFactory JSON_FACTORY = new JsonFactory();
  private static final AttributeKey<String> SERVICE_INSTANCE_ID =
      AttributeKey.stringKey("service.instance.id");
  private static final byte[] EMPTY_ARRAY = "[]".getBytes(StandardCharsets.UTF_8);
  private static final byte[] EMPTY_FOOTER = "]}".getBytes(StandardCharsets.UTF_8);
  private static final byte[] SCOPE_SPANS_TAIL =
      ",\"scopeSpans\":[".getBytes(StandardCharsets.UTF_8);
  private static final byte[] SPANS_TAIL = ",\"spans\":[".getBytes(StandardCharsets.UTF_8);
  private static final byte[] SCHEMA_URL_PREFIX =
      "],\"schemaUrl\":\"".getBytes(StandardCharsets.UTF_8);

  /** Safety margin for outer brackets and separators around a span entry. */
  private static final int CLOSING_HEADROOM_BYTES = 16;

  private static final Set<String> SCRUBBED_ATTRIBUTE_KEYS =
      Set.of(
          "url.query",
          "url.full",
          "url.path",
          "url.fragment",
          "url.userinfo",
          "http.url",
          "http.target",
          "http.uri",
          "http.request.body",
          "http.response.body",
          "db.statement",
          "db.query.text",
          "db.user",
          "db.connection_string",
          "exception.message",
          "exception.stacktrace",
          "error.message",
          "process.command_line",
          "process.command_args");
  private static final List<String> SCRUBBED_ATTRIBUTE_PREFIXES =
      List.of(
          "http.request.header.",
          "http.response.header.",
          "rpc.grpc.request.metadata.",
          "rpc.grpc.response.metadata.",
          "rpc.request.metadata.",
          "rpc.response.metadata.",
          "db.query.parameter.",
          "db.operation.parameter.",
          "enduser.",
          "user.");
  private static final List<String> SCRUBBED_ATTRIBUTE_SUBSTRINGS =
      List.of(
          "password",
          "passwd",
          "secret",
          "token",
          "authorization",
          "cookie",
          "credential",
          "private_key",
          "privatekey",
          "api_key",
          "apikey",
          "access_key",
          "accesskey",
          "account_key",
          "accountkey",
          "connection_string",
          "connectionstring");

  private OtlpJsonTraceSerializer() {}

  /**
   * Serializes a node's spans as a raw UTF-8 JSON array of OTLP {@code ResourceSpans} objects,
   * accounting for resource and scope header bytes so the output never exceeds {@code maxBytes} and
   * is always syntactically valid JSON.
   */
  public static SerializedNodeSpans serializeResourceSpansArray(
      final List<SpanData> spans, final String memberId, final int maxBytes) {
    if (spans.isEmpty() || maxBytes < EMPTY_ARRAY.length) {
      return new SerializedNodeSpans(EMPTY_ARRAY, 0, !spans.isEmpty());
    }

    final Map<Resource, Map<InstrumentationScopeInfo, List<SpanData>>> grouped =
        new LinkedHashMap<>();
    for (final var span : spans) {
      grouped
          .computeIfAbsent(span.getResource(), ignored -> new LinkedHashMap<>())
          .computeIfAbsent(span.getInstrumentationScopeInfo(), ignored -> new ArrayList<>())
          .add(span);
    }

    final var out = new ByteArrayOutputStream(Math.min(maxBytes, 64 * 1024));
    final var resourceHeaderBuf = new ByteArrayOutputStream(512);
    final var scopeHeaderBuf = new ByteArrayOutputStream(256);
    final var spanScratch = new ByteArrayOutputStream(1024);
    int exported = 0;
    boolean truncated = false;
    boolean firstResource = true;

    try {
      out.write('[');

      outer:
      for (final var resourceEntry : grouped.entrySet()) {
        final var resource = resourceEntry.getKey();
        final var scopes = resourceEntry.getValue();
        final byte[] resourceHeader =
            serializeObjectPrefix(
                resourceHeaderBuf, gen -> writeResource(gen, resource, memberId), SCOPE_SPANS_TAIL);
        final byte[] resourceFooter = serializeFooter(resource.getSchemaUrl());
        boolean resourceOpened = false;
        boolean firstScope = true;

        for (final var scopeEntry : scopes.entrySet()) {
          final var scope = scopeEntry.getKey();
          final var scopeSpans = scopeEntry.getValue();
          final byte[] scopeHeader =
              serializeObjectPrefix(scopeHeaderBuf, gen -> writeScope(gen, scope), SPANS_TAIL);
          final byte[] scopeFooter = serializeFooter(scope.getSchemaUrl());
          boolean scopeOpened = false;
          boolean firstSpan = true;

          for (final var span : scopeSpans) {
            spanScratch.reset();
            try (final var spanGen = JSON_FACTORY.createGenerator(spanScratch, JsonEncoding.UTF8)) {
              writeSpan(spanGen, span);
            }

            final int needed =
                (!resourceOpened ? resourceHeader.length + (firstResource ? 0 : 1) : 0)
                    + (!scopeOpened ? scopeHeader.length + (firstScope ? 0 : 1) : 0)
                    + spanScratch.size()
                    + (firstSpan ? 0 : 1)
                    + scopeFooter.length
                    + resourceFooter.length
                    + CLOSING_HEADROOM_BYTES;

            if ((long) out.size() + needed > maxBytes) {
              truncated = true;
              if (scopeOpened) {
                out.write(scopeFooter);
              }
              if (resourceOpened) {
                out.write(resourceFooter);
              }
              break outer;
            }

            if (!resourceOpened) {
              if (!firstResource) {
                out.write(',');
              }
              out.write(resourceHeader);
              resourceOpened = true;
              firstResource = false;
            }
            if (!scopeOpened) {
              if (!firstScope) {
                out.write(',');
              }
              out.write(scopeHeader);
              scopeOpened = true;
              firstScope = false;
            }
            if (!firstSpan) {
              out.write(',');
            }
            spanScratch.writeTo(out);
            firstSpan = false;
            exported++;
          }

          if (scopeOpened) {
            out.write(scopeFooter);
          }
        }

        if (resourceOpened) {
          out.write(resourceFooter);
        }
      }

      out.write(']');
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to serialize spans to OTLP JSON", e);
    }

    return new SerializedNodeSpans(out.toByteArray(), exported, truncated);
  }

  /**
   * Validates that {@code arrayBytes} is a syntactically valid JSON array ({@code [...]}) without
   * allocating a DOM tree. Call before streaming peer payloads so malformed replies fail cleanly
   * per-node rather than corrupting the merged export mid-stream.
   */
  static void validateResourceSpansArray(final byte[] arrayBytes) {
    innerArraySlice(arrayBytes);
    try (final var parser = JSON_FACTORY.createParser(arrayBytes)) {
      if (parser.nextToken() != JsonToken.START_ARRAY) {
        throw new IllegalArgumentException("Expected JSON array of resourceSpans");
      }
      parser.skipChildren();
      if (parser.nextToken() != null) {
        throw new IllegalArgumentException("Unexpected trailing JSON content in resourceSpans");
      }
    } catch (final IOException e) {
      throw new IllegalArgumentException("Malformed JSON in resourceSpans array", e);
    }
  }

  /**
   * Writes the inner elements of a serialized {@code ResourceSpans} JSON array directly to {@code
   * out}, inserting a leading comma when {@code alreadyHasElements} is {@code true}. Returns
   * whether at least one element has been written so far.
   */
  public static boolean writeResourceSpansElements(
      final OutputStream out, final byte[] arrayBytes, final boolean alreadyHasElements)
      throws IOException {
    final var slice = innerArraySlice(arrayBytes);
    if (slice.length == 0) {
      return alreadyHasElements;
    }
    if (alreadyHasElements) {
      out.write(',');
    }
    out.write(arrayBytes, slice.offset, slice.length);
    return true;
  }

  private static byte[] serializeObjectPrefix(
      final ByteArrayOutputStream scratch, final JsonWriter contentWriter, final byte[] arrayTail)
      throws IOException {
    scratch.reset();
    try (final var gen = JSON_FACTORY.createGenerator(scratch, JsonEncoding.UTF8)) {
      gen.writeStartObject();
      contentWriter.write(gen);
      gen.writeEndObject();
    }
    // Strip trailing '}' and append the array field prefix so child entries stream directly.
    final byte[] full = scratch.toByteArray();
    final byte[] header = new byte[full.length - 1 + arrayTail.length];
    System.arraycopy(full, 0, header, 0, full.length - 1);
    System.arraycopy(arrayTail, 0, header, full.length - 1, arrayTail.length);
    return header;
  }

  private static byte[] serializeFooter(final @Nullable String schemaUrl) {
    if (schemaUrl == null || schemaUrl.isEmpty()) {
      return EMPTY_FOOTER;
    }
    final byte[] escaped = JsonStringEncoder.getInstance().quoteAsUTF8(schemaUrl);
    final byte[] footer = new byte[SCHEMA_URL_PREFIX.length + escaped.length + 2];
    System.arraycopy(SCHEMA_URL_PREFIX, 0, footer, 0, SCHEMA_URL_PREFIX.length);
    System.arraycopy(escaped, 0, footer, SCHEMA_URL_PREFIX.length, escaped.length);
    footer[footer.length - 2] = '"';
    footer[footer.length - 1] = '}';
    return footer;
  }

  private static ArraySlice innerArraySlice(final byte[] arrayBytes) {
    int start = 0;
    int end = arrayBytes.length;
    while (start < end && isAsciiWhitespace(arrayBytes[start])) {
      start++;
    }
    while (end > start && isAsciiWhitespace(arrayBytes[end - 1])) {
      end--;
    }
    if (end - start < 2 || arrayBytes[start] != '[' || arrayBytes[end - 1] != ']') {
      throw new IllegalArgumentException("Expected JSON array of resourceSpans");
    }
    start++;
    end--;
    while (start < end && isAsciiWhitespace(arrayBytes[start])) {
      start++;
    }
    while (end > start && isAsciiWhitespace(arrayBytes[end - 1])) {
      end--;
    }
    return new ArraySlice(start, end - start);
  }

  private static boolean isAsciiWhitespace(final byte b) {
    return b == ' ' || b == '\n' || b == '\r' || b == '\t';
  }

  private static void writeResource(
      final JsonGenerator gen, final Resource resource, final String memberId) throws IOException {
    gen.writeObjectFieldStart("resource");
    gen.writeArrayFieldStart("attributes");
    writeAttributesEntries(gen, resource.getAttributes());
    if (!memberId.isBlank() && resource.getAttributes().get(SERVICE_INSTANCE_ID) == null) {
      gen.writeStartObject();
      gen.writeStringField("key", SERVICE_INSTANCE_ID.getKey());
      gen.writeObjectFieldStart("value");
      gen.writeStringField("stringValue", memberId);
      gen.writeEndObject();
      gen.writeEndObject();
    }
    gen.writeEndArray();
    gen.writeEndObject();
  }

  private static void writeScope(final JsonGenerator gen, final InstrumentationScopeInfo scope)
      throws IOException {
    gen.writeObjectFieldStart("scope");
    gen.writeStringField("name", scope.getName());
    if (scope.getVersion() != null && !scope.getVersion().isEmpty()) {
      gen.writeStringField("version", scope.getVersion());
    }
    writeAttributesField(gen, scope.getAttributes());
    gen.writeEndObject();
  }

  private static void writeSpan(final JsonGenerator gen, final SpanData span) throws IOException {
    final var ctx = span.getSpanContext();
    final var parent = span.getParentSpanContext();

    gen.writeStartObject();
    gen.writeStringField("traceId", ctx.getTraceId());
    gen.writeStringField("spanId", ctx.getSpanId());

    final var traceState = formatTraceState(ctx.getTraceState());
    if (!traceState.isEmpty()) {
      gen.writeStringField("traceState", traceState);
    }
    if (parent.isValid()) {
      gen.writeStringField("parentSpanId", parent.getSpanId());
    }
    gen.writeNumberField("flags", encodeSpanFlags(ctx.getTraceFlags().asByte(), parent.isRemote()));
    gen.writeStringField("name", span.getName());
    gen.writeNumberField("kind", toProtoSpanKind(span.getKind()));
    gen.writeStringField("startTimeUnixNano", Long.toUnsignedString(span.getStartEpochNanos()));
    gen.writeStringField("endTimeUnixNano", Long.toUnsignedString(span.getEndEpochNanos()));

    writeAttributesField(gen, span.getAttributes());
    final int droppedAttributes = span.getTotalAttributeCount() - span.getAttributes().size();
    if (droppedAttributes > 0) {
      gen.writeNumberField("droppedAttributesCount", droppedAttributes);
    }

    if (!span.getEvents().isEmpty()) {
      gen.writeArrayFieldStart("events");
      for (final var event : span.getEvents()) {
        writeEvent(gen, event);
      }
      gen.writeEndArray();
    }
    final int droppedEvents = span.getTotalRecordedEvents() - span.getEvents().size();
    if (droppedEvents > 0) {
      gen.writeNumberField("droppedEventsCount", droppedEvents);
    }

    if (!span.getLinks().isEmpty()) {
      gen.writeArrayFieldStart("links");
      for (final var link : span.getLinks()) {
        writeLink(gen, link);
      }
      gen.writeEndArray();
    }
    final int droppedLinks = span.getTotalRecordedLinks() - span.getLinks().size();
    if (droppedLinks > 0) {
      gen.writeNumberField("droppedLinksCount", droppedLinks);
    }

    // Omit status.message because broker errors and framework exceptions can contain customer
    // identifiers or payloads; status.code, exception.type, camunda.error.code, and
    // camunda.rejection.type carry the structured diagnostic signal instead.
    gen.writeObjectFieldStart("status");
    gen.writeNumberField("code", toProtoStatusCode(span.getStatus().getStatusCode()));
    gen.writeEndObject();

    gen.writeEndObject();
  }

  private static void writeEvent(final JsonGenerator gen, final EventData event)
      throws IOException {
    gen.writeStartObject();
    gen.writeStringField("timeUnixNano", Long.toUnsignedString(event.getEpochNanos()));
    gen.writeStringField("name", event.getName());
    writeAttributesField(gen, event.getAttributes());
    final int dropped = event.getTotalAttributeCount() - event.getAttributes().size();
    if (dropped > 0) {
      gen.writeNumberField("droppedAttributesCount", dropped);
    }
    gen.writeEndObject();
  }

  private static void writeLink(final JsonGenerator gen, final LinkData link) throws IOException {
    final var ctx = link.getSpanContext();
    gen.writeStartObject();
    gen.writeStringField("traceId", ctx.getTraceId());
    gen.writeStringField("spanId", ctx.getSpanId());
    final var traceState = formatTraceState(ctx.getTraceState());
    if (!traceState.isEmpty()) {
      gen.writeStringField("traceState", traceState);
    }
    writeAttributesField(gen, link.getAttributes());
    final int dropped = link.getTotalAttributeCount() - link.getAttributes().size();
    if (dropped > 0) {
      gen.writeNumberField("droppedAttributesCount", dropped);
    }
    gen.writeNumberField("flags", encodeSpanFlags(ctx.getTraceFlags().asByte(), ctx.isRemote()));
    gen.writeEndObject();
  }

  private static void writeAttributesField(final JsonGenerator gen, final Attributes attributes)
      throws IOException {
    if (!attributes.isEmpty()) {
      gen.writeArrayFieldStart("attributes");
      writeAttributesEntries(gen, attributes);
      gen.writeEndArray();
    }
  }

  private static void writeAttributesEntries(final JsonGenerator gen, final Attributes attributes)
      throws IOException {
    for (final var entry : attributes.asMap().entrySet()) {
      final var key = entry.getKey();
      if (isScrubbed(key.getKey())) {
        continue;
      }
      gen.writeStartObject();
      gen.writeStringField("key", key.getKey());
      gen.writeFieldName("value");
      writeAnyValue(gen, key, entry.getValue());
      gen.writeEndObject();
    }
  }

  @SuppressWarnings("unchecked")
  private static void writeAnyValue(
      final JsonGenerator gen, final AttributeKey<?> key, final Object value) throws IOException {
    gen.writeStartObject();
    switch (key.getType()) {
      case STRING -> gen.writeStringField("stringValue", (String) value);
      case BOOLEAN -> gen.writeBooleanField("boolValue", (Boolean) value);
      case LONG -> gen.writeStringField("intValue", Long.toString((Long) value));
      case DOUBLE -> writeDoubleField(gen, (Double) value);
      case STRING_ARRAY ->
          writeArrayValue(
              gen, (List<String>) value, (g, s) -> g.writeStringField("stringValue", s));
      case BOOLEAN_ARRAY ->
          writeArrayValue(
              gen, (List<Boolean>) value, (g, b) -> g.writeBooleanField("boolValue", b));
      case LONG_ARRAY ->
          writeArrayValue(
              gen, (List<Long>) value, (g, l) -> g.writeStringField("intValue", Long.toString(l)));
      case DOUBLE_ARRAY ->
          writeArrayValue(gen, (List<Double>) value, OtlpJsonTraceSerializer::writeDoubleField);
      default -> gen.writeStringField("stringValue", String.valueOf(value));
    }
    gen.writeEndObject();
  }

  private static <T> void writeArrayValue(
      final JsonGenerator gen, final List<T> items, final ElementWriter<T> elementWriter)
      throws IOException {
    gen.writeObjectFieldStart("arrayValue");
    gen.writeArrayFieldStart("values");
    for (final var item : items) {
      gen.writeStartObject();
      if (item != null) {
        elementWriter.write(gen, item);
      }
      gen.writeEndObject();
    }
    gen.writeEndArray();
    gen.writeEndObject();
  }

  private static void writeDoubleField(final JsonGenerator gen, final double value)
      throws IOException {
    if (Double.isFinite(value)) {
      gen.writeNumberField("doubleValue", value);
    } else {
      gen.writeStringField("doubleValue", Double.toString(value));
    }
  }

  private static boolean isScrubbed(final String key) {
    final var normalized = key.toLowerCase(Locale.ROOT).replace('-', '_');
    if (SCRUBBED_ATTRIBUTE_KEYS.contains(normalized)) {
      return true;
    }
    for (final var prefix : SCRUBBED_ATTRIBUTE_PREFIXES) {
      if (normalized.startsWith(prefix)) {
        return true;
      }
    }
    for (final var token : SCRUBBED_ATTRIBUTE_SUBSTRINGS) {
      if (normalized.contains(token)) {
        return true;
      }
    }
    return false;
  }

  private static String formatTraceState(final TraceState traceState) {
    if (traceState.isEmpty()) {
      return "";
    }
    final var sb = new StringBuilder();
    traceState.forEach(
        (k, v) -> {
          if (!sb.isEmpty()) {
            sb.append(',');
          }
          sb.append(k).append('=').append(v);
        });
    return sb.toString();
  }

  private static int encodeSpanFlags(final byte traceFlagsByte, final boolean isRemote) {
    // OTLP TraceFlags: lower 8 bits are W3C trace flags; bit 8 = has_is_remote; bit 9 = is_remote.
    return (traceFlagsByte & 0xFF) | 0x100 | (isRemote ? 0x200 : 0);
  }

  private static int toProtoSpanKind(final SpanKind kind) {
    return switch (kind) {
      case INTERNAL -> 1;
      case SERVER -> 2;
      case CLIENT -> 3;
      case PRODUCER -> 4;
      case CONSUMER -> 5;
    };
  }

  private static int toProtoStatusCode(final StatusCode statusCode) {
    return switch (statusCode) {
      case UNSET -> 0;
      case OK -> 1;
      case ERROR -> 2;
    };
  }

  @FunctionalInterface
  private interface JsonWriter {
    void write(JsonGenerator gen) throws IOException;
  }

  @FunctionalInterface
  private interface ElementWriter<T> {
    void write(JsonGenerator gen, T value) throws IOException;
  }

  private record ArraySlice(int offset, int length) {}

  public record SerializedNodeSpans(
      byte[] resourceSpansArrayJson, int exportedSpans, boolean truncated) {}
}
