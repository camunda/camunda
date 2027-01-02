/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value;

import static io.camunda.zeebe.protocol.impl.record.value.LegacyRecordSchemaExtractor.extractSchema;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.camunda.zeebe.msgpack.pojo.MsgpackBufferValue;
import io.camunda.zeebe.msgpack.value.BaseValue;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.Comparator;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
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

  private static final ObjectMapper OBJECT_MAPPER =
      new ObjectMapper()
          .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
          .enable(SerializationFeature.INDENT_OUTPUT)
          .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

  private static final TypeReference<Map<String, PropertySchema>> SCHEMA_TYPE =
      new TypeReference<>() {};

  private static final String RECORD_PACKAGE = "io.camunda.zeebe.protocol.impl.record";

  // --------------------------------------------------------------------------
  // Parameterized Test
  // --------------------------------------------------------------------------

  @ParameterizedTest
  @MethodSource("recordSources")
  void recordsShouldMatchGoldenFiles(final RegisteredRecord record) throws IOException {
    final Path goldenFile = GOLDEN_FILES_FOLDER.resolve(record.simpleName() + ".json");
    final var sourceProps = currentSchema(record);

    assertGoldenFileExists(record, goldenFile, sourceProps);

    final Map<String, PropertySchema> goldenProps = fromJson(Files.readString(goldenFile));

    validateGoldenProperties(goldenProps, sourceProps);
    validateNewProperties(record, goldenProps, sourceProps, goldenFile);
  }

  private static Map<String, PropertySchema> currentSchema(final RegisteredRecord record)
      throws IOException {
    final var source = Files.readString(record.sourcePath());
    if (source.lines().noneMatch(line -> line.startsWith("@MsgpackObject"))) {
      return extractSchema(source, record.simpleName(), RecordGoldenFilesTest::readSource);
    }

    final var generated =
        Path.of(
            System.getProperty("msgpack.generatedSources", "target/generated-sources/annotations"));
    final var pkg = Path.of("src/main/java").relativize(record.sourcePath().getParent());
    final var schema = generated.resolve(pkg).resolve(record.simpleName() + ".json");
    return fromJson(Files.readString(schema));
  }

  @Test
  void shouldHaveOnlyMatchingJsonGoldenFiles() throws IOException {
    final var expectedGoldenNames =
        recordSources().map(r -> r.simpleName() + ".json").collect(Collectors.toSet());
    try (final var files = Files.list(GOLDEN_FILES_FOLDER)) {
      final var actualFiles =
          files.map(p -> p.getFileName().toString()).collect(Collectors.toSet());
      assertThat(actualFiles).containsExactlyInAnyOrderElementsOf(expectedGoldenNames);
    }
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
          .filter(RecordGoldenFilesTest::isMsgpackRecord)
          .map(path -> new RegisteredRecord(path, stripExtension(path.getFileName().toString())))
          .sorted(Comparator.comparing(RegisteredRecord::simpleName))
          .toList()
          .stream();
    }
  }

  /**
   * Checking the compiled class follows the hierarchy through intermediate base classes and ignores
   * type-parameter bounds.
   */
  private static boolean isMsgpackRecord(final Path path) {
    final var type = loadRecordClass(path);
    return BaseValue.class.isAssignableFrom(type)
        || MsgpackBufferValue.class.isAssignableFrom(type);
  }

  private static Class<?> loadRecordClass(final Path path) {
    final var relativePath = RECORDS_FOLDER.relativize(path);
    final var parent = relativePath.getParent();
    final var packageName =
        parent == null
            ? RECORD_PACKAGE
            : RECORD_PACKAGE + "." + parent.toString().replace(File.separatorChar, '.');
    final var className = packageName + "." + stripExtension(path.getFileName().toString());
    try {
      return Class.forName(className, false, RecordGoldenFilesTest.class.getClassLoader());
    } catch (final ClassNotFoundException e) {
      throw new IllegalStateException("Cannot load record class " + className, e);
    }
  }

  // --------------------------------------------------------------------------
  // Assertions
  // --------------------------------------------------------------------------

  private static void assertGoldenFileExists(
      final RegisteredRecord record,
      final Path goldenFile,
      final Map<String, PropertySchema> sourceProps) {
    if (!Files.exists(goldenFile)) {
      LOG.error("Golden file for {} does not exist.", record.simpleName());
      warnAboutGoldenFileChanges();
      printGoldenFileInstructions(goldenFile, sourceProps);
    }
    assertThat(goldenFile.toFile())
        .describedAs("Expected golden file for %s", record.simpleName())
        .exists();
  }

  private static void validateGoldenProperties(
      final Map<String, PropertySchema> goldenProps,
      final Map<String, PropertySchema> sourceProps) {

    for (final var entry : goldenProps.entrySet()) {
      final var key = entry.getKey();
      final var golden = entry.getValue();
      if (!sourceProps.containsKey(key)) {
        warnAboutGoldenFileChanges();
        fail("Expected property %s from golden file to exist in source", key);
      }
      final var source = sourceProps.get(key);
      if (!source.type().equals(golden.type())) {
        warnAboutGoldenFileChanges();
        fail(
            "Property %s type changed (golden: %s, source: %s)", key, golden.type(), source.type());
      }
      if (golden.hasDefault() && !source.hasDefault()) {
        warnAboutGoldenFileChanges();
        fail("Property %s lost its default value", key);
      }
    }
  }

  private static void validateNewProperties(
      final RegisteredRecord record,
      final Map<String, PropertySchema> goldenProps,
      final Map<String, PropertySchema> sourceProps,
      final Path goldenFile) {

    final var newKeys =
        sourceProps.keySet().stream().filter(key -> !goldenProps.containsKey(key)).toList();
    if (newKeys.isEmpty()) {
      return;
    }
    warnAboutGoldenFileChanges();
    for (final var key : newKeys) {
      if (!sourceProps.get(key).hasDefault()) {
        fail(
            "New property %s on %s does not have a default value. To maintain backward compatibility, either add a default value or remove the property.",
            key, record.simpleName());
      }
    }
    printGoldenFileInstructions(goldenFile, sourceProps);
    fail(
        "New properties %s on %s detected. Update the golden file %s to reflect this change.",
        newKeys, record.simpleName(), goldenFile);
  }

  // --------------------------------------------------------------------------
  // JSON Serialization & Helpers
  // --------------------------------------------------------------------------

  static String toJson(final Map<String, PropertySchema> schema) {
    try {
      return OBJECT_MAPPER.writeValueAsString(schema) + "\n";
    } catch (final JsonProcessingException e) {
      throw new UncheckedIOException("Failed to serialize golden schema JSON", e);
    }
  }

  static Map<String, PropertySchema> fromJson(final String json) {
    try {
      return Collections.unmodifiableMap(OBJECT_MAPPER.readValue(json, SCHEMA_TYPE));
    } catch (final JsonProcessingException e) {
      throw new UncheckedIOException("Failed to parse golden schema JSON", e);
    }
  }

  private static void warnAboutGoldenFileChanges() {
    LOG.warn(
        """
        ====================================================================
        Record classes are part of the protocol and must remain compatible across versions.
        Golden schema files exist to make changes explicit and to ensure backward compatibility
        is carefully reviewed before being accepted.

        Incompatible changes can break replay, interoperability between cluster
        members, or upgrades. Golden files help reviewers detect unintended protocol
        modifications and force deliberate updates.

        If this test fails, consider the following scenarios:

        1) You added a new property:
           - Add a safe default value so older versions can continue to operate.
           - Review and add the new JSON entry to the record's golden schema file.

        2) You removed a property, changed its key/type, or removed its default value:
           - These are breaking protocol changes and must not be done without an explicit
             compatibility plan. Properties in records may only be modified if they have not
             yet been released.

        3) Golden file is missing for a new record:
           - Review and create the JSON golden file printed below.
        """);
  }

  private static void printGoldenFileInstructions(
      final Path goldenFilePath, final Map<String, PropertySchema> expectedSchema) {
    LOG.info(
        "After reviewing the protocol change, update {} with:\n{}",
        goldenFilePath.toAbsolutePath(),
        toJson(expectedSchema));
  }

  private static String stripExtension(final String filename) {
    return filename.replaceAll("\\.java$", "");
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
  // Unit Tests
  // --------------------------------------------------------------------------

  @Test
  void shouldDetectChangedKeyAcrossLiteralStringValueAndConstants() {
    // given - literal key change
    assertThatThrownBy(
            () ->
                validate(
                    """
                    private final LongProperty userTaskKeyProp = new LongProperty("userTaskKey", -1);
                    """,
                    """
                    private final LongProperty userTaskKeyProp = new LongProperty("taskKey", -1);
                    """))
        .hasMessage("Expected property userTaskKey from golden file to exist in source");

    // given - StringValue key change
    assertThatThrownBy(
            () ->
                validate(
                    """
                    private final EnumProperty<BpmnElementType> elementTypeProp =
                        new EnumProperty<>(
                            new StringValue("elementType"), BpmnElementType.class, BpmnElementType.UNSPECIFIED);
                    """,
                    """
                    private final EnumProperty<BpmnElementType> elementTypeProp =
                        new EnumProperty<>(
                            new StringValue("type"), BpmnElementType.class, BpmnElementType.UNSPECIFIED);
                    """))
        .hasMessage("Expected property elementType from golden file to exist in source");

    // given - nested constant key change
    assertThatThrownBy(
            () ->
                validate(
                    """
                    public static final String START_TIME = "timestamp";
                    private static final StringValue START_TIME_KEY = new StringValue(START_TIME);
                    private final LongProperty startTimeProp = new LongProperty(START_TIME_KEY, -1L);
                    """,
                    """
                    public static final String START_TIME = "startTime";
                    private static final StringValue START_TIME_KEY = new StringValue(START_TIME);
                    private final LongProperty startTimeProp = new LongProperty(START_TIME_KEY, -1L);
                    """))
        .hasMessage("Expected property timestamp from golden file to exist in source");

    // given - cross-file constant key change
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
    assertThatThrownBy(
            () ->
                validateGoldenProperties(
                    extractSchema(record, "TestRecord", goldenRecords),
                    extractSchema(record, "TestRecord", sourceRecords)))
        .hasMessage("Expected property bpmnProcessId from golden file to exist in source");
  }

  @Test
  void shouldAcceptImplementationRefactoringsPreservingLogicalSchema() {
    // key moved into constant, field renamed, exact default changed, chained .sanitized()
    assertThatCode(
            () ->
                validate(
                    """
                    private final StringProperty workerProp = new StringProperty("worker", "");
                    private final LongProperty keyProp = new LongProperty("key", -1L);
                    private final StringProperty usernameProp = new StringProperty("username");
                    private final List<String> names = new ArrayList<>(List.of("a"));
                    private final int count;
                    """,
                    """
                    private static final StringValue WORKER_KEY = new StringValue("worker");
                    private final StringProperty renamedWorker = new StringProperty(WORKER_KEY, "other");
                    private final LongProperty keyProp;
                    private final StringProperty usernameProp = new StringProperty("username").sanitized();
                    private final List<String> names = new ArrayList<>(List.of("b"));
                    private final int count;
                    public TestRecord() {
                      keyProp = new LongProperty("key", 0L);
                    }
                    """))
        .doesNotThrowAnyException();

    // unordered JSON key comparison
    final var goldenJson =
        """
        {
          "z": {"type": "long", "hasDefault": true},
          "a": {"type": "string", "hasDefault": false}
        }
        """;
    final var source =
        """
        private final StringProperty aProp = new StringProperty("a");
        private final LongProperty zProp = new LongProperty("z", 42L);
        """;
    assertThatCode(
            () ->
                validateGoldenProperties(
                    fromJson(goldenJson), extractSchema(source, "TestRecord", name -> null)))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldScopeNestedClassesAndFlagDuplicateOrUnresolvedKeys() {
    // nested class field with same serialized key as outer class
    final var golden =
        """
        private final IntegerProperty versionProp = new IntegerProperty("version");
        public static final class TransformerVersion extends UnpackedObject {
          private final IntegerProperty slotIdProp = new IntegerProperty("slotId");
          private final IntegerProperty versionProp = new IntegerProperty("version");
        }
        """;
    final var goldenSchema = extractSchema(golden, "ProcessRecord", name -> null);
    assertThat(goldenSchema)
        .containsOnlyKeys("version", "TransformerVersion.slotId", "TransformerVersion.version");

    final var changedOuter =
        """
        private final IntegerProperty versionProp = new IntegerProperty("processVersion");
        public static final class TransformerVersion extends UnpackedObject {
          private final IntegerProperty slotIdProp = new IntegerProperty("slotId");
          private final IntegerProperty versionProp = new IntegerProperty("version");
        }
        """;
    assertThatThrownBy(
            () ->
                validateGoldenProperties(
                    goldenSchema, extractSchema(changedOuter, "ProcessRecord", name -> null)))
        .hasMessage("Expected property version from golden file to exist in source");

    // same-scope duplicate serialized key must not collide silently
    assertThatThrownBy(
            () ->
                extractSchema(
                    """
                    private final IntegerProperty aProp = new IntegerProperty("dup", 1);
                    private final IntegerProperty bProp = new IntegerProperty("dup", 2);
                    """,
                    "TestRecord",
                    name -> null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Duplicate schema key 'dup'");

    // unresolved serialized key expression must be flagged
    assertThatThrownBy(
            () ->
                extractSchema(
                    """
                    private final StringProperty xProp = new StringProperty(UNKNOWN_CONST, "");
                    """,
                    "TestRecord",
                    name -> null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Cannot resolve serialized key expression 'UNKNOWN_CONST'");
  }

  @Test
  void shouldRejectIncompleteOrDuplicateGoldenProperties() {
    // given
    final var property = "\"id\":{\"type\":\"long\",\"hasDefault\":true}";

    // when - then
    assertThatThrownBy(() -> fromJson("{" + property + "," + property + "}"))
        .isInstanceOf(UncheckedIOException.class);
    assertThatThrownBy(() -> fromJson("{\"id\":{\"type\":\"long\"}}"))
        .isInstanceOf(UncheckedIOException.class);
  }

  @Test
  void shouldRejectUnsupportedPropertyInitializers() {
    // given
    final var source = "private final LongProperty id = createIdProperty();";

    // when - then
    assertThatThrownBy(() -> extractSchema(source, "TestRecord", name -> null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("property 'id' in TestRecord");
  }

  @Test
  void shouldResolveConstructorAssignmentsInTheirOwnClass() {
    // given
    final var source =
        """
        private final LongProperty id;
        Outer() { id = new LongProperty("outer"); }
        static class Inner {
          private final LongProperty id;
          Inner() { id = new LongProperty("inner"); }
        }
        """;

    // when
    final var schema = extractSchema(source, "Outer", name -> null);

    // then
    assertThat(schema).containsOnlyKeys("outer", "Inner.inner");
  }

  @Test
  void shouldNormalizeLogicalTypesAndIgnoreUnkeyedFields() {
    // given
    final var source =
        """
        private final LongProperty a = new LongProperty("a", -1L);
        private final IntegerProperty b = new IntegerProperty("b", 0);
        private final BooleanProperty c = new BooleanProperty("c", false);
        private final StringProperty d = new StringProperty("d", "");
        private final BinaryProperty e = new BinaryProperty("e");
        private final DocumentProperty f = new DocumentProperty("f");
        private final PackedProperty g = new PackedProperty("g");
        private final AuthInfoProperty h = new AuthInfoProperty("h");
        private final EnumProperty<ValueType> i = new EnumProperty<>("i", ValueType.class, ValueType.NULL_VAL);
        private final ObjectProperty<JobResult> j = new ObjectProperty<>("j", new JobResult());
        private final ArrayProperty<StringValue> k = new ArrayProperty<>("k", StringValue::new);
        private final ArrayProperty<ArrayValue<LongValue>> l =
            new ArrayProperty<>("l", () -> new ArrayValue<>(LongValue::new));
        private final ArrayProperty<JobRecord> m = new ArrayProperty<>("m", JobRecord::new);
        private final MsgPackWriter commandValueWriter = new MsgPackWriter();
        private final int unkeyedCount = 0;
        """;

    // when
    final var schema = extractSchema(source, "TestRecord", name -> null);

    // then
    assertThat(schema.get("a")).isEqualTo(new PropertySchema("long", true));
    assertThat(schema.get("b")).isEqualTo(new PropertySchema("int", true));
    assertThat(schema.get("c")).isEqualTo(new PropertySchema("boolean", true));
    assertThat(schema.get("d")).isEqualTo(new PropertySchema("string", true));
    assertThat(schema.get("e")).isEqualTo(new PropertySchema("binary", false));
    assertThat(schema.get("f")).isEqualTo(new PropertySchema("document", true));
    assertThat(schema.get("g")).isEqualTo(new PropertySchema("raw", false));
    assertThat(schema.get("h")).isEqualTo(new PropertySchema("object<AuthInfo>", true));
    assertThat(schema.get("i")).isEqualTo(new PropertySchema("enum<ValueType>", true));
    assertThat(schema.get("j")).isEqualTo(new PropertySchema("object<JobResult>", true));
    assertThat(schema.get("k")).isEqualTo(new PropertySchema("list<string>", true));
    assertThat(schema.get("l")).isEqualTo(new PropertySchema("list<list<long>>", true));
    assertThat(schema.get("m")).isEqualTo(new PropertySchema("list<object<JobRecord>>", true));
    assertThat(schema)
        .containsOnlyKeys("a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k", "l", "m");
  }

  @Test
  void shouldDetectPropertyDefaultsAccurately() {
    // given
    final var source =
        """
        private final EnumProperty<ValueType> enumNoDefault =
            new EnumProperty<>("enumNoDefault", ValueType.class /*, ValueType.NULL_VAL */);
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
    final var schema = extractSchema(source, "TestRecord", name -> null);

    // then
    assertThat(schema.get("enumNoDefault").hasDefault()).isFalse();
    assertThat(schema.get("enumWithDefault").hasDefault()).isTrue();
    assertThat(schema.get("doc").hasDefault()).isTrue();
    assertThat(schema.get("authInfo").hasDefault()).isTrue();
    assertThat(schema.get("password").hasDefault()).isTrue();
    assertThat(schema.get("token").hasDefault()).isFalse();
    assertThat(schema.get("a").hasDefault()).isFalse();
    assertThat(schema.get("b").hasDefault()).isFalse();
    assertThat(schema.get("c").hasDefault()).isTrue();
    assertThat(schema.get("d").hasDefault()).isTrue();
    assertThat(schema.get("e").hasDefault()).isFalse();
    assertThat(schema.get("f").hasDefault()).isTrue();
  }

  @Test
  void shouldValidateNewEnumAndDocumentPropertyDefaults() {
    // given
    final var golden =
        """
        private final LongProperty keyProp = new LongProperty("key", -1L);
        """;
    final var documentWithImplicitDefault =
        golden
            + """
            private final DocumentProperty variablesProp = new DocumentProperty("variables");
            """;
    final var enumWithoutDefault =
        documentWithImplicitDefault
            + """
            private final EnumProperty<ValueType> typeProp =
                new EnumProperty<>("type", ValueType.class);
            """;
    final var record = new RegisteredRecord(Path.of("TestRecord.java"), "TestRecord");

    // when - then
    assertThatThrownBy(
            () ->
                validateNewProperties(
                    record,
                    extractSchema(golden, "TestRecord", name -> null),
                    extractSchema(enumWithoutDefault, "TestRecord", name -> null),
                    Path.of("TestRecord.json")))
        .hasMessageContaining("does not have a default value");
    assertThatThrownBy(
            () ->
                validateNewProperties(
                    record,
                    extractSchema(golden, "TestRecord", name -> null),
                    extractSchema(documentWithImplicitDefault, "TestRecord", name -> null),
                    Path.of("TestRecord.json")))
        .hasMessageContaining("Update the golden file")
        .hasMessageNotContaining("does not have a default value");
  }

  @Test
  void shouldFailWhenDefaultedPropertyLosesDefaultAndAllowAddingDefault() {
    // losing default fails (inline, enum, constructor-assigned)
    assertThatThrownBy(
            () ->
                validate(
                    """
                    private final LongProperty keyProp = new LongProperty("key", -1L);
                    """,
                    """
                    private final LongProperty keyProp = new LongProperty("key");
                    """))
        .hasMessage("Property key lost its default value");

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
        .hasMessage("Property type lost its default value");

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
        .hasMessage("Property key lost its default value");

    // adding default is allowed
    assertThatCode(
            () ->
                validate(
                    """
                    private final LongProperty keyProp = new LongProperty("key");
                    """,
                    """
                    private final LongProperty keyProp = new LongProperty("key", -1L);
                    """))
        .doesNotThrowAnyException();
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
        .hasMessage("Expected property key from golden file to exist in source");
    assertThatThrownBy(
            () ->
                validate(
                    golden,
                    """
                    private final StringProperty keyProp = new StringProperty("key", "");
                    """))
        .hasMessage("Property key type changed (golden: long, source: string)");
  }

  private static void validate(final String golden, final String source) {
    validateGoldenProperties(
        extractSchema(golden, "TestRecord", name -> null),
        extractSchema(source, "TestRecord", name -> null));
  }

  // --------------------------------------------------------------------------
  // Internal Data Models
  // --------------------------------------------------------------------------

  record PropertySchema(String type, boolean hasDefault) {}

  private record RegisteredRecord(Path sourcePath, String simpleName) {}
}
