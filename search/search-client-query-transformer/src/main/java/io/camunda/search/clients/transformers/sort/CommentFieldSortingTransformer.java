/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.sort;

import static io.camunda.webapps.schema.descriptors.template.CommentTemplate.CREATION_DATE;
import static io.camunda.webapps.schema.descriptors.template.CommentTemplate.CREATOR_ID;
import static io.camunda.webapps.schema.descriptors.template.CommentTemplate.KEY;

public class CommentFieldSortingTransformer implements FieldSortingTransformer {

  @Override
  public String apply(final String domainField) {
    return switch (domainField) {
      case "commentKey" -> KEY;
      case "creationDate" -> CREATION_DATE;
      case "creatorId" -> CREATOR_ID;
      default -> throw new IllegalArgumentException("Unknown sortField: " + domainField);
    };
  }
}
