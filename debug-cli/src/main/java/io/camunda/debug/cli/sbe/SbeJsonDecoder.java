/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.debug.cli.sbe;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.xml.sax.InputSource;
import uk.co.real_logic.sbe.ir.Ir;
import uk.co.real_logic.sbe.ir.IrDecoder;
import uk.co.real_logic.sbe.ir.Token;
import uk.co.real_logic.sbe.json.JsonTokenListener;
import uk.co.real_logic.sbe.otf.OtfHeaderDecoder;
import uk.co.real_logic.sbe.otf.OtfMessageDecoder;
import uk.co.real_logic.sbe.xml.IrGenerator;
import uk.co.real_logic.sbe.xml.ParserOptions;
import uk.co.real_logic.sbe.xml.XmlSchemaParser;

public final class SbeJsonDecoder {

  private SbeJsonDecoder() {}

  public static Ir loadIr(final Path schema) throws Exception {
    final var schemaFileName = schema.getFileName().toString();
    if (isIrSchema(schemaFileName)) {
      try (final var inputStream = Files.newInputStream(schema)) {
        return decodeIr(inputStream.readAllBytes());
      }
    }

    try (final var inputStream = Files.newInputStream(schema)) {
      return generateIr(inputStream, schema.toUri().toString(), schemaFileName);
    }
  }

  public static Ir loadIrFromResource(final Class<?> resourceOwner, final String resourceName)
      throws Exception {
    final var resource = resourceOwner.getClassLoader().getResource(resourceName);
    if (resource == null) {
      throw new NoSuchFileException(
          resourceName, null, ".xml or .sbeir schema was not found on the classpath");
    }

    try (final var resourceStream = resource.openStream()) {
      if (isIrSchema(resourceName)) {
        return decodeIr(resourceStream.readAllBytes());
      }

      return generateIr(resourceStream, resource.toExternalForm(), resourceName);
    }
  }

  public static UnsafeBuffer readFile(final Path inputFile) throws Exception {
    final long fileSize = Files.size(inputFile);
    if (fileSize > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("File is too large to process: " + fileSize + " bytes");
    }

    return new UnsafeBuffer(Files.readAllBytes(inputFile));
  }

  public static String toJson(final Path inputFile, final Ir ir, final long offset)
      throws Exception {
    return toJson(readFile(inputFile), ir, offset);
  }

  public static String toJson(final DirectBuffer buffer, final Ir ir, final long offset) {
    final var output = new StringBuilder();
    final var headerOffset = validateOffset(offset, buffer.capacity());
    final var header = new OtfHeaderDecoder(ir.headerStructure());
    final var schemaId = header.getSchemaId(buffer, headerOffset);
    if (schemaId != ir.id()) {
      throw new IllegalArgumentException(
          "Expected schema id " + ir.id() + ", but the message has schema id " + schemaId);
    }
    final var templateId = header.getTemplateId(buffer, headerOffset);
    final var tokens = ir.getMessage(templateId);
    if (tokens == null) {
      throw new IllegalArgumentException(
          "Schema id " + schemaId + " has no message with template id " + templateId);
    }
    final var actingVersion = header.getSchemaVersion(buffer, headerOffset);
    // For a field newer than the message, SBE prints the null value of an optional field, but
    // reads a required one from the bytes and runs past the end of the message: leave those out.
    OtfMessageDecoder.decode(
        buffer,
        headerOffset + header.encodedLength(),
        actingVersion,
        header.getBlockLength(buffer, headerOffset),
        tokens,
        new VersionedJsonTokenListener(output));
    return output.toString();
  }

  private static Ir generateIr(
      final InputStream inputStream, final String systemId, final String schemaName)
      throws Exception {
    final var parserOptions = ParserOptions.builder().stopOnError(true).xIncludeAware(true).build();
    final var inputSource = new InputSource(inputStream);
    inputSource.setSystemId(systemId);
    final var messageSchema = XmlSchemaParser.parse(inputSource, parserOptions);
    return new IrGenerator().generate(messageSchema, schemaName);
  }

  private static Ir decodeIr(final byte[] irBytes) throws Exception {
    try (final var irDecoder = new IrDecoder(ByteBuffer.wrap(irBytes))) {
      return irDecoder.decode();
    }
  }

  private static boolean isIrSchema(final String schemaName) {
    return schemaName.endsWith(".sbeir");
  }

  private static int validateOffset(final long offset, final int length) {
    if (offset < 0) {
      throw new IllegalArgumentException("Offset must be greater than or equal to 0");
    }

    if (offset >= length) {
      throw new IllegalArgumentException(
          "Offset " + offset + " is outside the file size of " + length + " bytes");
    }

    return Math.toIntExact(offset);
  }

  /** Leaves out the required fields that are newer than the version of the message. */
  private static final class VersionedJsonTokenListener extends JsonTokenListener {
    private VersionedJsonTokenListener(final StringBuilder output) {
      super(output);
    }

    /** What SBE prints without reading the bytes: a constant, or the null value if optional. */
    private static boolean isPrinted(
        final Token fieldToken, final Token typeToken, final int actingVersion) {
      return fieldToken.version() <= actingVersion
          || typeToken.isConstantEncoding()
          || fieldToken.isOptionalEncoding();
    }

    @Override
    public void onEncoding(
        final Token fieldToken,
        final DirectBuffer buffer,
        final int bufferIndex,
        final Token typeToken,
        final int actingVersion) {
      if (isPrinted(fieldToken, typeToken, actingVersion)) {
        super.onEncoding(fieldToken, buffer, bufferIndex, typeToken, actingVersion);
      }
    }

    @Override
    public void onEnum(
        final Token fieldToken,
        final DirectBuffer buffer,
        final int bufferIndex,
        final List<Token> tokens,
        final int beginIndex,
        final int endIndex,
        final int actingVersion) {
      if (isPrinted(fieldToken, tokens.get(beginIndex), actingVersion)) {
        super.onEnum(fieldToken, buffer, bufferIndex, tokens, beginIndex, endIndex, actingVersion);
      }
    }

    @Override
    public void onBitSet(
        final Token fieldToken,
        final DirectBuffer buffer,
        final int bufferIndex,
        final List<Token> tokens,
        final int beginIndex,
        final int endIndex,
        final int actingVersion) {
      if (isPrinted(fieldToken, tokens.get(beginIndex), actingVersion)) {
        super.onBitSet(
            fieldToken, buffer, bufferIndex, tokens, beginIndex, endIndex, actingVersion);
      }
    }
  }
}
