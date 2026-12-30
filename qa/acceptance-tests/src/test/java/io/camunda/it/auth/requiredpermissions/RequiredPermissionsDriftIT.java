/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth.requiredpermissions;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.OwnerType;
import io.camunda.client.api.search.enums.PermissionType;
import io.camunda.client.api.search.enums.ResourceType;
import io.camunda.it.auth.requiredpermissions.RequiredPermissionsDriftRecipes.Request;
import io.camunda.it.auth.requiredpermissions.RequiredPermissionsSpec.Pair;
import io.camunda.it.auth.requiredpermissions.RequiredPermissionsSpec.SpecOperation;
import io.camunda.it.auth.requiredpermissions.seeds.DriftContext;
import io.camunda.qa.util.auth.Authenticated;
import io.camunda.qa.util.auth.Permissions;
import io.camunda.qa.util.auth.TestUser;
import io.camunda.qa.util.auth.UserDefinition;
import io.camunda.qa.util.multidb.CamundaMultiDBExtension;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.qa.util.multidb.MultiDbTestApplication;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.agent.builder.ResettableClassFileTransformer;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;
import net.bytebuddy.matcher.ElementMatchers;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * For every operation with a recipe in {@link RequiredPermissionsDriftRecipes}, derives two kinds
 * of cases from the operation's {@code x-required-permissions}:
 *
 * <ul>
 *   <li><b>Enough</b>: a caller holding only the declared permission (one case per anyOf
 *       alternative) gets a 2xx, and the checks the server ran (recorded on the security library's
 *       {@code AuthorizationChecker}) are the declared ones.
 *   <li><b>Required</b>: a caller holding every permission <i>except</i> the declared one is
 *       denied: 403 for {@code reject}, 200 with no items for {@code filter} (after proving that an
 *       admin sees items). Grants only ever add access, so if this caller is denied, so is any
 *       caller holding less, whatever other roles it has.
 * </ul>
 *
 * <p>Callers are derived from the spec, so a recipe never names a permission. All of them are
 * created before the first case: one per "enough" case, and one per distinct permission set for the
 * "required" cases.
 */
@MultiDbTest
class RequiredPermissionsDriftIT {

  // The cheapest BCrypt cost: every request checks the caller's password, and at the default cost
  // that check is most of the run time. It has no bearing on which permissions are checked.
  @MultiDbTestApplication
  static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker()
          .withBasicAuth()
          .withAuthorizationsEnabled()
          .withBean(
              "passwordEncoder",
              new DelegatingPasswordEncoder(
                  "bcrypt", Map.of("bcrypt", new BCryptPasswordEncoder(4))),
              PasswordEncoder.class);

  private static final String ADMIN = "driftAdmin";
  private static final String PASSWORD = "password";

  @UserDefinition
  private static final TestUser ADMIN_USER =
      new TestUser(
          ADMIN,
          PASSWORD,
          allPairsExcept(Set.of()).stream()
              .map(p -> Permissions.withWildcard(resourceType(p), permissionType(p)))
              .toList());

  private static final HttpClient HTTP = HttpClient.newHttpClient();
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Map<String, Object> SEEDS = new ConcurrentHashMap<>();

  /** Scope and grants → the username of the test user that holds them. */
  private static final Map<CallerKey, String> CALLERS = new ConcurrentHashMap<>();

  private static final AtomicInteger CALLER_NUMBER = new AtomicInteger();
  private static final int CALLER_CREATION_THREADS = 16;

  /** Comma-separated operationIds to run only those, e.g. while writing a recipe. */
  private static final String OPERATIONS_PROPERTY = "drift.operations";

  private static CamundaClient adminClient;
  private static DriftContext context;
  private static ResettableClassFileTransformer recorder;

