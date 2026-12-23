# Zeebe Msgpack Codegen

Generates msgpack codecs for plain data classes, so that state values do not have to be
`UnpackedObject`s (where the in-memory model and the codec are the same property tree).

```java
@MsgpackObject
public final class Foo extends MsgpackBufferValue<Foo> implements DbValue {
  long key = -1L;                         // the default is the field initializer
  String name = "";
  final List<String> ids = new ArrayList<>();
  final Bar bar = new Bar();              // another @MsgpackObject, or a BaseValue
  final UnknownProperties unknownProperties = new UnknownProperties();

  @Override protected MsgpackCodec<Foo> codec() { return FooCodec.INSTANCE; }
  @Override protected MsgpackOps<Foo> ops() { return FooOps.INSTANCE; }
  // nothing else: FooCodec and FooOps are generated
}
```

## How it works

- The annotation processor generates a stateless `<Name>Codec implements MsgpackCodec<Name>` per
  `@MsgpackObject` (`write`, `getLength`, `read`). The caller owns the `MsgPackWriter`/`MsgPackReader`.
- The processor also writes `<Name>.json` next to the generated Java sources in the same package
  (`build/generated/sources/annotationProcessor/java/main/` in Gradle,
  `target/generated-sources/annotations/` in Maven). This build artifact describes each stored
  key, for example `"jobKind": {"type": "enum<JobKind>", "hasDefault": true}`.
  Keys are sorted for review, not to specify wire order. The schema records whether a default
  exists, not its value. It is not a runtime resource and does not update checked-in golden files.
- Defaults are the field initializers. The processor also generates a `<Name>Ops` with the other
  operations on the class: `reset`, which copies the defaults from a prototype instance (plain field
  assignments, no reflection), `copy`, `equals`, `hashCode` and `toString`. Like the codec,
  `NameOps` implements `MsgpackOps<Name>` directly and exposes a single `INSTANCE`.
- A nested value is the exception: `reset` calls its own `reset()`, so its default is the default
  of its type, and a field initializer that changes it, like `new StringValue("label")` or a
  nested POJO set up with other values, is lost on the first reset. A nested `ObjectProperty` behaves
  the same: it resets its value to the defaults of its type.
- Resetting belongs to the class: it must be `Recyclable`, and `reset()` is called before every
  read, so properties missing in the input keep their default. `MsgpackBufferValue` implements it by
  calling the generated ops. `MsgpackCodec<T extends Recyclable>` and the processor make a class
  that is not `Recyclable` fail compilation.
- `@MsgpackObject` and the field annotations are in the package
  `io.camunda.zeebe.msgpack.pojo.annotation`. Import them with
  `import io.camunda.zeebe.msgpack.pojo.annotation.*;`.
- The codec stores every non-static field under its field name, in declaration order. `@Ignore`
  excludes a field. `@Key("key")` sets a different key. The key names and their order are the
  stored format.
- Supported field types: `long`, `int`, `boolean`, `String`,
  `RequiredLong`/`RequiredInt` and `@Nullable Long`/`Integer`/`Boolean` (no default, see below),
  `DirectBuffer`/`UnsafeBuffer`/`RequiredBuffer` (string, binary,
  raw msgpack, or a document), enums (stored by `toString()`, read by `name()`, so `toString()` must
  not be overridden, and no constant may have a body), `List<String>`, `List<DirectBuffer>`,
  `List<Long>`, `List<Integer>` (read with the range
  check of an `int`), lists of these lists to any depth (`List<List<Long>>`, ..., which start empty, as
  the generated class checks on reset: the inner lists would be shared by every reset), agrona's
  `IntArrayList`/`LongArrayList` (unboxed, prefer them over `List<Long>`), other
  `@MsgpackObject`s and `BaseValue`s, and lists of those (`List<Item>`, replacing an `ArrayProperty` of
  objects, also nested: `List<List<Item>>`).
- Use `String` when callers need text. The codec decodes UTF-8 once per read, so getters return
  the same string even after the input buffer is reused. Writing encodes it again. Use a buffer
  when callers work with bytes or usually forward the value without inspecting it. Both use the
  same msgpack string format as `StringProperty`. Java strings reject malformed UTF-8 on read;
  keep a buffer if the original bytes must be preserved even when they are not valid UTF-8.
- `@Raw` embeds an already encoded msgpack value and replaces `PackedProperty`. Use it on a
  buffer field instead of `PackedValue`, which can write zero bytes after reset. The processor
  rejects `PackedValue` and its subclasses as fields or list elements. Declare the specific legacy
  type rather than `BaseValue` so the processor can check this.
- List elements must be non-null at every nesting level. The processor rejects `@Nullable`
  on element types.
