/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mapping.http.validator;

public final class ErrorMessages {

  public static final String ERROR_MESSAGE_DATE_PARSING =
      "The provided %s '%s' cannot be parsed as a date according to RFC 3339, section 5.6";
  public static final String ERROR_MESSAGE_DURATION_PARSING =
      "The provided %s '%s' cannot be parsed as a duration according to ISO 8601 (e.g. PT1M, PT1H)";
  public static final String ERROR_MESSAGE_EMPTY_UPDATE_CHANGESET =
      """
      No update data provided. Provide at least an "action" or a non-null value \
      for a supported attribute in the "changeset\"""";
  public static final String ERROR_MESSAGE_EMPTY_ATTRIBUTE = "No %s provided";
  public static final String ERROR_MESSAGE_INVALID_ATTRIBUTE_VALUE =
      "The value for %s is '%s' but must be %s";
  public static final String ERROR_SORT_FIELD_MUST_NOT_BE_NULL = "Sort field must not be null";
  public static final String ERROR_UNKNOWN_SORT_BY = "Unknown sortBy: %s";
  public static final String ERROR_SEARCH_UNKNOWN_PAGE_TYPE =
      "Page type is unknown, please provide valid pagination parameters";
  public static final String ERROR_MESSAGE_INVALID_PAGINATION_CURSOR =
      "Cannot decode pagination cursor '%s'";
  public static final String ERROR_MESSAGE_AT_LEAST_ONE_FIELD = "At least one of %s is required";
  public static final String ERROR_MESSAGE_EMPTY_FILTER_PROPERTY =
      "The filter property '%s' must contain at least one value";
  public static final String ERROR_MESSAGE_NULL_FILTER_PROPERTY_VALUE =
      "The filter property '%s' must not contain null values";
  public static final String ERROR_MESSAGE_INVALID_TENANT =
      "Expected to handle request %s with tenant identifier '%s', but %s";
  public static final String ERROR_MESSAGE_INVALID_TENANTS =
      "Expected to handle request %s with tenant identifiers %s, but %s";
  public static final String ERROR_MESSAGE_MISSING_TENANT =
      "Expected to handle request %s with multi-tenancy enabled, but no tenant identifier was provided";
  public static final String ERROR_MESSAGE_ONLY_ONE_FIELD = "Only one of %s is allowed";
  public static final String ERROR_MESSAGE_ONLY_ONE_RUNTIME_INSTRUCTION_OF_TYPE =
      "Only one runtime instruction of type %s is allowed, but got %d";
  public static final String ERROR_MESSAGE_RUNTIME_INSTRUCTION_WITH_AWAIT_COMPLETION =
      "Runtime instruction of type %s is not supported when awaitCompletion is true";
  public static final String ERROR_MESSAGE_VERSION_TAG_REQUIRES_ID =
      "processDefinitionVersionTag can only be set when using processDefinitionId";
  public static final String ERROR_MESSAGE_INVALID_EMAIL = "The provided email '%s' is not valid";
  public static final String ERROR_MESSAGE_ALL_REQUIRED_FIELD = "All %s are required";
  public static final String ERROR_MESSAGE_TOO_MANY_CHARACTERS =
      "The provided %s exceeds the limit of %d characters";
  public static final String ERROR_MESSAGE_ILLEGAL_CHARACTER =
      "The provided %s contains illegal characters. It must match the pattern '%s'";
  public static final String ERROR_MESSAGE_NULL_VARIABLE_NAME = "Variable name must not be null";
  public static final String ERROR_MESSAGE_NULL_VARIABLE_VALUE = "Variable value must not be null";
  public static final String ERROR_MESSAGE_INVALID_KEY_FORMAT =
      "The provided %s '%s' is not a valid key. Expected a numeric value. Did you pass an entity id instead of an entity key?";
  public static final String ERROR_MESSAGE_INVALID_DECISION_EVALUATION_INSTANCE_KEY_FORMAT =
      "The provided %s '%s' is not a valid decision evaluation instance key. Expected a value matching the pattern '%s' (e.g. '2251799813684367-1').";
  public static final String ERROR_MESSAGE_INVALID_TAG_FORMAT =
      "The provided tag '%s' is not valid. %s";
  public static final String ERROR_MESSAGE_INVALID_TAGS_COUNT =
      "The provided number of tags '%s' is not supported. Ensure to not add more than %s tags.";
  public static final String ERROR_MESSAGE_UNSUPPORTED_PAGINATION_WITH_IS_LATEST_VERSION =
      "When using isLatestVersion filter, pagination is limited to forward pagination using 'after' and 'limit'. The field '%s' is not supported.";
  public static final String ERROR_MESSAGE_UNSUPPORTED_SORT_FIELD_WITH_IS_LATEST_VERSION =
      "When using isLatestVersion filter, sorting is limited to 'processDefinitionId' and 'tenantId' fields only. The field '%s' is not supported.";
  public static final String ERROR_MESSAGE_TOO_MANY_INCLUDE_VARIABLES =
      "includeVariables names %d variables, but at most %d are allowed";
  public static final String ERROR_MESSAGE_NULL_INCLUDE_VARIABLE =
      "includeVariables must not contain null values";
  public static final String ERROR_MESSAGE_NULL_ACTIVATE_ELEMENT =
      "The activateElements list must not contain null entries";
  public static final String ERROR_MESSAGE_PAGE_LIMIT_TOO_HIGH_WITH_INCLUDE_VARIABLES =
      "page.limit is %d, but at most %d are allowed when includeVariables is set";
  public static final String ERROR_MESSAGE_INVALID_METADATA_VALUE_TYPE =
      "The metadata value for key '%s' is of type '%s' but must be a string or a number";
  public static final String ERROR_MESSAGE_NULL_METADATA_KEY =
      "The provided metadata must not contain a null key";
  public static final String ERROR_MESSAGE_TOO_MANY_METADATA_ENTRIES =
      "The provided metadata has %d entries but must not exceed %d entries";
  public static final String ERROR_MESSAGE_METADATA_TOO_LARGE =
      "The provided metadata exceeds the maximum serialized size of %d bytes";
  public static final String ERROR_MESSAGE_HISTORY_MISSING_CONFIGURATION_ATTRIBUTE =
      "No CONFIGURATION history item sets '%s'; add a CONFIGURATION history item that sets it";
  public static final String ERROR_MESSAGE_INVALID_SECRET_RESOURCE_ID =
      "The provided resourceId '%s' cannot match any secret reference. It must be '*' or the full "
          + "reference in the form 'camunda.secrets.<name>', where <name> matches the pattern '%s'";
  public static final String ERROR_MESSAGE_INVALID_PROBE_RESOURCE_ID =
      "The provided resourceId '%s' is not a valid probe ID. It must be '*' or 1 to 256 "
          + "characters without whitespace";
}
