# Spike: partition distribution in the browser via J2CL (and TeaVM)

Not for merge. Question: can the pure-Java logic that computes Zeebe's partition distribution be
transpiled to JavaScript, so a frontend (cf. the hand-written re-implementation in the docs-site
`PartitionDistributionVisualizer.js`, #53750) does not need a parallel TS/JS copy?

Short answer: **yes for the algorithm, but not with the J2CL tooling that is reachable from Maven
Central, which only accepts Java 8 syntax and a Java 8 API surface.** The real classes needed
~150 changed lines in 8 of 13 files to go through it. TeaVM compiled the same 13 files
**unmodified**. Both outputs are bit-for-bit equivalent to the JVM on 4200 test cases.

## What is compiled

Everything on the transitive closure of `RoundRobinPartitionDistributor` and
`ZoneAwarePartitionDistributor` (13 files, copied verbatim from the repo at build time):

|           Module            |                                                                                                        Files                                                                                                        |
|-----------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `cluster/`                  | `io/atomix/cluster/{MemberId,NodeId}`, `io/atomix/utils/{AbstractIdentifier,Identifier}`, `io/atomix/primitive/partition/PartitionMetadata`, `io/camunda/cluster/{PartitionId,ZoneLayout}`                          |
| `zeebe/dynamic-config/api/` | `PartitionDistributor`, `util/{RoundRobinPartitionDistributor,ZoneAwarePartitionDistributor,PartitionPriorityAssigner,ZoneSpecValidation}`, `state/PartitionDistributorConfig` (only its nested `ZoneSpec` is used) |

Nothing from `zeebe/broker` is needed. Third-party/JDK surface that matters: `guava` (one call,
`Sets.newHashSet()`), `slf4j-api` (one `Logger` in `ZoneAwarePartitionDistributor`), `jspecify`
annotations, `java.util.regex.Pattern` and `UUID` (`MemberId`, `NodeId`), records, a sealed
interface with a pattern-matching `switch`, `var`, `Stream.toList()`, `List.getFirst()`,
`String.formatted()`, `List/Set/Map.copyOf`.

`ZoneAwarePartitionDistributor` and the zone arithmetic in `ZoneLayout` are already in this closure,
so the zone-aware logic needs no extra work. Anything new that is pure Java (for example a
share-aware distributor) works the same way as long as it stays inside the constraints below.

## Layout

- `src/main/java/dev/camunda/spike/PartitionDistribution.java`: JsInterop facade. Only
  ints/booleans/strings cross the boundary; result is JSON.
  `distribute(partitions, replicationFactor, clusterSize, zones, zonedMembers)` and
  `members(clusterSize, zones, zonedMembers)`. `zones` is `""` (round robin) or
  `name:replicas:priority,...` (zone-aware).
- `patches/java8-j2cl.patch`: the complete delta between the real sources and what the J2CL
  toolchain accepts (see below). Applied on top of verbatim copies during the build.
- `shims/`: stubs for `org.slf4j.{Logger,LoggerFactory}` and `org.jspecify.annotations.*`.
- `jvm-reference/`: compiles the real, unmodified sources with javac 21 and runs them (the oracle).
- `teavm/`: same facade and the real sources compiled with TeaVM, no patch.
- `teavm-gradle/`: the same TeaVM compilation with the TeaVM Gradle plugin.
- `web/index.html`: the demo page. `scripts/compare.mjs`: JVM vs JS equivalence.
  `scripts/screenshot.cjs`: headless Playwright drive of the page.

## Run it

Needs JDK 21, Maven 3.9, GNU `patch`, Node 22 (Playwright only for the screenshot).

```sh
cd spikes/j2cl-partition-distribution
mvn package                                   # J2CL, ADVANCED_OPTIMIZATIONS -> target/js/partition-distribution.js
cp target/js/partition-distribution.js web/   # then open web/index.html (file:// works)
node scripts/compare.mjs                      # 4200 cases, real Java on the JVM vs the J2CL JS
(cd teavm && mvn package)                     # TeaVM variant -> teavm/target/js/
node scripts/compare.mjs teavm/target/js/partition-distribution-teavm.js
NODE_PATH=$(npm root -g) node scripts/screenshot.cjs /tmp 2   # needs playwright
```

## Findings

### J2CL tooling

- Maven Central has only the vertispan `j2cl-maven-plugin` (latest **0.22.0**, Nov 2023, transpiler
  `v20230718-1`). There is no `com.google.j2cl` artifact. Google's own J2CL is Bazel-only
  (`MODULE.bazel` at HEAD: `bazel_compatibility >= 8.9.0`).
- In the sandbox this was run in, Bazel was not obtainable (`releases.bazel.build` and `github.com`
  archives were blocked by the egress proxy; the only Bazel on npm is 2.1.0), so **current,
  Bazel-built J2CL was not run**. Everything about J2CL below is the Maven plugin 0.22.0 (JDK 21 to
  run it).
- Setup friction with the plugin (all worked around in `pom.xml`): turbine needs `guava` and the
  transpiler needs `org.jspecify:jspecify:0.2.0` (the old `org.jspecify.nullness` package) added as
  *plugin* dependencies, otherwise `NoClassDefFoundError` in the plugin realm; builds that fail leave
  the failure cached under `target/gwt3BuildCache`, so delete `target/` between experiments;
  `entrypoint`/`dependencyMode` are deprecated but still the only way to get ADVANCED pruning;
  ADVANCED removes everything not reachable, and `@JsType` members are *not* exported, so the public
  API is installed from `PartitionDistribution.native.js` with quoted keys.
- Build time (this machine): ~15 s with an empty `target/` (JRE emulation is transpiled each time),
  ~4 s incremental, ~45 s the very first time including plugin downloads.

### What the plugin rejects (exact errors)

The plugin's javac step is hardcoded to `--release=8` (`com.vertispan.j2cl.tools.Javac`,
`javacOptions.add("--release=8")`; `maven.compiler.*` properties are ignored). Unmodified sources fail with:

