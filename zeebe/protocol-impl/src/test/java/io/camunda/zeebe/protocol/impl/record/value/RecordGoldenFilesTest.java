/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

public class RecordGoldenFilesTest {

  private static final org.slf4j.Logger LOG =
      org.slf4j.LoggerFactory.getLogger(RecordGoldenFilesTest.class);

  private static final Path RECORDS_FOLDER =
      Paths.get("src", "main", "java", "io", "camunda", "zeebe", "protocol", "impl", "record");

  private static final Path GOLDEN_FILES_FOLDER =
      Paths.get("src", "test", "resources", "protocol", "records", "golden");

  // Templates for patterns that require the record/field name to be injected
  private static final String RECORD_COMPONENTS_TEMPLATE = "record\\s+%s\\s*\\(([^)]*)\\)";
  private static final String NULL_CHECK_TEMPLATE = "if\\s*\\(\\s*%s\\s*==\\s*null\\s*\\)";

  // FIELD_DECLARATION_PATTERN matches declarations such as:
  //     private final List<String> names = new ArrayList<>();
  //     private final int count;
  //     private final SomeType<?>[] values = new SomeType[0];
  //     private final @Nullable Map<String, Integer> map;
  private static final Pattern FIELD_DECLARATION_PATTERN =
      Pattern.compile(
          "private\\s+final\\s+([\\w<>,?\\s.\\[\\]@]+?)\\s+(\\w+)\\s*(=\\s*[^;]+)?;",
          Pattern.DOTALL);

  // PROPERTY_CTOR_PATTERN matches constructor expressions such as:
  //     new StringProperty("name")
  //     new LongProperty(initialValues, 0)
  //     new StringProperty("password", "").sanitized()
  private static final Pattern PROPERTY_CTOR_PATTERN =
      Pattern.compile(
          "new\\s+([\\w.]+Property)(?:\\s*<[^>]*>)?\\s*\\((.*?)\\)(?:\\.\\w+\\([^)]*\\))*",
          Pattern.DOTALL);

  // Pattern to match individual top-level constructor arguments. It matches quoted strings,
  // simple angle-bracket generics, single-level parenthesis groups, or other tokens, each
  // followed by an optional comma or end of input. This allows counting top-level args.
  private static final Pattern CTOR_ARG_PATTERN =
      Pattern.compile(
          "\\s*(?:\"(?:\\\\.|[^\"])*\"|'(?:\\\\.|[^'])*'|<[^<>]*>|\\([^()]*\\)|[^,'\"()<>]+)\\s*(?:,|$)",
          Pattern.DOTALL);