  @BeforeAll
  static void setUp(@Authenticated(ADMIN) final CamundaClient client) throws Exception {
    // A rerun of this class gets a fresh broker and database: forget the seeds of the last.
    SEEDS.clear();
    CALLERS.clear();
    adminClient = client;
    context =
        new DriftContext() {
          @Override
          public CamundaClient admin() {
            return adminClient;
          }

          @Override
          public String adminUsername() {
            return ADMIN;
          }

          @Override
          @SuppressWarnings("unchecked")
          public <T> T seed(final String name, final Supplier<T> creator) {
            // Not computeIfAbsent: a seed may ask for another seed while it is created.
            final var existing = SEEDS.get(name);
            if (existing != null) {
              return (T) existing;
            }
            final T created = creator.get();
            final var raced = SEEDS.putIfAbsent(name, created);
            return raced != null ? (T) raced : created;
          }
        };
    // Seeded data is exported within milliseconds, and the seeds wait for it many times: with the
    // default 100 ms before each first look, most of their time is spent asleep.
    Awaitility.setDefaultPollDelay(Duration.ZERO);
    Awaitility.setDefaultPollInterval(Duration.ofMillis(10));
    rehashAdminPassword();
    createCallers();
    recorder = installRecorder();
  }

  @AfterAll
  static void tearDown() {
    Awaitility.reset();
    // CI reuses the JVM for later test classes: take the hook out of the security library again.
    if (recorder != null) {
      recorder.reset(
          ByteBuddyAgent.getInstrumentation(), AgentBuilder.RedefinitionStrategy.RETRANSFORMATION);
      recorder = null;
    }
    CheckRecorder.stop();
    CheckRecorder.drain();
  }

  // ---------------------------------------------------------------- cases

  static Stream<DriftCase> enoughCases() {
    return selectedOperations().stream()
        .map(RequiredPermissionsSpec::operation)
        .flatMap(
            op ->
                combinations(op.requirements()).stream()
                    .map(
                        grants ->
                            new DriftCase(
                                op.operationId(),
                                "allowed with only " + grants,
                                grants,
                                Set.of(),
                                // Its own caller: a batch operation keeps running checks as its
                                // creator, which must not be recorded in a later case.
                                callerName(op.operationId(), grants))));
  }

  static Stream<DriftCase> requiredCases() {
    return selectedOperations().stream()
        .map(RequiredPermissionsSpec::operation)
        .flatMap(
            op ->
                op.requirements().stream()
                    .map(
                        alternatives -> {
                          final var grants = allPairsExcept(Set.copyOf(alternatives));
                          return new DriftCase(
                              op.operationId(),
                              "denied with all permissions except " + alternatives,
                              grants,
                              Set.copyOf(alternatives),
                              callerName("", grants));
                        }));
  }