- `MemberId.java:211 pattern matching in instanceof is not supported in -source 8`
- `PartitionId.java:13 records are not supported in -source 8`
- `PartitionDistributorConfig.java:20 sealed classes are not supported in -source 8`, plus switch
  expressions / patterns in switch / switch rules at `:23-24`
- `var` in `RoundRobinPartitionDistributor`, `ZoneAwarePartitionDistributor`, `ZoneSpecValidation`,
  `ZoneLayout`
- after lowering the language level: `cannot find symbol` for `List.of()`, `List.copyOf`,
  `Set.copyOf`, `Map.copyOf`, `Stream.toList()`, `List.getFirst()`, `String.formatted(...)`, because
  user code is compiled against the Java 8 class library even though the JS runtime emulation has
  some of these
- `NullMarked.java: could not resolve field MODULE` (jspecify 1.0 uses `ElementType.MODULE`), and the
  transpiler itself: `@NullMarked annotation is not supported without enabling static analysis`
- `java.util.regex.Pattern` and `java.util.UUID` are not in the J2CL JRE emulation (`MemberId`,
  `NodeId`); `slf4j-api` (its `LoggerFactory` needs ClassLoader/ServiceLoader, which is what broke TeaVM)
  and Guava were not attempted on J2CL; they are stubbed/patched out instead.

### The patch (`patches/java8-j2cl.patch`, +150/-118 lines, 8 files)

|                                File                                 |                                                                                                            Change                                                                                                            |
|---------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `MemberId`, `NodeId`                                                | drop `@NullMarked`, `anonymous()` (UUID), the two `Pattern`s (replaced by a 12-line char loop `isValidZone`), `regex()`/`regexPattern()`, pattern `instanceof`                                                               |
| `PartitionId`                                                       | `record` expanded to a class                                                                                                                                                                                                 |
| `PartitionDistributorConfig`                                        | reduced to its nested `ZoneSpec` (now a class); the sealed hierarchy and `toDistributor()` are dropped                                                                                                                       |
| `RoundRobin...`, `ZoneAware...`, `ZoneSpecValidation`, `ZoneLayout` | `var` -> types; `toList()` -> `collect(toList())`; `getFirst()` -> `get(0)`; `List/Set/Map.copyOf` -> `unmodifiable...(new ...)`; `formatted` -> concatenation (same message text); `Sets.newHashSet()` -> `new HashSet<>()` |

