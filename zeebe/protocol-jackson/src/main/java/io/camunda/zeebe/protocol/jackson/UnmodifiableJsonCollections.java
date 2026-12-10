/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.jackson;

import com.fasterxml.jackson.databind.util.StdConverter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class UnmodifiableJsonCollections extends StdConverter<Object, Object> {
  @Override
  public Object convert(final Object value) {
    if (value instanceof Map<?, ?>) {
      final Map<?, ?> map = (Map<?, ?>) value;
      final Map<Object, Object> copy = new LinkedHashMap<>();
      map.forEach((key, nestedValue) -> copy.put(key, convert(nestedValue)));
      return Collections.unmodifiableMap(copy);
    }
    if (value instanceof List<?>) {
      final List<?> list = (List<?>) value;
      final List<Object> copy = new ArrayList<>(list.size());
      list.forEach(element -> copy.add(convert(element)));
      return Collections.unmodifiableList(copy);
    }
    return value;
  }
}
