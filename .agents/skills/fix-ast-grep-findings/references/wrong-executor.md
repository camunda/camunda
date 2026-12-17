# Wrong executor

This reference covers rules about missing or wrong executors and threads. It applies to:

- `no-async-without-executor`
- `no-async-without-executor-binary`
- `no-completed-future-then-run`
- future rules in this family

The rules in this family check main code (`**/src/main/**/*.java`). Test code and `optimize/` are
not checked.

## Why these rules exist

An async method without an `Executor` always runs on `ForkJoinPool.commonPool()`. This is true even
when the caller already runs on the right executor. Blocking work in the common pool starves other
code. Thread-bound context, such as the physical tenant, does not reach the common pool.

`CompletableFuture.completedFuture(...).thenRun(...)` is not async either: the future is already
complete, so `thenRun` executes inline on the calling thread. It does not use an executor and does
not move blocking work off the caller.

Do not replace a shared pool with another shared pool. A virtual thread is not an exception: by
default, virtual threads run on the platform threads of the shared `ForkJoinPool` carrier pool. A
blocking task on a virtual thread can still hold a carrier thread, and thread-bound context does
not follow it. Do not use `Thread::startVirtualThread`, `Thread.startVirtualThread(...)`,
`Thread.ofVirtual().start(...)`, `Thread.ofVirtual().factory()`,
`Executors.newVirtualThreadPerTaskExecutor()` or
`Executors.newThreadPerTaskExecutor(Thread.ofVirtual()...)` to silence a finding.

Use an executor that the class owns, or one created for this work at the composition root, with
named platform threads.

## Fix one finding

Read the code around the call. Then choose the first option that fits.

1. **The continuation is short, never blocks, and does not need a specific thread.**
   Remove `Async` from the method name. `thenApplyAsync(fn)` becomes `thenApply(fn)`. The
   continuation then runs on the thread that completes the future. This is the most common fix.
   Do not do this inside a `CompletableFuture` override or wrapper when the method contract says
   async. Use option 3 or 4 and keep the method asynchronous.
2. **The class is an actor, or it has a `ConcurrencyControl` or `ActorControl` field.**
   Pass that object as the executor: `whenCompleteAsync(callback, concurrencyControl)`. The callback
   then runs on the actor thread. `CompletableFutureCallbackArchTest` explains why.
3. **The work blocks, or it needs a specific thread or context.**
   Pass an `Executor` that the class already owns or receives. Look for an existing field or a
   constructor parameter first. In `io.camunda.service`, use
   `ApiServicesExecutorProvider.getExecutor()`.
4. **No suitable `Executor` exists.**
   Creating a new executor is a red flag. Do not create one without asking the user first. Prefer an
   executor that the class or caller already owns. If you still need a new executor, ask the user to
   confirm the owner, lifetime, thread count and shutdown. After confirmation, add it as a
   constructor parameter, create it at the composition root and shut it down there. Do not create
   an unbounded or unnamed thread pool inside the class. Name the threads and use platform threads.
   Do not use virtual threads as a workaround.

Keep the method asynchronous when callers depend on it returning before the work finishes. A
`closeAsync`, `stop` or background refresh method that now blocks the caller has changed behavior
even if the ast-grep finding is gone.

## Do not do this

- Do not pass `ForkJoinPool.commonPool()`. It hides the problem.
- Do not pass a shared application executor or another shared pool. Use a dedicated executor.
- Do not use a virtual thread per task or a virtual-thread factory (`Thread::startVirtualThread`,
  `Thread.startVirtualThread(...)`, `Thread.ofVirtual().start(...)`,
  `Thread.ofVirtual().factory()`, `Executors.newVirtualThreadPerTaskExecutor()`,
  `Executors.newThreadPerTaskExecutor(Thread.ofVirtual()...)`) to silence the rule. By default,
  virtual threads run on the shared `ForkJoinPool` carrier pool, so the platform thread still comes
  from a shared pool.
- Do not pass `Runnable::run` or `MoreExecutors.directExecutor()` to silence the rule. Use option 1.
- Do not use `CompletableFuture.completedFuture(...).thenRun(...)` to make work async; it runs on
  the calling thread. Make the method synchronous or use the existing executor with `runAsync`.
- Do not remove async behavior from a method whose contract is asynchronous just to remove the
  finding. Use an explicit executor.
- Do not add `// ast-grep-ignore: <rule-id>` without a reason. Write the reason in the same comment.
  A legitimate use is rare. One example is a `CompletableFuture` subclass that overrides
  `defaultExecutor()`.
- Do not change behavior beyond the executor. If a fix changes the thread of a callback, check
  that the callback does not depend on the old thread.