No behavior is intentionally changed; the equivalence test below is what backs that up.

Checked by reading the current J2CL repo (HEAD, JRE sources only, not built): it has `Record`,
`List.of`, `Set/Map.copyOf`, but still no `Stream.toList()`, `List.getFirst()`, `String.formatted()`,
`UUID` or `java.util.regex`, so even with modern J2CL the `MemberId`/`NodeId` regex/UUID parts and a
handful of API calls would need touching.

### TeaVM (comparison, actually run)

`teavm/` compiles the same 13 files **verbatim** (TeaVM 0.17.1, works on JDK 21 bytecode; records,
sealed/switch patterns, regex, UUID, `String.formatted` all fine) with one exception: the real
`slf4j-api` `LoggerFactory` needs `ClassLoader`/`ServiceLoader` and fails the build
(`Method java.lang.ClassLoader.getResources ... was not found`, `Class
java.util.concurrent.LinkedBlockingQueue was not found`), so the two-class stub in `shims/org/slf4j`
is used instead. Guava's `Sets` compiled as is.

### Sizes

|                         Output                          |   Raw    | gzip -9 |
|---------------------------------------------------------|----------|---------|
| J2CL `ADVANCED_OPTIMIZATIONS`                           | 54.7 KB  | 16.4 KB |
| J2CL `BUNDLE` (unoptimized dev bundle, no tree shaking) | 4.04 MB  | 408 KB  |
| TeaVM `FULL`, minified                                  | 287.5 KB | 83.6 KB |

### Equivalence (JVM vs JS)

`scripts/compare.mjs` runs 4200 cases through the real Java classes on the JVM (JDK 21,
`jvm-reference/`) and through the JS, comparing the full JSON (partition id, primary, members, every
priority) as strings: 600 round-robin cases (cluster 1..10, RF 1..5, 12 partition counts) and 3600
zone-aware cases (10 zone layouts including 3 zones, uneven priorities, equal priorities, duplicate
zone, single zone; bare and zone-qualified brokers; RF equal to and one above the replica sum).
Result for both J2CL and TeaVM: **4200/4200 identical**. 2124 of these are error results
(`IllegalStateException`/`IllegalArgumentException` messages) which also match.

Not covered: very large inputs, `FixedPartitionDistributor` (lives in `zeebe/broker`), the
`PartitionReassigner`/`ZoneAwareAdditivePartitionReassigner` code in `zeebe/dynamic-config/impl`
used for scaling (not looked at, not in this closure), and member id layouts other than the
`ZoneLayout` slot arithmetic used by the facade.

### TeaVM via Gradle

`teavm-gradle/` is a standalone Gradle build (own `settings.gradle.kts`/`build.gradle.kts`, not wired
into the monorepo Gradle build or CI) that compiles the same unmodified sources, facade and slf4j stub
with the TeaVM Gradle plugin `org.teavm` **0.17.1** (the latest on the plugin portal and the same
version as the Maven path). The real sources are referenced through `srcDir(...)` plus an include
list, nothing is copied.

```sh
cd spikes/j2cl-partition-distribution/teavm-gradle
gradle generateJavaScript        # -> build/js/js/partition-distribution-teavm.js
gradle generateJavaScript -PteavmObfuscated=false -PteavmOpt=BALANCED   # other modes
cd .. && node scripts/compare.mjs teavm-gradle/build/js/js/partition-distribution-teavm.js
```

Tested with Gradle 8.14.3 and JDK 21.0.13 (no wrapper, see below).