- `@Document` replaces `DocumentProperty`. The codec stores the document as a msgpack binary that
  holds a map. It reads a nil or empty value as the empty map, and it rejects any other value that
  is not a map. The usual default is `DocumentValue.EMPTY_DOCUMENT`, which, like
  every default buffer, must never be modified. A setter that has to keep the guarantee of
  `DocumentProperty#setValue` calls `DocumentValue.normalize(buffer)`, which normalizes and validates.
- A `List<Item>` of `@MsgpackObject`s or `BaseValue`s, or a list of such lists, is a `final` field
  that starts empty (the generated class checks it on reset: the items are owned by one list, so a
  default with items would be shared). It is stored as a msgpack array of maps, like an `ArrayProperty`.
  `Item` needs a public constructor without parameters. Like `ArrayProperty`, the generated reader
  clears and reuses the list but creates a new item for each element.
- The class must be top-level and keys must be unique. Implement `Recyclable` without a
  superclass or extend `MsgpackBufferValue` directly. Other interfaces are allowed, but the
  processor rejects any other superclass, even if it declares no fields.
- Fields are read and written directly, so they must not be `private`. Holders, nested objects,
  lists and `UnsafeBuffer` fields must be `final`: the codec updates them in place. Other fields
  must not be `final`: the codec replaces them on read.
- A key missing in the input keeps the default.
- A property without a default starts unset. Use a `final` holder (`RequiredLong`, `RequiredInt`
  or `RequiredBuffer`) or a `@Nullable` field (`Long`, `Integer`, `Boolean`, `String`, enum or `DirectBuffer`)
  with no initializer. Holders track presence separately from the value. For nullable fields,
  `null` means unset. With a default, use a primitive instead of a boxed type.
- For a required buffer on a frequently reused instance, declare e.g.
  `@Binary final RequiredBuffer value = new RequiredBuffer();`. The holder costs one extra object
  per instance but reuses the same view on every read. An empty binary is set, not missing.
  `value.set(buffer, offset, length)` takes a view without copying bytes. The view returned by
  `value.get()` changes when the holder is reused. A `@Nullable DirectBuffer` instead allocates
  a new view on each read.
- The processor rejects `@Nullable` on a primitive, on a holder, on an `UnsafeBuffer` or on a nested
  value, a holder that is not `final`, and a `Boolean`, `Long` or `Integer` that is not
  `@Nullable`.
