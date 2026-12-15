/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.debug.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

public class SbeCommandTest {

  private static final String EXPECTED_CONFIGURATION =
"""
{
    "index": 88,
    "term": 70,
    "timestamp": 1759391170100,
    "force": "FALSE",
    "newMembers": [
    {
        "type": "ACTIVE",
        "updated": 1759391120782,
        "memberId": "0"
    },
    {
        "type": "ACTIVE",
        "updated": 1759391170100,
        "memberId": "1"
    }],
    "oldMembers": [
    {
        "type": "ACTIVE",
        "updated": 1759391120782,
        "memberId": "0"
    }],
    "fenced": []
}
""";

  private CommandLine commandLine;
  private StringWriter err;
  private StringWriter out;

  @BeforeEach
  public void setup() {
    err = new StringWriter();
    out = new StringWriter();
    commandLine =
        new CommandLine(new Main()).setErr(new PrintWriter(err)).setOut(new PrintWriter(out));
  }

  @Test
  public void shouldDecodeSbeFileProvidedWithFileOption() throws Exception {
    // given
    final var resourceUrl = getClass().getClassLoader().getResource("default-partition-1.meta");
    assertThat(resourceUrl).isNotNull();
    final var filePath = Path.of(resourceUrl.toURI());

    // when
    final int exitCode =
        commandLine.execute(
            "sbe",
            "--schema",
            schemaPath().toString(),
            "--offset",
            "1",
            "--file",
            filePath.toString());

    // then
    assertThat(exitCode).isZero();
    final var output = new ObjectMapper().readValue(out.toString(), TestRaftMetadata.class);
    assertThat(output.term()).isEqualTo(2L);
    assertThat(output.lastFlushedIndex()).isEqualTo(96L);
    assertThat(output.votedFor()).isEqualTo("0");
    assertThat(output.commitIndex()).isEqualTo(96L);
  }

  @Test
  public void shouldDecodeSbeFileProvidedAsPositionalParameter() throws Exception {
    // given
    final var resourceUrl = getClass().getClassLoader().getResource("default-partition-1.conf");
    assertThat(resourceUrl).isNotNull();
    final var filePath = Path.of(resourceUrl.toURI());

    // when
    final int exitCode =
        commandLine.execute(
            "sbe",
            "--schema",
            schemaPath().toString(),
            "--offset",
            "1",
            "--verbose",
            filePath.toString());

    // then
    assertThat(exitCode).isZero();
    assertThat(out.toString().trim()).isEqualTo(EXPECTED_CONFIGURATION.trim());
    assertThat(err.toString())
        .contains("Reading file: " + filePath)
        .contains("Schema used: filesystem path " + schemaPath())
        .contains("Offset used: 1");
  }

  @Test
  void shouldPrintTheNullValueOfAnOptionalFieldNewerThanTheMessage(@TempDir final Path tmp)
      throws Exception {
    // given - a message of version 1 of a schema whose version 2 added an optional and a required
    // field
    final var schema = tmp.resolve("schema.xml");
    Files.writeString(
        schema,
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <sbe:messageSchema xmlns:sbe="http://fixprotocol.io/2016/sbe"
            package="test" id="99" version="2" byteOrder="littleEndian">
          <types>
            <composite name="messageHeader">
              <type name="blockLength" primitiveType="uint16"/>
              <type name="templateId" primitiveType="uint16"/>
              <type name="schemaId" primitiveType="uint16"/>
              <type name="version" primitiveType="uint16"/>
            </composite>
          </types>
          <sbe:message name="Message" id="1">
            <field name="key" id="1" type="uint64"/>
            <field name="reference" id="2" type="uint64" presence="optional" sinceVersion="2"/>
            <field name="incarnation" id="3" type="uint64" sinceVersion="2"/>
          </sbe:message>
        </sbe:messageSchema>
        """);
    final var message = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
    message.putShort((short) 8).putShort((short) 1).putShort((short) 99).putShort((short) 1);
    message.putLong(7L);
    final var file = tmp.resolve("message.bin");
    Files.write(file, message.array());

    // when
    final int exitCode = commandLine.execute("sbe", "--schema", schema.toString(), file.toString());

    // then - the optional field is printed with its null value, as before the version 5 schema of
    // Raft; the required one is not read past the end of the message
    assertThat(exitCode).as(err.toString()).isZero();
    final var output = new ObjectMapper().readTree(out.toString());
    assertThat(output.get("key").asLong()).isEqualTo(7L);
    assertThat(output.has("reference")).isTrue();
    assertThat(output.has("incarnation")).isFalse();
  }

  private Path schemaPath() {
    final var schemaPath =
        Path.of("..", "zeebe", "log-format", "src", "main", "resources", "raft-entry-schema.xml")
            .toAbsolutePath()
            .normalize();
    assertThat(schemaPath).exists();
    return schemaPath;
  }

  record TestRaftMetadata(long term, long lastFlushedIndex, String votedFor, long commitIndex) {}
}