  /** All operations with a recipe, or only those named in {@code -Ddrift.operations}. */
  private static Set<String> selectedOperations() {
    final var property = System.getProperty(OPERATIONS_PROPERTY, "").strip();
    if (property.isEmpty()) {
      return RequiredPermissionsDriftRecipes.RECIPES.keySet();
    }
    final Set<String> selected = new LinkedHashSet<>();
    for (final var operationId : property.split(",")) {
      final var id = operationId.strip();
      if (!RequiredPermissionsDriftRecipes.RECIPES.containsKey(id)) {
        throw new IllegalArgumentException(
            "-D" + OPERATIONS_PROPERTY + " names '" + id + "', which has no recipe");
      }
      selected.add(id);
    }
    return selected;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("enoughCases")
  void shouldAllowCallerWithOnlyTheDeclaredPermission(final DriftCase driftCase) throws Exception {
    // given
    final var operation = RequiredPermissionsSpec.operation(driftCase.operationId());
    final var caller = driftCase.caller();
    final var request = prepare(operation);
    awaitSeededData(operation, request);

    // when
    CheckRecorder.start(caller);
    final HttpResponse<String> response;
    try {
      response = send(caller, request);
    } finally {
      CheckRecorder.stop();
    }
    final var recorded = CheckRecorder.drain();

    // then
    assertThat(response.statusCode())
        .as(
            "%s: a caller holding only %s must get through, got %s %s",
            operation.operationId(), driftCase.grants(), response.statusCode(), response.body())
        .isBetween(200, 299);
    if (operation.filter()) {
      // A search returns 200 whatever it filters out, and every user may read itself: only items
      // about something else show that the declared permission opened the data.
      assertThat(items(response).stream().filter(item -> !isAbout(item, caller)))
          .as(
              "%s (filter): a caller holding only %s must see the seeded items, got %s",
              operation.operationId(), driftCase.grants(), response.body())
          .isNotEmpty();
    }
    assertRecordedChecksAreTheDeclaredOnes(operation, recorded);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("requiredCases")
  void shouldDenyCallerWithoutTheDeclaredPermission(final DriftCase driftCase) throws Exception {
    // given
    final var operation = RequiredPermissionsSpec.operation(driftCase.operationId());
    final var caller = driftCase.caller();
    final var request = prepare(operation);
    // Before the denied call, or "no items" could just mean "not indexed yet".
    awaitSeededData(operation, request);

    // when
    final var response = send(caller, request);

    // then
    if (operation.filter()) {
      assertThat(response.statusCode())
          .as("%s (filter): %s", operation.operationId(), response.body())
          .isEqualTo(200);
      // Every user is granted USER:READ on itself when created, so a denied caller may still see
      // items about itself. Anything else is a leak.
      assertThat(items(response).stream().filter(item -> !isAbout(item, caller)))
          .as(
              "%s (filter): must see no items (other than itself). The caller held these %s"
                  + " permissions on *: %s",
              operation.operationId(), driftCase.grants().size(), driftCase.grants())
          .isEmpty();
    } else {
      assertThat(response.statusCode())
          .as(
              "%s (reject): must get 403, got %s %s. The caller held these %s permissions on *: %s",
              operation.operationId(),
              response.statusCode(),
              response.body(),
              driftCase.grants().size(),
              driftCase.grants())
          .isEqualTo(403);
      // A 403 can also come from a tenant check or an unsupported feature. Only a rejection that
      // names a withheld permission shows that the declared one is required.
      assertThat(problemDetail(response))
          .as(
              "%s (reject): got 403, but not for a withheld permission %s",
              operation.operationId(), driftCase.withheld())
          .containsPattern(namesAnyOf(driftCase.withheld()));
    }
  }

  /**
   * Matches the rejection messages of the REST layer ({@code 'READ' on resource 'USER'}, or {@code
   * 'READ' on 'USER'} for anyOf) and of the engine (the same, with suffixes), for any of {@code
   * pairs}. Only the quoted names are matched, not the wording around them.
   *
   * <p>The security library words a denied permission on a {@code TENANT} resource as a tenant
   * rejection ({@code Expected to access tenant '<id>', but the principal is not authorized}),
   * without the permission. For a withheld {@code TENANT} pair that message counts too.
   */
  private static Pattern namesAnyOf(final Set<Pair> pairs) {
    final List<String> alternatives = new ArrayList<>();
    for (final var pair : pairs) {
      alternatives.add(
          "'"
              + Pattern.quote(pair.permissionType())
              + "' on (resource )?'"
              + Pattern.quote(pair.resourceType())
              + "'");
      if (pair.resourceType().equals("TENANT")) {
        alternatives.add("Expected to access tenant '[^']*', but the principal is not authorized");
      }
    }
    return Pattern.compile(String.join("|", alternatives), Pattern.DOTALL);
  }

  private static String problemDetail(final HttpResponse<String> response) {
    try {
      return JSON.readTree(response.body()).path("detail").asText(response.body());
    } catch (final JsonProcessingException e) {
      return response.body();
    }
  }

  /**
   * The recorded checks may only name declared pairs, and must name at least one pair of every
   * requirement. For a single declared pair this is equality.
   */
  private static void assertRecordedChecksAreTheDeclaredOnes(
      final SpecOperation operation, final Set<String> recorded) {
    final Set<String> declared =
        operation.requirements().stream()
            .flatMap(List::stream)
            .map(Pair::toString)
            .collect(Collectors.toCollection(LinkedHashSet::new));
    final Set<String> declaredTypes =
        operation.requirements().stream()
            .flatMap(List::stream)
            .map(pair -> pair.resourceType() + CheckRecorder.ANY_PERMISSION)
            .collect(Collectors.toSet());
    assertThat(recorded)
        .as(
            "%s: checks the server ran vs x-required-permissions %s",
            operation.operationId(), declared)
        .allMatch(check -> declared.contains(check) || declaredTypes.contains(check));
    for (final var alternatives : operation.requirements()) {
      assertThat(
              alternatives.stream()
                  .anyMatch(
                      pair ->
                          recorded.contains(pair.toString())
                              || recorded.contains(
                                  pair.resourceType() + CheckRecorder.ANY_PERMISSION)))
          .as(
              "%s: the server never checked any of %s, it checked %s",
              operation.operationId(), alternatives, recorded)
          .isTrue();
    }
  }

  /**
   * Seeds don't all wait for their data to be exported, so wait here for what reads it: until the
   * admin's search returns items, so an empty result means something, or until the admin's GET
   * finds the entity. Other calls change data, so they can't be tried first.
   */
  private static void awaitSeededData(final SpecOperation operation, final Request request) {
    if (!operation.filter() && !"GET".equals(request.method())) {
      return;
    }
    Awaitility.await(operation.operationId() + ": seeded data is visible to the admin")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var response = send(ADMIN, request);
              if (operation.filter()) {
                assertThat(items(response)).isNotEmpty();
              } else {
                assertThat(response.statusCode()).as(response.body()).isBetween(200, 299);
              }
            });
  }