  // Templates and patterns to resolve the serialized key of a property, which may be given as
  //     "name"
  //     new StringValue("name")
  //     NAME_KEY, declared in the same class or statically imported from another one, where
  //     NAME_KEY itself is again one of the above
  private static final String KEY_CONSTANT_TEMPLATE = "static\\s+final\\s+\\w+\\s+%s\\s*=([^;]+);";
  private static final String CONSTRUCTOR_ASSIGNMENT_TEMPLATE =
      "(?<![\\w.])(?:this\\.)?%s\\s*(=\\s*new\\s+[\\w.]+Property[^;]*);";
  private static final String KEY_STATIC_IMPORT_TEMPLATE =
      "import\\s+static\\s+(?:\\w+\\.)*(\\w+)\\.%s\\s*;";
  private static final Pattern STRING_LITERAL_PATTERN =
      Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"");
  private static final Pattern STRING_VALUE_PATTERN =
      Pattern.compile("new\\s+StringValue\\s*\\((.*)\\)", Pattern.DOTALL);
  private static final Pattern CONSTANT_REFERENCE_PATTERN =
      Pattern.compile("(?:(\\w+)\\.)?([A-Za-z_]\\w*)");

  // --------------------------------------------------------------------------
  // Parameterized Test
  // --------------------------------------------------------------------------

  @ParameterizedTest
  @MethodSource("recordSources")
  void recordsShouldMatchGoldenFiles(final RegisteredRecord record) throws IOException {
    final Path goldenFile = GOLDEN_FILES_FOLDER.resolve(record.simpleName() + ".golden");

    assertGoldenFileExists(record, goldenFile);

    final String goldenContent = Files.readString(goldenFile);

    final String sourceContent = Files.readString(record.sourcePath());
    final Map<String, Property> goldenProps =
        extractProperties(goldenContent, record.simpleName(), RecordGoldenFilesTest::readGolden);
    final Map<String, Property> sourceProps =
        extractProperties(sourceContent, record.simpleName(), RecordGoldenFilesTest::readSource);

    validateGoldenProperties(goldenProps, sourceProps);
    validateNewProperties(record, goldenProps, sourceProps, goldenFile);
  }

  // --------------------------------------------------------------------------
  // Test Data Sources
  // --------------------------------------------------------------------------

  private static Stream<RegisteredRecord> recordSources() throws IOException {
    if (!Files.exists(RECORDS_FOLDER)) {
      LOG.warn("Expected record sources at {}", RECORDS_FOLDER.toAbsolutePath());
      return Stream.empty();
    }

    try (final var files = Files.walk(RECORDS_FOLDER)) {
      return files
          .filter(path -> path.toString().endsWith(".java"))
          .map(path -> new RegisteredRecord(path, stripExtension(path.getFileName().toString())))
          .sorted(Comparator.comparing(RegisteredRecord::simpleName))
          .toList()
          .stream();
    }
  }

  // --------------------------------------------------------------------------
  // Assertions
  // --------------------------------------------------------------------------

  private static void assertGoldenFileExists(final RegisteredRecord record, final Path goldenFile) {
    if (!Files.exists(goldenFile)) {
      LOG.error("Golden file for {} does not exist.", record.simpleName());
      warnAboutGoldenFileChanges();
      printGoldenFileCommand(record.sourcePath(), goldenFile);
    }
    assertThat(goldenFile.toFile())
        .describedAs("Expected golden file for %s", record.simpleName())
        .exists();
  }

  private static void validateGoldenProperties(
      final Map<String, Property> goldenProps, final Map<String, Property> sourceProps) {

    for (final var golden : goldenProps.values()) {
      if (!sourceProps.containsKey(golden.name())) {
        warnAboutGoldenFileChanges();
        fail("Expected property %s from golden file to exist in source", golden.name());
      }
      final var source = sourceProps.get(golden.name());
      if (!source.type().equals(golden.type())) {
        warnAboutGoldenFileChanges();
        fail(
            "Property %s type changed (golden: %s, source: %s)",
            golden.name(), golden.type(), source.type());
      }
      if (golden.key() != null && !Objects.equals(golden.key(), source.key())) {
        warnAboutGoldenFileChanges();
        fail(
            "Serialized key of %s changed from %s to %s",
            golden.name(), golden.key(), source.key());
      }
      if (golden.hasDefault() && !source.hasDefault()) {
        warnAboutGoldenFileChanges();
        fail("Property %s lost its default value", golden.name());
      }
    }
  }

  private static void validateNewProperties(
      final RegisteredRecord record,
      final Map<String, Property> goldenProps,
      final Map<String, Property> sourceProps,
      final Path goldenFile) {

    for (final var source : sourceProps.values()) {
      if (!goldenProps.containsKey(source.name())) {
        LOG.error("New property {} on {} detected.", source.name(), record.simpleName());
        warnAboutGoldenFileChanges();
        printGoldenFileCommand(record.sourcePath(), goldenFile);

        if (!source.hasDefault) {
          fail(
              "New property %s on %s does not have a default value. To maintain backward compatibility, either add a default value or remove the property."
                  .formatted(source.name(), record.simpleName()));
        }
        fail(
            "New property %s on %s detected. Update the golden file %s to reflect this change."
                .formatted(source.name(), record.simpleName(), goldenFile));
      }
    }
  }

  // --------------------------------------------------------------------------
  // Property Extraction
  // --------------------------------------------------------------------------

  /**
   * @param classSources looks up the content of another record class by its simple name, to resolve
   *     key constants imported from it; returns null if unknown
   */
  private static Map<String, Property> extractProperties(
      final String javaSource,
      final String recordName,
      final Function<String, String> classSources) {
    final var properties = new LinkedHashMap<String, Property>();
    properties.putAll(parseRecordComponents(javaSource, recordName));
    properties.putAll(parseFieldDeclarations(javaSource, properties, classSources));
    return Collections.unmodifiableMap(properties);
  }

  private static Map<String, Property> parseRecordComponents(final String src, final String name) {
    final var props = new LinkedHashMap<String, Property>();
    final var pattern =
        Pattern.compile(
            String.format(RECORD_COMPONENTS_TEMPLATE, Pattern.quote(name)), Pattern.DOTALL);
    final var matcher = pattern.matcher(src);

    if (matcher.find()) {
      for (final String part : matcher.group(1).split(",")) {
        final var tokens = part.trim().split("\\s+");
        if (tokens.length >= 2) {
          final var fieldName = tokens[tokens.length - 1];
          final var fieldType = String.join(" ", Arrays.copyOf(tokens, tokens.length - 1));
          final var hasDefault =
              hasDefaultFor(src, fieldName) || containsFieldInitializer(src, fieldName);
          props.put(fieldName, new Property(fieldName, fieldType, hasDefault, null));
        }
      }
    }
    return props;
  }

  private static Map<String, Property> parseFieldDeclarations(
      final String src,
      final Map<String, Property> existing,
      final Function<String, String> classSources) {

    final var props = new LinkedHashMap<String, Property>();
    final var matcher = FIELD_DECLARATION_PATTERN.matcher(src);
    while (matcher.find()) {
      final var type = matcher.group(1).trim();
      final var name = matcher.group(2).trim();
      final var initGroup = matcher.group(3);

      final var hasInit = initGroup != null;
      final var existingProp = existing.get(name);
      final var initializer = hasInit ? initGroup : constructorAssignment(src, name);
      final var hasDefault =
          isPropertyInitializer(initializer)
              ? initializerImpliesDefault(initializer)
              : hasInit || hasDefaultFor(src, name);
      // a nested class may declare a field with the same name, e.g. versionProp in ProcessRecord
      // and ProcessRecord.TransformerVersion; number the later ones so that both are compared
      var id = name;
      for (int i = 2; props.containsKey(id); i++) {
        id = name + "#" + i;
      }
      props.put(
          id,
          new Property(
              id,
              type.isEmpty() && existingProp != null ? existingProp.type() : type,
              (existingProp != null && existingProp.hasDefault()) || hasDefault,
              initializer != null ? extractKey(initializer, src, classSources) : null));
    }
    return props;
  }

  /**
   * Returns the initializer of a final field assigned in the constructor, or null if there is none.
   */
  private static String constructorAssignment(final String src, final String name) {
    final var matcher =
        Pattern.compile(
                CONSTRUCTOR_ASSIGNMENT_TEMPLATE.formatted(Pattern.quote(name)), Pattern.DOTALL)
            .matcher(src);
    return matcher.find() ? matcher.group(1) : null;
  }

  /** Returns the serialized key of a property initializer, or null if it is not a property. */
  private static String extractKey(
      final String initGroup, final String src, final Function<String, String> classSources) {
    final var rhs = initGroup.replaceFirst("^=\\s*", "").trim();
    final var matcher = PROPERTY_CTOR_PATTERN.matcher(rhs);
    if (!matcher.matches() || matcher.group(2).isBlank()) {
      return null;
    }
    return resolveKey(firstArgument(matcher.group(2)), src, classSources);
  }

  private static String firstArgument(final String args) {
    var depth = 0;
    var inString = false;
    for (int i = 0; i < args.length(); i++) {
      final char c = args.charAt(i);
      if (inString) {
        if (c == '\\') {
          i++;
        } else if (c == '"') {
          inString = false;
        }
      } else if (c == '"') {
        inString = true;
      } else if (c == '(') {
        depth++;
      } else if (c == ')') {
        if (depth == 0) {
          // closing parenthesis of the constructor, followed by a chained call like .sanitized()
          return args.substring(0, i).trim();
        }
        depth--;
      } else if (c == ',' && depth == 0) {
        return args.substring(0, i).trim();
      }
    }
    return args.trim();
  }

  /**
   * Resolves a key expression to the string it serializes to. An expression that cannot be
   * resolved, e.g. a constant of a class without golden file, is returned as is, so that at least a
   * change of the expression itself is detected.
   */
  private static String resolveKey(
      final String expression, final String src, final Function<String, String> classSources) {
    final var expr = expression.trim();

    final var literal = STRING_LITERAL_PATTERN.matcher(expr);
    if (literal.matches()) {
      return literal.group(1);
    }

    final var stringValue = STRING_VALUE_PATTERN.matcher(expr);
    if (stringValue.matches()) {
      return resolveKey(stringValue.group(1), src, classSources);
    }

    final var reference = CONSTANT_REFERENCE_PATTERN.matcher(expr);
    if (!reference.matches()) {
      return expr;
    }
    final var owner = reference.group(1);
    final var name = Pattern.quote(reference.group(2));
    final var ownerSrc = owner == null ? src : classSources.apply(owner);
    if (ownerSrc != null) {
      final var constant =
          Pattern.compile(KEY_CONSTANT_TEMPLATE.formatted(name), Pattern.DOTALL).matcher(ownerSrc);
      if (constant.find()) {
        return resolveKey(constant.group(1), ownerSrc, classSources);
      }
    }
    if (owner == null) {
      final var staticImport =
          Pattern.compile(KEY_STATIC_IMPORT_TEMPLATE.formatted(name)).matcher(src);
      if (staticImport.find()) {
        return resolveKey(staticImport.group(1) + "." + reference.group(2), src, classSources);
      }
    }
    return expr;
  }

  // --------------------------------------------------------------------------
  // Helpers
  // --------------------------------------------------------------------------

  private static boolean isPropertyInitializer(final String initGroup) {
    return initGroup != null
        && PROPERTY_CTOR_PATTERN.matcher(initGroup.replaceFirst("^=\\s*", "").trim()).matches();
  }

  private static boolean initializerImpliesDefault(final String initGroup) {
    final var rhs = initGroup.replaceFirst("^=\\s*", "").trim();
    final var matcher = PROPERTY_CTOR_PATTERN.matcher(rhs);

    if (matcher.matches()) {
      final var args = matcher.group(2);
      if (args == null || args.trim().isEmpty()) {
        return false;
      }

      final var propType = matcher.group(1);
      final var simpleType = propType.substring(propType.lastIndexOf('.') + 1);
      if ("DocumentProperty".equals(simpleType) || "AuthInfoProperty".equals(simpleType)) {
        return true;
      }

      final int requiredArgs = "EnumProperty".equals(simpleType) ? 3 : 2;
      final var argMatcher = CTOR_ARG_PATTERN.matcher(args);
      int count = 0;
      while (argMatcher.find()) {
        final var token = argMatcher.group().trim();
        if (!token.isEmpty()) {
          count++;
          if (count >= requiredArgs) {
            return true;
          }
        }
      }
      return false;
    }
    return true; // Fallback: non-Property initializers imply default
  }

  private static boolean hasDefaultFor(final String src, final String name) {
    final var assignPattern =
        Pattern.compile("this\\." + Pattern.quote(name) + "\\s*=\\s*([^;]+);", Pattern.DOTALL);
    final var matcher = assignPattern.matcher(src);
    while (matcher.find()) {
      if (!matcher.group(1).trim().equals(name)) {
        return true;
      }
    }

    if (Pattern.compile(String.format(NULL_CHECK_TEMPLATE, Pattern.quote(name)), Pattern.DOTALL)
        .matcher(src)
        .find()) {
      return true;
    }

    return src.contains("Objects.requireNonNullElse(") || src.contains("Optional.ofNullable(");
  }

  private static boolean containsFieldInitializer(final String src, final String name) {
    return Pattern.compile("\\b" + Pattern.quote(name) + "\\s*=\\s*[^;]+;", Pattern.DOTALL)
        .matcher(src)
        .find();
  }

  private static void warnAboutGoldenFileChanges() {
    LOG.warn(
        """
        ====================================================================
        Record classes are part of the protocol and must remain compatible across versions.
        Golden files exist to make changes explicit and to ensure backward compatibility is
        carefully reviewed before being accepted.

        Incompatible changes can break replay, interoperability between cluster
        members, or upgrades. Golden files help reviewers detect unintended protocol
        modifications and force deliberate updates.

        If this test fails, consider the following scenarios:

        1) You added a new property:
           - Add a safe default value so older versions can continue to operate.

        2) You removed or changed a property:
           - Removing or changing properties is a breaking protocol change and must not be done
           without an explicit compatibility plan. Properties in records may only be modified
           if they have not yet been released. For backward compatibility, always review carefully
           to ensure the property does not exist in any released version before making changes.

        3) Golden file is missing for a new record:
           - Create the golden file after careful review.

        To update the golden file, use the command printed by the test logs (see
        printGoldenFileCommand) to copy or create the golden file. Always double-check
        the change and add appropriate justification in the PR.
        """);
  }

  private static void printGoldenFileCommand(final Path sourcePath, final Path goldenFilePath) {
    if (Files.exists(sourcePath)) {
      LOG.info(
          "To update golden file:\ncp {} {}",
          sourcePath.toAbsolutePath(),
          goldenFilePath.toAbsolutePath());
    } else {
      LOG.info("To create empty golden file:\necho -n > {}", goldenFilePath.toAbsolutePath());
    }
  }

  private static String stripExtension(final String filename) {
    return filename.replaceAll("\\.java$", "");
  }

  private static String readGolden(final String simpleName) {
    return readIfExists(GOLDEN_FILES_FOLDER.resolve(simpleName + ".golden"));
  }

  private static String readSource(final String simpleName) {
    try (final var files = Files.walk(RECORDS_FOLDER)) {
      return files
          .filter(path -> path.getFileName().toString().equals(simpleName + ".java"))
          .findFirst()
          .map(RecordGoldenFilesTest::readIfExists)
          .orElse(null);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String readIfExists(final Path path) {
    try {
      return Files.exists(path) ? Files.readString(path) : null;
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  // --------------------------------------------------------------------------
  // Serialized Key Detection (ensures this class won't break in a future)
  // --------------------------------------------------------------------------

  @Test
  void shouldDetectChangedKeyLiteral() {
    // given
    final var golden =
        """
        private final LongProperty userTaskKeyProp = new LongProperty("userTaskKey", -1);
        """;
    final var source =
        """
        private final LongProperty userTaskKeyProp = new LongProperty("taskKey", -1);
        """;

    // when - then
    assertThatThrownBy(() -> validate(golden, source))
        .hasMessage("Serialized key of userTaskKeyProp changed from userTaskKey to taskKey");
  }

  @Test
  void shouldDetectChangedKeyInStringValue() {
    // given
    final var golden =
        """
        private final EnumProperty<BpmnElementType> elementTypeProp =
            new EnumProperty<>(
                new StringValue("elementType"), BpmnElementType.class, BpmnElementType.UNSPECIFIED);
        """;
    final var source =
        """
        private final EnumProperty<BpmnElementType> elementTypeProp =
            new EnumProperty<>(
                new StringValue("type"), BpmnElementType.class, BpmnElementType.UNSPECIFIED);
        """;

    // when - then
    assertThatThrownBy(() -> validate(golden, source))
        .hasMessage("Serialized key of elementTypeProp changed from elementType to type");
  }

  @Test
  void shouldDetectChangedKeyConstant() {
    // given
    final var golden =
        """
        public static final String ASSIGNEE = "assignee";
        private final StringProperty assigneeProp = new StringProperty(ASSIGNEE, "");
        """;
    final var source =
        """
        public static final String ASSIGNEE = "assigneeId";
        private final StringProperty assigneeProp = new StringProperty(ASSIGNEE, "");
        """;

    // when - then
    assertThatThrownBy(() -> validate(golden, source))
        .hasMessage("Serialized key of assigneeProp changed from assignee to assigneeId");
  }

  @Test
  void shouldDetectChangedKeyBehindNestedConstants() {
    // given
    final var golden =
        """
        public static final String START_TIME = "timestamp";
        private static final StringValue START_TIME_KEY = new StringValue(START_TIME);
        private final LongProperty startTimeProp = new LongProperty(START_TIME_KEY, -1L);
        """;
    final var source =
        """
        public static final String START_TIME = "startTime";
        private static final StringValue START_TIME_KEY = new StringValue(START_TIME);
        private final LongProperty startTimeProp = new LongProperty(START_TIME_KEY, -1L);
        """;

    // when - then
    assertThatThrownBy(() -> validate(golden, source))
        .hasMessage("Serialized key of startTimeProp changed from timestamp to startTime");
  }

  @Test
  void shouldDetectChangedKeyConstantOfAnotherRecord() {
    // given
    final var record =
        """
        import static io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord.BPMN_PROCESS_ID_KEY;
        private final StringProperty bpmnProcessIdProp = new StringProperty(BPMN_PROCESS_ID_KEY, "");
        """;
    final Function<String, String> goldenRecords =
        name ->
            """
            public static final StringValue BPMN_PROCESS_ID_KEY = new StringValue("bpmnProcessId");
            """;
    final Function<String, String> sourceRecords =
        name ->
            """
            public static final StringValue BPMN_PROCESS_ID_KEY = new StringValue("processId");
            """;

    // when - then
    assertThatThrownBy(
            () ->
                validateGoldenProperties(
                    extractProperties(record, "TestRecord", goldenRecords),
                    extractProperties(record, "TestRecord", sourceRecords)))
        .hasMessage("Serialized key of bpmnProcessIdProp changed from bpmnProcessId to processId");
  }

  @Test
  void shouldAcceptKeyMovedIntoConstantWithSameValue() {
    // given
    final var golden =
        """
        private final StringProperty workerProp = new StringProperty("worker", "");
        """;
    final var source =
        """
        private static final StringValue WORKER_KEY = new StringValue("worker");
        private final StringProperty workerProp = new StringProperty(WORKER_KEY, "");
        """;

    // when - then
    assertThatCode(() -> validate(golden, source)).doesNotThrowAnyException();
  }

  @Test
  void shouldIgnoreFieldsThatAreNotProperties() {
    // given
    final var golden =
        """
        private final List<String> names = new ArrayList<>(List.of("a"));
        private final int count;
        """;
    final var source =
        """
        private final List<String> names = new ArrayList<>(List.of("b"));
        private final int count;
        """;

    // when - then
    assertThatCode(() -> validate(golden, source)).doesNotThrowAnyException();
  }

  @Test
  void shouldAcceptChainedCallOnPropertyWithSameKey() {
    // given
    final var golden =
        """
        private final StringProperty usernameProp = new StringProperty("username");
        """;
    final var source =
        """
        private final StringProperty usernameProp = new StringProperty("username").sanitized();
        """;

    // when - then
    assertThatCode(() -> validate(golden, source)).doesNotThrowAnyException();
  }

  @Test
  void shouldDetectChangedKeyOfFieldSharingItsNameWithNestedClassField() {
    // given
    final var golden =
        """
        private final IntegerProperty versionProp = new IntegerProperty("version");
        public static final class TransformerVersion extends UnpackedObject {
          private final IntegerProperty versionProp = new IntegerProperty("version");
        }
        """;
    final var source =
        """
        private final IntegerProperty versionProp = new IntegerProperty("processVersion");
        public static final class TransformerVersion extends UnpackedObject {
          private final IntegerProperty versionProp = new IntegerProperty("version");
        }
        """;

    // when - then
    assertThatThrownBy(() -> validate(golden, source))
        .hasMessage("Serialized key of versionProp changed from version to processVersion");
  }

  @Test
  void shouldDetectChangedKeyAssignedInConstructor() {
    // given
    final var golden =
        """
        private final LongProperty userTaskKeyProp;
        public UserTaskRecord() {
          userTaskKeyProp = new LongProperty("userTaskKey", -1);
        }
        """;
    final var source =
        """
        private final LongProperty userTaskKeyProp;
        public UserTaskRecord() {
          this.userTaskKeyProp = new LongProperty("taskKey", -1);
        }
        """;

    // when - then
    assertThatThrownBy(() -> validate(golden, source))
        .hasMessage("Serialized key of userTaskKeyProp changed from userTaskKey to taskKey");
  }

  @Test
  void shouldAcceptPropertyInitializationMovedIntoConstructor() {
    // given
    final var golden =
        """
        private final LongProperty userTaskKeyProp = new LongProperty("userTaskKey", -1);
        """;
    final var source =
        """
        private final LongProperty userTaskKeyProp;
        public UserTaskRecord() {
          userTaskKeyProp = new LongProperty("userTaskKey", -1);
        }
        """;

    // when - then
    assertThatCode(() -> validate(golden, source)).doesNotThrowAnyException();
  }

  @Test
  void shouldDetectPropertyDefaultsAccurately() {
    // given
    final var source =
        """
        private final EnumProperty<ValueType> enumNoDefault =
            new EnumProperty<>("enumNoDefault", ValueType.class);
        private final EnumProperty<ValueType> enumWithDefault =
            new EnumProperty<>("enumWithDefault", ValueType.class, ValueType.NULL_VAL);
        private final DocumentProperty docProp = new DocumentProperty("doc");
        private final AuthInfoProperty authInfoProp = new AuthInfoProperty("authInfo");
        private final StringProperty sanitizedWithDefault =
            new StringProperty("password", "").sanitized();
        private final StringProperty sanitizedNoDefault =
            new StringProperty("token").sanitized();
        private final LongProperty ctorNoDefaultThis;
        private final LongProperty ctorNoDefaultBare;
        private final LongProperty ctorWithDefaultThis;
        private final LongProperty ctorWithDefaultBare;
        private final EnumProperty<ValueType> ctorEnumNoDefault;
        private final DocumentProperty ctorDoc;
        public TestRecord() {
          this.ctorNoDefaultThis = new LongProperty("a");
          ctorNoDefaultBare = new LongProperty("b");
          this.ctorWithDefaultThis = new LongProperty("c", -1L);
          ctorWithDefaultBare = new LongProperty("d", -1L);
          this.ctorEnumNoDefault = new EnumProperty<>("e", ValueType.class);
          this.ctorDoc = new DocumentProperty("f");
        }
        public String unrelatedHelper() {
          return Optional.ofNullable("x").orElse("");
        }
        """;

    // when
    final var props = extractProperties(source, "TestRecord", name -> null);

    // then
    assertThat(props.get("enumNoDefault").hasDefault()).isFalse();
    assertThat(props.get("enumWithDefault").hasDefault()).isTrue();
    assertThat(props.get("docProp").hasDefault()).isTrue();
    assertThat(props.get("authInfoProp").hasDefault()).isTrue();
    assertThat(props.get("sanitizedWithDefault").hasDefault()).isTrue();
    assertThat(props.get("sanitizedNoDefault").hasDefault()).isFalse();
    assertThat(props.get("ctorNoDefaultThis").hasDefault()).isFalse();
    assertThat(props.get("ctorNoDefaultBare").hasDefault()).isFalse();
    assertThat(props.get("ctorWithDefaultThis").hasDefault()).isTrue();
    assertThat(props.get("ctorWithDefaultBare").hasDefault()).isTrue();
    assertThat(props.get("ctorEnumNoDefault").hasDefault()).isFalse();
    assertThat(props.get("ctorDoc").hasDefault()).isTrue();
  }

  @Test
  void shouldValidateNewEnumAndDocumentPropertyDefaults() {
    // given
    final var golden =
        """
        private final LongProperty keyProp = new LongProperty("key", -1L);
        """;
    final var enumWithoutDefault =
        golden
            + """
            private final EnumProperty<ValueType> typeProp =
                new EnumProperty<>("type", ValueType.class);
            """;
    final var documentWithImplicitDefault =
        golden
            + """
            private final DocumentProperty variablesProp = new DocumentProperty("variables");
            """;
    final var record = new RegisteredRecord(Path.of("TestRecord.java"), "TestRecord");

    // when - then
    assertThatThrownBy(
            () ->
                validateNewProperties(
                    record,
                    extractProperties(golden, "TestRecord", name -> null),
                    extractProperties(enumWithoutDefault, "TestRecord", name -> null),
                    Path.of("TestRecord.golden")))
        .hasMessageContaining("does not have a default value");
    assertThatThrownBy(
            () ->
                validateNewProperties(
                    record,
                    extractProperties(golden, "TestRecord", name -> null),
                    extractProperties(documentWithImplicitDefault, "TestRecord", name -> null),
                    Path.of("TestRecord.golden")))
        .hasMessageContaining("Update the golden file")
        .hasMessageNotContaining("does not have a default value");
  }

  @Test
  void shouldFailWhenDefaultedPropertyLosesDefault() {
    // given - then
    assertThatThrownBy(
            () ->
                validate(
                    """
                    private final LongProperty keyProp = new LongProperty("key", -1L);
                    """,
                    """
                    private final LongProperty keyProp = new LongProperty("key");
                    """))
        .hasMessage("Property keyProp lost its default value");

    assertThatThrownBy(
            () ->
                validate(
                    """
                    private final EnumProperty<ValueType> typeProp =
                        new EnumProperty<>("type", ValueType.class, ValueType.NULL_VAL);
                    """,
                    """
                    private final EnumProperty<ValueType> typeProp =
                        new EnumProperty<>("type", ValueType.class);
                    """))
        .hasMessage("Property typeProp lost its default value");

    assertThatThrownBy(
            () ->
                validate(
                    """
                    private final LongProperty keyProp = new LongProperty("key", -1L);
                    """,
                    """
                    private final LongProperty keyProp;
                    public TestRecord() {
                      this.keyProp = new LongProperty("key");
                    }
                    """))
        .hasMessage("Property keyProp lost its default value");
  }

  @Test
  void shouldAllowAddingDefaultToExistingProperty() {
    // given
    final var golden =
        """
        private final LongProperty keyProp = new LongProperty("key");
        """;
    final var source =
        """
        private final LongProperty keyProp = new LongProperty("key", -1L);
        """;

    // when - then
    assertThatCode(() -> validate(golden, source)).doesNotThrowAnyException();
  }

  @Test
  void shouldRetainMissingPropertyAndTypeChangeProtections() {
    // given
    final var golden =
        """
        private final LongProperty keyProp = new LongProperty("key", -1L);
        """;

    // when - then
    assertThatThrownBy(() -> validate(golden, ""))
        .hasMessage("Expected property keyProp from golden file to exist in source");
    assertThatThrownBy(
            () ->
                validate(
                    golden,
                    """
                    private final StringProperty keyProp = new StringProperty("key", "");
                    """))
        .hasMessage("Property keyProp type changed (golden: LongProperty, source: StringProperty)");
  }

  private static void validate(final String golden, final String source) {
    validateGoldenProperties(
        extractProperties(golden, "TestRecord", name -> null),
        extractProperties(source, "TestRecord", name -> null));
  }

  // --------------------------------------------------------------------------
  // Internal Data Models
  // --------------------------------------------------------------------------

  /**
   * @param key the serialized key, resolved to its string value; null if the field is not a
   *     property
   */
  private record Property(String name, String type, boolean hasDefault, String key) {}

  private record RegisteredRecord(Path sourcePath, String simpleName) {}
}
