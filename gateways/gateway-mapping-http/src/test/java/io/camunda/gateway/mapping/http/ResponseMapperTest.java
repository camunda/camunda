/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mapping.http;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.document.api.DocumentMetadataModel;
import io.camunda.service.DocumentServices.DocumentReferenceResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

class ResponseMapperTest {

  @Test
  void shouldDefaultNullContentTypeToApplicationOctetStream() {
    final var response = documentReferenceResponse(null);

    final var mapped = ResponseMapper.toDocumentReference(response);

    assertThat(mapped.getMetadata().getContentType())
        .isEqualTo(MediaType.APPLICATION_OCTET_STREAM_VALUE);
  }

  @Test
  void shouldDefaultEmptyContentTypeToApplicationOctetStream() {
    final var response = documentReferenceResponse("");

    final var mapped = ResponseMapper.toDocumentReference(response);

    assertThat(mapped.getMetadata().getContentType())
        .isEqualTo(MediaType.APPLICATION_OCTET_STREAM_VALUE);
  }

  @Test
  void shouldDefaultWhitespaceContentTypeToApplicationOctetStream() {
    final var response = documentReferenceResponse("   ");

    final var mapped = ResponseMapper.toDocumentReference(response);

    assertThat(mapped.getMetadata().getContentType())
        .isEqualTo(MediaType.APPLICATION_OCTET_STREAM_VALUE);
  }

  @Test
  void shouldPreserveNonBlankContentType() {
    final var response = documentReferenceResponse("application/pdf");

    final var mapped = ResponseMapper.toDocumentReference(response);

    assertThat(mapped.getMetadata().getContentType()).isEqualTo("application/pdf");
  }

  private static DocumentReferenceResponse documentReferenceResponse(final String contentType) {
    final var metadata =
        new DocumentMetadataModel(contentType, "test.bin", null, 128L, null, null, Map.of());
    return new DocumentReferenceResponse("doc-1", "store-1", "hash-1", metadata);
  }
}