  // ---------------------------------------------------------------- callers

  /**
   * The admin comes from the broker's initial configuration, which the engine hashes at the default
   * cost whatever the encoder bean is. Setting the same password through the API hashes it cheaply.
   */
  private static void rehashAdminPassword() {
    adminClient
        .newUpdateUserCommand(ADMIN)
        .name(ADMIN)
        .email(ADMIN + "@example.com")
        .password(PASSWORD)
        .send()
        .join();
  }

  /**
   * Same scope and grants, same user. Numbered, not derived from them: two grant sets must never
   * share a user.
   */
  private static String callerName(final String scope, final Set<Pair> grants) {
    return CALLERS.computeIfAbsent(
        new CallerKey(scope, grants), key -> "drift-caller-" + CALLER_NUMBER.incrementAndGet());
  }

  /**
   * Creates the callers of all cases up front and concurrently: one by one inside the cases, this
   * takes minutes.
   */
  private static void createCallers() throws Exception {
    final var callers =
        Stream.concat(enoughCases(), requiredCases())
            .collect(
                Collectors.toMap(DriftCase::caller, DriftCase::grants, (first, same) -> first));
    try (final var executor = Executors.newFixedThreadPool(CALLER_CREATION_THREADS)) {
      final var creations =
          callers.entrySet().stream()
              .map(
                  caller -> executor.submit(() -> createCaller(caller.getKey(), caller.getValue())))
              .toList();
      for (final var creation : creations) {
        creation.get();
      }
    }
  }

