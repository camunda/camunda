/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.util;

import static io.camunda.zeebe.gateway.rest.validator.ErrorMessages.ERROR_MESSAGE_EMPTY_FILTER_PROPERTY;
import static io.camunda.zeebe.gateway.rest.validator.ErrorMessages.ERROR_MESSAGE_NULL_FILTER_PROPERTY_VALUE;

import io.camunda.search.filter.Operation;
import io.camunda.search.filter.Operator;
import java.beans.IntrospectionException;
import java.beans.Introspector;
import java.beans.PropertyDescriptor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class AdvancedSearchFilterUtil {

  private static final Logger LOG = LoggerFactory.getLogger(AdvancedSearchFilterUtil.class);

  public static <T> Function<Object, List<Operation<T>>> mapToOperations(final Class<T> tClass) {
    return (final Object filter) -> mapToOperations(filter, tClass);
  }

  public static <T> Function<Object, List<Operation<T>>> mapToOperations(
      final Class<T> tClass, final CustomConverter<T> customConverter) {
    return (final Object filter) -> mapToOperations(filter, tClass, customConverter);
  }

  protected static <T> T convertValue(final Class<T> tClass, final Object value) {
    return convertValue(tClass, value, null);
  }

  protected static <T> T convertValue(
      final Class<T> tClass, final Object value, final CustomConverter<T> customConverter) {
    if (customConverter != null && customConverter.canConvert(value)) {
      return customConverter.convertValue(value);
    }
    if (value == null) {
      return null;
    } else if (tClass.isInstance(value)) {
      return tClass.cast(value);
    } else if (tClass == String.class) {
      return (T) value.toString();
    } else if (tClass == OffsetDateTime.class && value instanceof String) {
      try {
        return (T) OffsetDateTime.parse((String) value);
      } catch (final DateTimeParseException e) {
        throw new IllegalArgumentException("Failed to parse date-time: [%s]".formatted(value), e);
      }
    } else if (tClass == Long.class && value instanceof String) {
      return (T) Long.valueOf((String) value);
    }

    throw new IllegalArgumentException(
        "Could not convert request value [%s] to [%s]".formatted(value, tClass.getName()));
  }

  /**
   * One violation per property of the filter whose advanced filter object is empty, such as {@code
   * {"$in": []}}, or holds {@code null} in an operator list, such as {@code {"$in": [null, "1"]}}.
   * The mapping drops both, which would widen a batch operation to everything the remaining
   * criteria match. The model cannot tell an explicit empty {@code $in} from an absent one, so next
   * to another operator an empty list stays accepted.
   */
  public static List<String> findPropertyViolations(final Object filter) {
    return Arrays.stream(propertyDescriptors(filter.getClass()))
        .map(property -> propertyViolation(property, filter))
        .flatMap(Optional::stream)
        .toList();
  }

  private static Optional<String> propertyViolation(
      final PropertyDescriptor property, final Object filter) {
    final var value = readProperty(property, filter);
    if (value == null) {
      return Optional.empty();
    }
    return findInvalidFilterValue(value).map(issue -> violationMessage(issue, property.getName()));
  }

  private static String violationMessage(final InvalidFilterValue issue, final String property) {
    return switch (issue) {
      case EMPTY -> ERROR_MESSAGE_EMPTY_FILTER_PROPERTY.formatted(property);
      case NULL_LIST_VALUE -> ERROR_MESSAGE_NULL_FILTER_PROPERTY_VALUE.formatted(property);
    };
  }

  private static PropertyDescriptor[] propertyDescriptors(final Class<?> type) {
    try {
      return Introspector.getBeanInfo(type, Object.class).getPropertyDescriptors();
    } catch (final IntrospectionException e) {
      throw new IllegalStateException("Failed to introspect " + type.getName(), e);
    }
  }

  private static Object readProperty(final PropertyDescriptor property, final Object filter) {
    final var getter = property.getReadMethod();
    if (getter == null) {
      return null;
    }
    try {
      return getter.invoke(filter);
    } catch (final ReflectiveOperationException e) {
      throw new IllegalStateException("Failed to read filter property " + property.getName(), e);
    }
  }

  /** Why the value of an advanced filter property cannot be used as given. */
  public enum InvalidFilterValue {
    /** No operator yields an operation, for example {@code {"$in": []}}. */
    EMPTY,
    /**
     * An operator list holds {@code null}, for example {@code {"$in": [null]}}. The mapping drops
     * the whole list, so a sibling operator such as {@code $exists: true} or {@code $neq} would
     * decide alone what matches.
     */
    NULL_LIST_VALUE
  }

  /**
   * Reads the operators of an advanced filter object, one with operator getters such as {@code
   * get$In}, once and reports what is wrong with it. Any other value, and a usable filter, has no
   * issue.
   */
  public static Optional<InvalidFilterValue> findInvalidFilterValue(final Object value) {
    return readOperands(value).flatMap(AdvancedSearchFilterUtil::classify);
  }

  private static Optional<InvalidFilterValue> classify(final List<Object> operands) {
    if (operands.stream().anyMatch(AdvancedSearchFilterUtil::isListWithNull)) {
      return Optional.of(InvalidFilterValue.NULL_LIST_VALUE);
    }
    if (operands.stream().noneMatch(AdvancedSearchFilterUtil::isUsableOperand)) {
      return Optional.of(InvalidFilterValue.EMPTY);
    }
    return Optional.empty();
  }

  /** The non-null operator values of the filter, empty when it has no operator getters. */
  private static Optional<List<Object>> readOperands(final Object filter) {
    final var getters =
        Arrays.stream(Operator.values())
            .map(operator -> findOperatorGetter(filter.getClass(), operator))
            .filter(Objects::nonNull)
            .toList();
    if (getters.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        getters.stream()
            .map(getter -> readOperand(getter, filter))
            .filter(Objects::nonNull)
            .toList());
  }

  private static Object readOperand(final Method getter, final Object filter) {
    try {
      getter.setAccessible(true);
      return getter.invoke(filter);
    } catch (final InvocationTargetException | IllegalAccessException e) {
      LOG.error(e.getMessage(), e);
      return null;
    }
  }

  /** An operand without null elements yields an operation unless it is an empty list. */
  private static boolean isUsableOperand(final Object operand) {
    return !(operand instanceof final List<?> list) || !list.isEmpty();
  }

  private static boolean isListWithNull(final Object operand) {
    return operand instanceof final List<?> list && list.stream().anyMatch(Objects::isNull);
  }

  private static Method findOperatorGetter(final Class<?> filterClass, final Operator operator) {
    try {
      final var methodName = "get$%s".formatted(StringUtils.capitalize(operator.getValue()));
      return filterClass.getMethod(methodName);
    } catch (final NoSuchMethodException e) {
      return null;
    }
  }

  protected static <T> List<Operation<T>> mapToOperations(
      final Object filter, final Class<T> tClass) {
    return mapToOperations(filter, tClass, null);
  }

  protected static <T> List<Operation<T>> mapToOperations(
      final Object filter, final Class<T> tClass, final CustomConverter<T> customConverter) {
    final var fClass = filter.getClass();
    final var operations = new ArrayList<Operation<T>>();
    for (final Operator operator : Operator.values()) {
      final Method method = findOperatorGetter(fClass, operator);
      if (method == null) {
        // filter doesn't contain this method
        continue;
      }
      method.setAccessible(true);
      try {
        final var value = method.invoke(filter);
        if (value != null) {
          if (value instanceof final Boolean booleanValue) {
            operations.add(Operation.exists(booleanValue));
          } else if (value instanceof final List<?> values) {
            if (!values.isEmpty()) {
              final var tValues =
                  values.stream().map(v -> convertValue(tClass, v, customConverter)).toList();
              operations.add(new Operation<>(operator, tValues));
            }
          } else {
            operations.add(new Operation<>(operator, convertValue(tClass, value, customConverter)));
          }
        }
      } catch (final InvocationTargetException | IllegalAccessException e) {
        LOG.error(e.getMessage(), e);
      }
    }
    return operations;
  }
}
