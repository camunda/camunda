/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.deser.std.StdScalarDeserializer;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Isolated Jackson JSON codec for {@link HistoryManifest} and {@link SnapshotManifest}.
 *
 * <p>Uses boxed internal DTOs with strict scalar typing so omitted, {@code null}, fractional, or
 * quoted required numeric fields, numbers or booleans in string fields, and empty strings in
 * non-string fields fail explicitly instead of silently coercing or defaulting to {@code 0}, while
 * still ignoring additive unknown JSON properties for forward compatibility.
 */
public final class ManifestCodec {

  /** Read one extra byte to distinguish an oversized manifest from one exactly at the limit. */
  public static final int MAX_JSON_BYTES = 16 * 1024 * 1024;

  private static final ObjectMapper MAPPER =
      JsonMapper.builder()
          .addModule(
              new JavaTimeModule()
                  .addDeserializer(Instant.class, new IsoStringInstantDeserializer()))
          .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
          .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
          .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
          // ALLOW_COERCION_OF_SCALARS neither covers number/boolean -> String coercion nor stops
          // "" from silently becoming an absent UUID
          .withCoercionConfigDefaults(
              config -> config.setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail))
          .withCoercionConfig(
              LogicalType.Textual,
              config ->
                  config
                      .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                      .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                      .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
          .build();

  private ManifestCodec() {}

  static byte[] writeHistory(final HistoryManifest manifest) {
    final var dto =
        switch (manifest) {
          case HistoryManifest.Root root ->
              new HistoryDto(
                  root.historyId(), root.partitionId(), null, null, null, root.createdAt());
          case HistoryManifest.Fork fork ->
              new HistoryDto(
                  fork.historyId(),
                  fork.partitionId(),
                  fork.parentHistoryId(),
                  fork.forkIndex(),
                  fork.forkPosition(),
                  fork.createdAt());
        };
    return writeJson(dto, "HistoryManifest");
  }

  static HistoryManifest readHistory(final byte[] json) throws IOException {
    final var dto = readObject(json, HistoryDto.class, "HistoryManifest");
    final var historyId = requireField(dto.historyId(), "historyId");
    final int partitionId = requireField(dto.partitionId(), "partitionId");
    final var createdAt = requireField(dto.createdAt(), "createdAt");
    final var parentHistoryId = dto.parentHistoryId();
    final var forkIndex = dto.forkIndex();
    final var forkPosition = dto.forkPosition();
    try {
      if (parentHistoryId == null && forkIndex == null && forkPosition == null) {
        return new HistoryManifest.Root(historyId, partitionId, createdAt);
      }
      if (parentHistoryId == null || forkIndex == null || forkPosition == null) {
        throw new IOException(
            "HistoryManifest parentHistoryId, forkIndex and forkPosition must all be set or all be"
                + " null");
      }
      return new HistoryManifest.Fork(
          historyId, partitionId, parentHistoryId, forkIndex, forkPosition, createdAt);
    } catch (final IllegalArgumentException e) {
      throw new IOException("Invalid HistoryManifest: " + e.getMessage(), e);
    }
  }

  static byte[] writeSnapshot(final SnapshotManifest manifest) {
    final var files = new ArrayList<@Nullable FileEntryDto>(manifest.files().size());
    for (final var file : manifest.files()) {
      files.add(new FileEntryDto(file.name(), file.size()));
    }
    final var dto =
        new SnapshotDto(
            manifest.snapshotId(),
            manifest.index(),
            manifest.term(),
            manifest.processedPosition(),
            manifest.minExportedPosition(),
            manifest.maxExportedPosition(),
            manifest.lastFollowupEventPosition(),
            manifest.historyId().orElse(null),
            manifest.uploadedAt(),
            files);
    return writeJson(dto, "SnapshotManifest");
  }

  static SnapshotManifest readSnapshot(final byte[] json) throws IOException {
    final var dto = readObject(json, SnapshotDto.class, "SnapshotManifest");
    final var snapshotId = requireField(dto.snapshotId(), "snapshotId");
    final long index = requireField(dto.index(), "index");
    final long term = requireField(dto.term(), "term");
    final long processedPosition = requireField(dto.processedPosition(), "processedPosition");
    final long minExportedPosition = requireField(dto.minExportedPosition(), "minExportedPosition");
    final long maxExportedPosition = requireField(dto.maxExportedPosition(), "maxExportedPosition");
    final long lastFollowupEventPosition =
        requireField(dto.lastFollowupEventPosition(), "lastFollowupEventPosition");
    final var uploadedAt = requireField(dto.uploadedAt(), "uploadedAt");
    final var rawFiles = requireField(dto.files(), "files");
    try {
      final var files = new ArrayList<SnapshotManifest.FileEntry>(rawFiles.size());
      for (final var file : rawFiles) {
        if (file == null) {
          throw new IOException("SnapshotManifest files must not contain null entries");
        }
        files.add(
            new SnapshotManifest.FileEntry(
                requireField(file.name(), "files[].name"),
                requireField(file.size(), "files[].size")));
      }
      return new SnapshotManifest(
          snapshotId,
          index,
          term,
          processedPosition,
          minExportedPosition,
          maxExportedPosition,
          lastFollowupEventPosition,
          Optional.ofNullable(dto.historyId()),
          uploadedAt,
          files);
    } catch (final IllegalArgumentException e) {
      throw new IOException("Invalid SnapshotManifest: " + e.getMessage(), e);
    }
  }

  private static <T> T readObject(final byte[] json, final Class<T> type, final String label)
      throws IOException {
    if (json.length > MAX_JSON_BYTES) {
      throw new IOException(label + " exceeds maximum size: " + json.length);
    }
    final @Nullable T dto;
    try {
      dto = MAPPER.readValue(json, type);
    } catch (final IOException e) {
      // Jackson exceptions can quote input values, even when source locations are redacted.
      throw new IOException(
          "Invalid " + label + " JSON (" + json.length + " bytes)" + errorLocation(e));
    }
    if (dto == null) {
      throw new IOException(label + " JSON must be an object, not null");
    }
    return dto;
  }

  private static String errorLocation(final IOException error) {
    final var location = new StringBuilder();
    if (error instanceof JsonMappingException mapping && !mapping.getPath().isEmpty()) {
      location.append(" at $");
      for (final var ref : mapping.getPath()) {
        if (ref.getFieldName() != null) {
          location.append('.').append(ref.getFieldName());
        } else {
          location.append('[').append(ref.getIndex()).append(']');
        }
      }
    }
    if (error instanceof JsonProcessingException processing && processing.getLocation() != null) {
      location.append(" (").append(processing.getLocation().offsetDescription()).append(')');
    }
    return location.toString();
  }

  private static byte[] writeJson(final Object value, final String label) {
    final var output = new ManifestOutputStream();
    try {
      MAPPER.writeValue(output, value);
      return output.bytes.toByteArray();
    } catch (final ManifestTooLargeException e) {
      throw new IllegalStateException(
          label + " exceeds maximum size of " + MAX_JSON_BYTES + " bytes", e);
    } catch (final IOException e) {
      throw new IllegalStateException("Failed to serialize " + label, e);
    }
  }

  private static <T> T requireField(final @Nullable T value, final String fieldName)
      throws IOException {
    if (value == null) {
      throw new IOException("Missing required manifest field: " + fieldName);
    }
    return value;
  }

  private static final class ManifestTooLargeException extends IOException {}

  private static final class ManifestOutputStream extends OutputStream {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    @Override
    public void write(final int value) throws IOException {
      checkLength(1);
      bytes.write(value);
    }

    @Override
    public void write(final byte[] buffer, final int offset, final int length) throws IOException {
      checkLength(length);
      bytes.write(buffer, offset, length);
    }

    private void checkLength(final int length) throws ManifestTooLargeException {
      if (length > MAX_JSON_BYTES - bytes.size()) {
        throw new ManifestTooLargeException();
      }
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  private record HistoryDto(
      @Nullable UUID historyId,
      @Nullable Integer partitionId,
      @Nullable UUID parentHistoryId,
      @Nullable Long forkIndex,
      @Nullable Long forkPosition,
      @Nullable Instant createdAt) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  private record SnapshotDto(
      @Nullable String snapshotId,
      @Nullable Long index,
      @Nullable Long term,
      @Nullable Long processedPosition,
      @Nullable Long minExportedPosition,
      @Nullable Long maxExportedPosition,
      @Nullable Long lastFollowupEventPosition,
      @JsonInclude(Include.NON_NULL) @Nullable UUID historyId,
      @Nullable Instant uploadedAt,
      @Nullable List<@Nullable FileEntryDto> files) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  private record FileEntryDto(@Nullable String name, @Nullable Long size) {}

  /**
   * JavaTimeModule otherwise accepts numeric and quoted epoch-second values, which ALLOW_COERCION
   * does not cover.
   */
  private static final class IsoStringInstantDeserializer extends StdScalarDeserializer<Instant> {
    IsoStringInstantDeserializer() {
      super(Instant.class);
    }

    @Override
    public Instant deserialize(final JsonParser parser, final DeserializationContext context)
        throws IOException {
      if (!parser.hasToken(JsonToken.VALUE_STRING)) {
        return (Instant) context.handleUnexpectedToken(Instant.class, parser);
      }
      try {
        return Instant.parse(parser.getText());
      } catch (final DateTimeParseException e) {
        throw JsonMappingException.from(parser, "Expected ISO-8601 UTC timestamp");
      }
    }
  }
}