  /** Creates a user holding exactly {@code grants}, on every resource id, and waits for it. */
  private static void createCaller(final String username, final Set<Pair> grants) {
    adminClient
        .newCreateUserCommand()
        .username(username)
        .password(PASSWORD)
        .name(username)
        .email(username + "@example.com")
        .send()
        .join();
    final var byType = byResourceType(grants);
    byType.forEach(
        (type, permissions) ->
            adminClient
                .newCreateAuthorizationCommand()
                .ownerId(username)
                .ownerType(OwnerType.USER)
                .resourceId("*")
                .resourceType(ResourceType.valueOf(type))
                .permissionTypes(
                    permissions.stream()
                        .map(PermissionType::valueOf)
                        .toArray(PermissionType[]::new))
                .send()
                .join());

    // Reads check grants against secondary storage, so wait until they are visible there. Don't
    // compare counts: creating a user also grants it USER:READ on its own username.
    Awaitility.await("caller " + username + " and its " + byType.size() + " grants are visible")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              assertThat(send(username, Request.get("/v2/authentication/me")).statusCode())
                  .isEqualTo(200);
              assertThat(
                      adminClient
                          .newAuthorizationSearchRequest()
                          .filter(f -> f.ownerId(username))
                          .page(p -> p.limit(100))
                          .send()
                          .join()
                          .items()
                          .stream()
                          .filter(a -> "*".equals(a.getResourceId()))
                          .map(a -> a.getResourceType().name()))
                  .containsAll(byType.keySet());
            });
  }

  private static Map<String, List<String>> byResourceType(final Set<Pair> grants) {
    final Map<String, List<String>> byType = new TreeMap<>();
    grants.stream()
        .sorted((a, b) -> a.toString().compareTo(b.toString()))
        .forEach(
            p ->
                byType
                    .computeIfAbsent(p.resourceType(), t -> new ArrayList<>())
                    .add(p.permissionType()));
    return byType;
  }

  /**
   * Every resource-type/permission-type pair the engine accepts, minus {@code excluded}. Fails if
   * the Java client can't name one of them: the IT grants through the client, so that pair would be
   * missing from the admin and from every denied caller without anyone noticing.
   */
  private static Set<Pair> allPairsExcept(final Set<Pair> excluded) {
    final Set<Pair> pairs = new LinkedHashSet<>();
    final Set<String> unknownToClient = new TreeSet<>();
    for (final var type : AuthorizationResourceType.getUserProvidedResourceTypes()) {
      for (final var permission : type.getSupportedPermissionTypes()) {
        final var pair = new Pair(type.name(), permission.name());
        if (!isClientEnum(ResourceType.class, type.name())
            || !isClientEnum(PermissionType.class, permission.name())) {
          unknownToClient.add(pair.toString());
        } else if (!excluded.contains(pair)) {
          pairs.add(pair);
        }
      }
    }
    if (!unknownToClient.isEmpty()) {
      throw new IllegalStateException(
          "the engine accepts "
              + unknownToClient
              + ", but the Java client's ResourceType/PermissionType enums don't have them."
              + " Add them to the client, so the drift IT can grant them.");
    }
    return pairs;
  }

  /** One grant set per way of picking one alternative from every requirement. */
  private static List<Set<Pair>> combinations(final List<List<Pair>> requirements) {
    List<Set<Pair>> result = List.of(Set.of());
    for (final var alternatives : requirements) {
      final List<Set<Pair>> next = new ArrayList<>();
      for (final var partial : result) {
        for (final var alternative : alternatives) {
          final Set<Pair> grants = new HashSet<>(partial);
          grants.add(alternative);
          next.add(grants);
        }
      }
      result = next;
    }
    return result;
  }

  private static <E extends Enum<E>> boolean isClientEnum(final Class<E> type, final String name) {
    try {
      Enum.valueOf(type, name);
      return true;
    } catch (final IllegalArgumentException e) {
      return false;
    }
  }

  private static ResourceType resourceType(final Pair pair) {
    return ResourceType.valueOf(pair.resourceType());
  }

  private static PermissionType permissionType(final Pair pair) {
    return PermissionType.valueOf(pair.permissionType());
  }

  // ---------------------------------------------------------------- http

  private static Request prepare(final SpecOperation operation) {
    final var request =
        RequiredPermissionsDriftRecipes.RECIPES.get(operation.operationId()).prepare(context);
    // The recipe's path was checked at load; a seed value with a '/' could still move it.
    assertThat(request.path())
        .as("%s: the filled-in path must still be the spec's path", operation.operationId())
        .matches(RequiredPermissionsDriftRecipes.pathPattern(operation));
    return request;
  }

  private static HttpResponse<String> send(final String username, final Request request)
      throws Exception {
    final var auth =
        Base64.getEncoder()
            .encodeToString((username + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
    final var httpRequest =
        HttpRequest.newBuilder(
                URI.create(BROKER.restAddress().toString().replaceAll("/$", "") + request.path()))
            .header("Authorization", "Basic " + auth)
            .header("Content-Type", request.contentType())
            .method(
                request.method(),
                request.body() == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(request.body()))
            .build();
    return HTTP.send(httpRequest, HttpResponse.BodyHandlers.ofString());
  }

  private static List<JsonNode> items(final HttpResponse<String> response) throws Exception {
    final var items = JSON.readTree(response.body()).path("items");
    final List<JsonNode> result = new ArrayList<>();
    items.forEach(result::add);
    return result;
  }

  private static boolean isAbout(final JsonNode item, final String username) {
    return username.equals(item.path("username").asText(null));
  }

  // ---------------------------------------------------------------- recorder

  private static ResettableClassFileTransformer installRecorder() {
    return new AgentBuilder.Default()
        .disableClassFormatChanges()
        .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
        .type(ElementMatchers.named("io.camunda.security.core.authz.AuthorizationChecker"))
        .transform(
            (builder, type, loader, module, domain) ->
                builder.visit(
                    Advice.to(CheckRecorder.class)
                        .on(
                            ElementMatchers.namedOneOf(
                                "isAuthorized",
                                "retrieveAuthorizedAuthorizationScopes",
                                "retrieveAuthorizedAuthorizationScopesOfRole",
                                "retrieveAuthorizedPropertyScopes",
                                "collectPermissionTypes"))))
        .installOn(ByteBuddyAgent.install());
  }

  record CallerKey(String scope, Set<Pair> grants) {}

  /**
   * One case of an operation.
   *
   * @param grants what the caller holds, on every resource id
   * @param withheld for a denied case, the alternatives the caller lacks; empty for allowed cases
   * @param caller the username of the test user holding {@code grants}
   */
  record DriftCase(
      String operationId, String label, Set<Pair> grants, Set<Pair> withheld, String caller) {
    @Override
    public String toString() {
      return operationId + ": " + label.toLowerCase(Locale.ROOT);
    }
  }

  /**
   * ByteBuddy advice; public because it is inlined into the security library's class. Records the
   * checks made for {@link #caller} only, while a case has started it.
   *
   * <p>A batch operation's items are searched for in the background, as its creator, and that can
   * happen before the request that created it returns. Those checks aren't the request's, so they
   * are left out.
   */
  public static final class CheckRecorder {
    /** Stands for "some permission on this resource type", see {@code collectPermissionTypes}. */
    public static final String ANY_PERMISSION = ":*";

    public static final String BATCH_ITEM_SEARCH_PACKAGE =
        "io.camunda.zeebe.engine.processing.batchoperation.itemprovider.";
    public static final List<String> CHECKS = new ArrayList<>();
    public static volatile String caller;

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void exit(
        @Advice.Origin("#m") final String method,
        @Advice.AllArguments final Object[] args,
        @Advice.Return(typing = Assigner.Typing.DYNAMIC) final Object result) {
      final var expected = caller;
      if (expected == null) {
        return;
      }
      try {
        Object resourceType = null;
        final List<String> found = new ArrayList<>();
        boolean forCaller = "retrieveAuthorizedAuthorizationScopesOfRole".equals(method);
        for (final Object arg : args) {
          if (arg == null) {
            continue;
          }
          final var name = arg.getClass().getSimpleName();
          if (name.equals("CamundaAuthentication")) {
            forCaller =
                expected.equals(arg.getClass().getMethod("authenticatedUsername").invoke(arg));
          } else if (name.equals("RequiredAuthorization")) {
            found.add(
                arg.getClass().getMethod("resourceType").invoke(arg)
                    + ":"
                    + arg.getClass().getMethod("permissionType").invoke(arg));
          } else if (name.equals("AuthorizationResourceType")) {
            resourceType = arg;
          }
        }
        // collectPermissionTypes takes no permission: it returns them all and the caller picks.
        if ("collectPermissionTypes".equals(method) && resourceType != null) {
          found.add(resourceType + ANY_PERMISSION);
        }
        if (forCaller && !inBatchItemSearch()) {
          synchronized (CHECKS) {
            CHECKS.addAll(found);
          }
        }
      } catch (final ReflectiveOperationException ignored) {
        // unreadable argument, skip
      }
    }

    public static boolean inBatchItemSearch() {
      // No lambdas in here or in the advice: they can't be called from the class it is inlined in.
      for (final var frame : new Throwable().getStackTrace()) {
        if (frame.getClassName().startsWith(BATCH_ITEM_SEARCH_PACKAGE)) {
          return true;
        }
      }
      return false;
    }

    static void start(final String username) {
      drain();
      caller = username;
    }

    static void stop() {
      caller = null;
    }

    static Set<String> drain() {
      synchronized (CHECKS) {
        final Set<String> out = new LinkedHashSet<>(CHECKS);
        CHECKS.clear();
        return out;
      }
    }
  }
}