- In a `@NullMarked` class, getters for `@Nullable` fields are non-null and return
  `Decoding.required(field, "key")`, so
  NullAway forces the check and an unset value fails with the `MsgpackPropertyException` of the
  `getValue()` of a legacy property ("Expected a value or default value to be specified, but has
  nothing").
- The unset properties behave like those of an `UnpackedObject`: `write` and `getLength` fail with
  the `MsgpackPropertyException` of the first one that is unset ("Expected a value or default
  value to be set before writing, but has nothing", and "... to be specified, ..." for the
  length), before anything is written. `read` fails with "Property 'key' has no valid value" if
  the key is missing (`reset` makes every one unset again), and `get()` of an unset holder fails
  with an `IllegalStateException` with the message of the legacy `getValue`. `toString` leaves an
  unset property out together with its comma, like `ObjectValue#toString`.
  `copyFrom` copies unset generated properties too. Legacy `BaseValue` children and list items
  must be writable: copying them serializes them, so an unset required property can fail the copy.
  `equals` fails with the `MsgpackPropertyException` of the
  legacy `getValue()` if a property of either value is unset (not if both are the same instance),
  like `UnpackedObject#equals`; `hashCode` does not fail.
- A buffer field with a default needs an initializer. `reset` assigns (or
  wraps) the default of a shared prototype instance, so a default buffer must never be modified in
  place. Non-nullable `String` and enum fields also need an initializer. If assigned `null`,
  `write` and `getLength` fail like for an unset property.
- Generated code calls `ChildCodec.INSTANCE` for a nested POJO and calls `read`, `write` and
  `getEncodedLength` directly on a nested `BaseValue`. This also applies to list items.
  `MsgpackBufferValue` declares abstract `codec()` and `ops()`, which every
  POJO overrides to return `FooCodec.INSTANCE` and `FooOps.INSTANCE`. They must not be called from
  the constructor: `FooOps` creates its defaults with `new Foo()` in its static initializer.
- `copyFrom(source)` of `MsgpackBufferValue` (`NameOps.INSTANCE.copy(source, target)`) is a deep copy of the
  stored properties. The target shares no mutable state with the source. It copies buffer bytes
  and list items, but can share immutable Java strings. A nested value that
  is not a POJO and has no copy of its own is copied by writing it to a new array and reading it
  back. Generated ops do not copy `@Ignore`d fields. For nested `MsgpackBufferValue` fields and
  list items, the parent calls the child's `copyFrom`, so an override can call `super` and
  invalidate derived state. For plain `Recyclable` POJOs the parent calls `ChildOps.INSTANCE.copy`
  directly; avoid caching derived values in those classes.
- `equals` and `hashCode` of `MsgpackBufferValue` (`NameOps.INSTANCE.equals`/`hashCode`) compare the stored
  properties by content, like `UnpackedObject` does: buffers by their bytes, lists by
  their elements, unknown properties by their bytes. A nested `BaseValue` is compared with its
  own `equals`, like `UnpackedObject` does. `hashCode` does not look inside a nested
  `BaseValue` (an `UnpackedObject`), only at the size of a list of them: their own `hashCode` is not
  consistent with their `equals`, and equal values must hash alike. Unlike `UnpackedObject`, an instance is
  only equal to one of exactly the same class. `@Ignore`d fields are not compared: a class with such
  state overrides both methods.
- `toString` of `MsgpackBufferValue` prints the stored properties as JSON in the format of
  `UnpackedObject`: `{"key":value,...}` in declaration order, strings and enums quoted, binaries and
  documents as quoted base64, raw values as `"[packed value (length=n)]"`, and the entries of unknown
  properties last, in the same form. A field annotated `@Sanitized` prints
  `"***"` instead of its value, also when its POJO is nested in another one (a nested
  `UnpackedObject` only masks at the top level). The stored format is not affected.
- Keys of a newer version that this class does not declare are unknown properties. The class keeps
  them in `UnknownProperties` as views of the encoded key/value pairs, even when known keys
  separate them. As with buffer fields, use `copyFrom` before reusing the input bytes if the
  value must outlive them. The codec writes the entries back, so a read-modify-write by an older
  version does not drop them. `UnpackedObject` also keeps them. By default, a `@MsgpackObject` must
  have exactly one `final` field of the type `UnknownProperties`. The processor finds this field by
  its type. Compilation fails if the class has no such field, more than one, or one that is not
  `final`.
- `@MsgpackObject(unknownProperties = false)` makes the codec skip unknown properties when it reads.
  Thus it does not write them back. The class must not have an `UnknownProperties` field.
  Compilation fails otherwise. Use this setting only for a value that never has keys of a newer
  version.
- Buffer fields are read as views on the source buffer, like `StringProperty`,
  `BinaryProperty` and `PackedProperty`: nothing is copied, so they are only valid while the source
  buffer is not reused. Nested `BaseValue`s are read by reference to it as well.
  When a setter receives a reusable buffer wrapper, take a view of its current slice (for example,
  `new UnsafeBuffer(buffer, offset, length)`) rather than retaining the wrapper. This protects
  against the caller rewrapping it, not against changes to the underlying bytes.
- `MsgpackBufferValue` is a temporary bridge for classes that still have to be a `DbValue`. It uses
  a per-thread reader and writer.

## Writing a new class

- Wire the module once: Gradle needs `implementation(project(":zeebe-msgpack-codegen"))` and
  `annotationProcessor(project(":zeebe-msgpack-codegen"))`, Maven the `zeebe-msgpack-codegen`
  dependency and an entry in the `annotationProcessorPaths` of the compiler plugin. The
  `microbenchmarks` module shows both. The generated `FooCodec` and `FooOps` are in
  `build/generated/sources/annotationProcessor/java/main/` (Gradle); `FooCodec` declares the keys
  in the stored order.
- Field initializers must not have side effects, and the class should not need a constructor. If it
  has one, it must not call `reset`, `copyFrom`, `equals`, `hashCode`, `toString`, `codec()` or
  `ops()`: `FooOps` creates its defaults with `new Foo()` in its static initializer, so such a call
  throws a `NullPointerException` there, and every later use of the class fails with
  `NoClassDefFoundError`. A no-argument constructor must stay reachable from the package.
- A class with `@Ignore`d state overrides `reset()` as `super.reset()` followed by the reset
  of that state, like `copyFrom`, `equals` and `hashCode`.
- For a `long` or `int` without a default, use a `RequiredLong`/`RequiredInt` holder.
- A `@MsgpackObject` is not a `BaseValue`, so an `UnpackedObject` cannot hold it in an
  `ObjectProperty` or `ArrayProperty`. The class that holds it must be a `@MsgpackObject` too.

`microbenchmarks/.../msgpack/StateValueBenchmark` compares generated codecs with the engine's
`VariableInstance` and the protocol's `BatchOperationChunkRecord` (4 or 64 items), plus two
synthetic records. Use the JMH `gc` profiler to compare allocation per operation.