|  Mode (`obfuscated`, `optimization`)  |    Raw    |  gzip -9  |
|---------------------------------------|-----------|-----------|
| minified, `AGGRESSIVE` (default here) | 287,467 B | 83,634 B  |
| minified, `BALANCED`                  | 234,906 B | 72,698 B  |
| minified, `NONE`                      | 263,946 B | 80,458 B  |
| readable, `AGGRESSIVE`                | 845,183 B | 130,539 B |
| readable, `NONE`                      | 684,440 B | 116,208 B |

- The minified `AGGRESSIVE` output is byte-for-byte identical to the Maven build's (`FULL`), so there
  is nothing to choose between the two on output quality. `BALANCED` is 18% smaller here, which is
  odd for a lower level (probably less inlining); not investigated.
- Build time (clean `build/`, warm dependency cache): 9 to 10 s with `--no-daemon` (including JVM and
  Gradle startup), 3.5 s with a warm daemon.
- Equivalence: `scripts/compare.mjs` on the Gradle-built JS gives **4200/4200 identical** to the JVM
  (2124 of them error results), as expected from identical output.
- `web/index.html` works with the Gradle-built file (headless Playwright, `scripts/screenshot.cjs`:
  table, zone-aware layout and error rendering all pass). TeaVM only defines a global `main()`, so the
  page now calls `main()` if it exists after loading the script (a no-op for the J2CL output).

Gradle vs Maven friction:

- Setup is small: apply `org.teavm`, put `teavm.libs.jso`/`jsoApis` on `implementation`, configure
  `teavm.js { mainClass = ...; obfuscated; optimization }`. No `build-helper` or include-list
  duplication in a compiler plugin: one `sourceSets.main.java` block with `srcDir` and `include`
  (includes apply to the whole source set, so the list covers the facade and the stub too).
- `teavm.org` was blocked by the sandbox proxy, so the docs page was not readable. The plugin API was
  taken from `javap` on `teavm-gradle-plugin-0.17.1.jar` instead; the plugin itself resolves fine from
  `plugins.gradle.org` and Maven Central.
- The task is called `generateJavaScript` and does not show up in `gradle tasks`; the output lands in
  `<outputDir>/js/`, one directory deeper than configured. `optimization` is `NONE|BALANCED|AGGRESSIVE`
  (Maven: `SIMPLE|ADVANCED|FULL`).
- No Gradle wrapper is committed: `gradle wrapper` needs `services.gradle.org`, which the sandbox
  blocked, so the build was run with the pre-installed Gradle 8.14.3 and the wrapper files were not
  generated.
- The JDK is selected through a `java.toolchain` of 21; with no JDK 21 installed and no toolchain
  resolver configured Gradle would fail instead of downloading one.
- Not tried: the dev server, source maps, the WasmGC target, `teavm.tests`.

## What this means for a share-aware distributor and for packaging

- New pure Java in the same closure would be picked up for free by the TeaVM build. With the Maven
  J2CL plugin it must additionally be Java 8 source/API-compatible (no `var`, records, `toList()`,
  `List.of`, `formatted`, regex, UUID, reflection); that constraint would need to be enforced in
  the source module (or by keeping the patch current), which is a real maintenance cost. With
  modern Bazel J2CL this is likely relaxed for syntax (records exist) but not verified here.
- The clean fix for either tool is a small dependency-free "pure core" module (no `slf4j`,
  Guava, regex, UUID; `ZoneSpec` and `PartitionId` as top-level types) that both the broker and the
  JS build consume. That removes the patch and the shims.
- Packaging: the output is one JS file with a trivial `zeebe.PartitionDistribution.distribute(...)`
  global (or wrap it as an ES module / npm package). Docusaurus (`monorepo-docs-site`) could load it
  as a static asset or import it from an npm package; none of this was tried.
- CI: a Maven job (JDK 21 + `mvn package` + the compare script; measured here ~15 s build with an
  empty `target/` plus ~5 s compare, plus plugin downloads) and, if kept, an npm publish step. The equivalence script is the guard against drift.

