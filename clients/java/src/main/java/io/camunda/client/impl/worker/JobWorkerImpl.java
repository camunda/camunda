/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.client.impl.worker;

import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.worker.BackoffSupplier;
import io.camunda.client.api.worker.JobClient;
import io.camunda.client.api.worker.JobWorker;
import io.camunda.client.api.worker.JobWorkerMetrics;
import io.camunda.client.impl.Loggers;
import java.io.Closeable;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;

/**
 * The job worker wants to have enough jobs to work on. Most of this class' implementation deals
 * with the scheduling of polling for new jobs.
 *
 * <p>In order to get an initial set of jobs to work on, the job worker will schedule a first poll
 * on construction. If a poll does not provide any new jobs, another poll is scheduled with a delay
 * using the {@code pollInterval}.
 *
 * <p>If a poll successfully provides jobs, the worker submits each job to the job handler. Every
 * time a slot of the executor's capacity frees up, the worker polls again if the executor has room
 * for more. A poll only asks for as many jobs as the executor can take at that moment, never more
 * than {@code maxJobsActive}. That capacity is the worker's only account of the work it has in
 * flight: jobs the broker pushes to the worker take capacity from the same executor as the jobs the
 * worker polls for, so a single count covers both. If the executor refuses a job, it frees that
 * job's capacity immediately, so that a refused job never takes up capacity for good. Each job's
 * capacity is freed up exactly once, whether the job ran, was refused, or was dropped for having
 * waited out its activation.
 *
 * <p>A job only reaches its handler while the activation it arrived with still holds. One that has
 * been waiting for a free handler thread for longer than that is dropped instead: the broker may
 * have taken it back and given it to another worker, so running it would do the same work twice and
 * end in a rejected completion.
 *
 * <p>If a poll fails with an error response, a retry is scheduled with a delay using the {@code
 * retryDelaySupplier} to ask for a new {@code pollInterval}. By default, this retry delay supplier
 * is the {@link ExponentialBackoff}. This default is also used as a fallback for the user provided
 * backoff. On the next success, the {@code pollInterval} is reset to its original value. A poll
 * whose jobs the executor refused in full is treated the same way, since a worker that takes no job
 * at all has nothing to wait for and would otherwise poll as fast as the broker can answer.
 *
 * <p>A job that fails to reach its handler for any other reason, for example because the executor
 * or the metrics throw, is handed back like a refused job and counts towards that backoff. It never
 * costs the rest of the jobs it was activated with.
 */
public final class JobWorkerImpl implements JobWorker, Closeable {

  public static final String ERROR_MSG =
      "Expected to handle received job with key {}, but the worker reached maximum capacity (maxJobsActive). "
          + "The job is made available again right away, so that it can be picked up by another worker. "
          + "If this issue persists, make sure to either scale your workers, threads, increase maxJobsActive or reduce the load you want to work on. ";
  static final String RETURN_JOB_ERROR_MSG =
      "The worker had no capacity to handle this job, so it was returned to the broker.";
  static final String FAILED_HAND_OFF_ERROR_MSG =
      "The worker failed to hand this job to its handler, so it was returned to the broker.";
  private static final String STREAMED_ERROR_MSG =
      "Expected to handle received job with key {}, but the worker reached maximum capacity (maxJobsActive). "
          + "The job stays with this worker until its timeout expires, and only then is it offered to another worker. "
          + "If this issue persists, make sure to either scale your workers, threads, increase maxJobsActive or reduce the load you want to work on. ";
  private static final String EXPIRED_MSG =
      "Expected to handle received job with key {}, but it waited {} for a free job handler thread, "
          + "longer than the {} it was activated with. The job is dropped without running its "
          + "handler, because the broker may already have offered it to another worker, and is "
          + "offered again once the broker times it out. "
          + "If this issue persists, make sure to either scale your workers, threads, increase the "
          + "job timeout or reduce maxJobsActive, so that a job can start within the time it was "
          + "activated for. ";
  // Polls in a row without a refused job before the reserved poll lane is released. More than one
  // keeps the lane from flapping under real contention, where a reserved lane stops the refusals.
  private static final int RELEASE_POLL_LANE_AFTER_POLLS = 3;
  private static final BackoffSupplier DEFAULT_BACKOFF_SUPPLIER =
      JobWorkerBuilderImpl.DEFAULT_BACKOFF_SUPPLIER;
  private static final Logger LOG = Loggers.JOB_WORKER_LOGGER;
  private static final String FAILED_HAND_OFF_MSG =
      "Expected to hand received job with key {} to its handler, but that failed. "
          + "The job is made available again right away, so that it can be picked up by another worker. "
          + "If this issue persists, check the job handling executor and the job worker metrics the worker was built with. ";
  private static final String STREAMED_FAILED_HAND_OFF_MSG =
      "Expected to hand received job with key {} to its handler, but that failed. "
          + "The job stays with this worker until its timeout expires, and only then is it offered to another worker. "
          + "If this issue persists, check the job handling executor and the job worker metrics the worker was built with. ";
  private static final String SUPPLY_RETRY_DELAY_FAILURE_MESSAGE =
      "Expected to supply retry delay, but an exception was thrown. Falling back to default backoff supplier";
  // job queue state
  private final int maxJobsActive;
  private final AtomicInteger refusedJobsInPoll = new AtomicInteger(0);
  // Kept apart from the refusals: both count towards backing off a poll nobody took, but only a
  // refusal shows that pushed jobs took the poll's slots, which is what reserves the poll lane.
  private final AtomicInteger failedJobsInPoll = new AtomicInteger(0);
  // Only one poll is out at a time, and claiming the job poller orders one response's update before
  // the next, so a plain field is enough.
  private int pollsWithoutRefusal;

  // job execution facilities
  private final JobExecutor executor;
  private final JobClient jobClient;
  private final JobRunnableFactory jobHandlerFactory;
  private final long initialPollInterval;
  private final JobStreamer jobStreamer;
  private final BackoffSupplier backoffSupplier;
  private final BackoffSupplier streamNoJobsBackoffSupplier;
  private final JobWorkerMetrics metrics;
  private final LongSupplier nanoClock;
  private final Duration jobTimeout;

  // state synchronization
  private final AtomicBoolean acquiringJobs = new AtomicBoolean(true);
  private final AtomicReference<JobPoller> claimableJobPoller;
  private final JobPoller poller;
  private final AtomicBoolean isPollScheduled = new AtomicBoolean(false);
  // Ends the poll in flight in the metrics. Kept here and not in the metrics, which several workers
  // may share, so that a worker can only ever end its own poll.
  private final AtomicReference<Runnable> pollCompletion = new AtomicReference<>();

  private volatile long pollInterval;
  private final ScheduledExecutorService scheduledExecutorService;

  public JobWorkerImpl(
      final int maxJobsActive,
      final ScheduledExecutorService executor,
      final Duration pollInterval,
      final JobClient jobClient,
      final JobRunnableFactory jobHandlerFactory,
      final JobPoller jobPoller,
      final JobStreamer jobStreamer,
      final BackoffSupplier backoffSupplier,
      final BackoffSupplier streamNoJobsBackoffSupplier,
      final JobWorkerMetrics metrics,
      final JobExecutor jobExecutor,
      final LongSupplier nanoClock,
      final Duration jobTimeout) {
    this.maxJobsActive = maxJobsActive;

    this.executor = jobExecutor;
    this.jobClient = jobClient;
    scheduledExecutorService = executor;
    this.jobHandlerFactory = jobHandlerFactory;
    this.jobStreamer = jobStreamer;
    this.nanoClock = nanoClock;
    this.jobTimeout = jobTimeout;
    initialPollInterval = pollInterval.toMillis();
    this.backoffSupplier = backoffSupplier;
    this.streamNoJobsBackoffSupplier = streamNoJobsBackoffSupplier;
    this.metrics = metrics;

    claimableJobPoller = new AtomicReference<>(jobPoller);
    poller = jobPoller;
    this.pollInterval = initialPollInterval;

    // Poll again as soon as, and no sooner than, the executor frees a slot. Runs on the thread that
    // finished a job; tryPoll claims the single poller, so concurrent frees stay safe.
    this.executor.onCapacityAvailable(this::pollWhenCapacityAllows);

    openStream();
    schedulePoll();
  }

  private void pollWhenCapacityAllows() {
    if (!isPollScheduled.get() && shouldPoll()) {
      tryPoll();
    }
  }

  private void openStream() {
    jobStreamer.openStreamer(this::handleStreamedJob);
  }

  @Override
  public boolean isOpen() {
    return acquiringJobs.get();
  }

  @Override
  public boolean isClosed() {
    return !isOpen() && claimableJobPoller.get() != null && executor.hasNoJobsInFlight();
  }

  @Override
  public void close() {
    final boolean wasOpen = acquiringJobs.getAndSet(false);
    jobStreamer.close();
    // A poll without a response never reports back once the worker is closed, and would otherwise
    // be counted as in flight, and growing older, for as long as the application runs.
    reportPollCompleted();
    if (wasOpen) {
      // A REST gateway may not notice that a pending poll's connection is gone, and would then
      // activate jobs for this closed worker until the poll times out.
      poller.cancelActivations();
    }
  }

  /**
   * Schedules a poll for jobs with a delay of {@code pollInterval}. Does not schedule twice if a
   * poll is already scheduled.
   */
  private void schedulePoll() {
    if (isPollScheduled.compareAndSet(false, true)) {
      scheduledExecutorService.schedule(this::onScheduledPoll, pollInterval, TimeUnit.MILLISECONDS);
    }
  }

  /** Frees up the scheduler and polls for new jobs. */
  private void onScheduledPoll() {
    isPollScheduled.set(false);
    if (shouldPoll()) {
      tryPoll();
    }
  }

  private boolean shouldPoll() {
    return acquiringJobs.get() && executor.freeCapacity() > 0;
  }

  private void tryPoll() {
    tryClaimJobPoller()
        .ifPresent(
            poller -> {
              try {
                poll(poller);
              } catch (final Throwable error) {
                LOG.warn("Unexpected failure to activate jobs", error);
                onPollError(poller, error);
              }
            });
  }

  /**
   * @return an optional job poller if not already in use, otherwise an empty optional
   */
  private Optional<JobPoller> tryClaimJobPoller() {
    return Optional.ofNullable(claimableJobPoller.getAndSet(null));
  }

  /** Release the job poller for the next try to poll */
  private void releaseJobPoller(final JobPoller jobPoller) {
    claimableJobPoller.set(jobPoller);
  }

  private void poll(final JobPoller jobPoller) {
    // check the condition again within the critical section
    // to avoid race conditions that would let us exceed the buffer size
    final int freeCapacity = executor.freeCapacity();
    if (!acquiringJobs.get() || freeCapacity <= 0) {
      // Every slot the worker can run at a time is taken, in most cases by jobs the broker pushed
      // to it. Jobs activated now would be handed straight back to the broker, so no request goes
      // out and the next attempt waits for the poll interval.
      LOG.trace(
          "Expected to activate jobs, but the job handler executor has no room. Reschedule poll.");
      releaseJobPoller(jobPoller);
      schedulePoll();
      return;
    }
    // Never ask for more than the worker may run at a time, even when the executor does not bound
    // how much it takes (which reports its free capacity as Integer.MAX_VALUE).
    final int maxJobsToActivate = Math.min(maxJobsActive, freeCapacity);
    refusedJobsInPoll.set(0);
    failedJobsInPoll.set(0);
    reportPollStarted();
    if (!acquiringJobs.get()) {
      // The worker was closed after the check above and may have reported its close before this
      // poll was reported as started. Either way the poll is not wanted, so it must not stay
      // counted as in flight; reporting twice is harmless.
      reportPollCompleted();
    }
    jobPoller.poll(
        maxJobsToActivate,
        this::handleJob,
        activatedJobs -> onPollSuccess(jobPoller, activatedJobs),
        error -> onPollError(jobPoller, error),
        this::isOpen);
  }

  private void onPollSuccess(final JobPoller jobPoller, final int activatedJobs) {
    reportPollCompleted();
    if (!isOpen()) {
      releaseJobPoller(jobPoller);
      return;
    }

    // Read the refusals before releasing the poller: once it is free, a job that finishes can start
    // the next poll, and that poll resets the count.
    final int refusedJobs = refusedJobsInPoll.get();
    final int failedJobs = failedJobsInPoll.get();
    updatePollLane(activatedJobs, refusedJobs);
    releaseJobPoller(jobPoller);

    if (jobStreamer.isOpen() && activatedJobs == 0) {
      // to keep polling requests to a minimum, if streaming is enabled, and the response is empty,
      // we back off on poll success responses.
      backOffPolling(streamNoJobsBackoffSupplier);
      LOG.trace("No jobs to activate via polling, will backoff and poll in {}", pollInterval);
    } else if (activatedJobs > 0
        && refusedJobs + failedJobs == activatedJobs
        && executor.freeCapacity() >= maxJobsActive) {
      // The executor took none of the jobs in this response and the worker has nothing left
      // running. Polling again right away would activate another batch, hand it straight back, and
      // repeat as fast as the broker can answer. Both halves of the condition are needed: a worker
      // that is keeping up can finish a whole response before this runs, which frees all its
      // capacity too, and it is the refusals that tell the two apart.
      backOffPolling(backoffSupplier);
      LOG.debug(
          "The job handler executor took none of the {} jobs activated, will backoff and poll in {}",
          activatedJobs,
          pollInterval);
    } else {
      pollInterval = initialPollInterval;
      // Normally the jobs just activated go on to free their own capacity as they finish, and each
      // one that does asks for another poll. A job the executor refused never took capacity to give
      // back, though, so it raises no such ask. Asking again here, now that the poller is free, is
      // what keeps a worker going that would otherwise sit still until the jobs it did take are
      // done.
      if (shouldPoll()) {
        schedulePoll();
      }
    }
  }

  /**
   * Reserves the poll lane only on evidence of starvation: a refused job means the push path took,
   * during the round-trip, the slots this poll was sized for. A response with jobs alone is no such
   * evidence; while the lane is reserved, the jobs it keeps from the push path fail at the gateway,
   * the broker yields them back, and they come back through the poll, so that signal would keep the
   * lane reserved on its own. The lane is released after an empty response, or after a few
   * responses in a row that got their slots without a refusal, so a worker that the push path alone
   * can keep busy gets every slot back. A failed poll releases it too; see {@link #onPollError}.
   */
  private void updatePollLane(final int activatedJobs, final int refusedJobs) {
    if (refusedJobs > 0) {
      pollsWithoutRefusal = 0;
      executor.reservePollLane(true);
    } else if (activatedJobs == 0 || ++pollsWithoutRefusal >= RELEASE_POLL_LANE_AFTER_POLLS) {
      releasePollLane();
    }
  }

  private void releasePollLane() {
    pollsWithoutRefusal = 0;
    executor.reservePollLane(false);
  }

  private void onPollError(final JobPoller jobPoller, final Throwable error) {
    reportPollCompleted();
    if (!isOpen()) {
      // no backoff or next poll: on client close, the scheduler is already shut down
      releaseJobPoller(jobPoller);
      return;
    }

    // While polls fail, nothing can take the reserved slots, for example when the poll goes over
    // REST and only the gRPC stream works. The next refused poll reserves the lane again.
    releasePollLane();
    backoff(jobPoller, backoffSupplier);
    LOG.debug(
        "Failed to activate jobs due to {}, delay retry for {} ms",
        error.getMessage(),
        pollInterval);
  }

  // The two reports below never throw: they run on the path that releases the job poller, so a
  // metrics implementation that throws must not be able to keep the worker from polling again.
  private void reportPollStarted() {
    try {
      final Runnable completion = metrics.pollStarted();
      // At most one poll is in flight, so anything still held here was never ended. Ending it keeps
      // it from being counted as in flight forever.
      endPoll(pollCompletion.getAndSet(completion));
    } catch (final Throwable e) {
      LOG.debug("Failed to report the start of a poll to the job worker metrics", e);
    }
  }

  private void reportPollCompleted() {
    endPoll(pollCompletion.getAndSet(null));
  }

  private static void endPoll(final Runnable completion) {
    if (completion == null) {
      return;
    }
    try {
      completion.run();
    } catch (final Throwable e) {
      LOG.debug("Failed to report the end of a poll to the job worker metrics", e);
    }
  }

  /**
   * Slows the next poll down and schedules it. Does not touch the job poller, so it is safe for a
   * caller that has already released it: releasing a poller twice can publish one that another
   * thread has since claimed and is polling with.
   */
  private void backOffPolling(final BackoffSupplier backoffSupplier) {
    getPollInterval(backoffSupplier);
    schedulePoll();
  }

  /** Same, for a caller that is still holding the job poller. */
  private void backoff(final JobPoller jobPoller, final BackoffSupplier backoffSupplier) {
    getPollInterval(backoffSupplier);
    releaseJobPoller(jobPoller);
    schedulePoll();
  }

  private void getPollInterval(final BackoffSupplier backoffSupplier) {
    final long prevInterval = pollInterval;
    try {
      pollInterval = backoffSupplier.supplyRetryDelay(prevInterval);
    } catch (final Exception e) {
      LOG.warn(SUPPLY_RETRY_DELAY_FAILURE_MESSAGE, e);
      pollInterval = DEFAULT_BACKOFF_SUPPLIER.supplyRetryDelay(prevInterval);
    }
  }

  private void handleJob(final ActivatedJob job) {
    // The executor owns the capacity: it takes a slot when it accepts the job and frees it when the
    // job finishes, is dropped for waiting out its activation, or is refused before it ran. The
    // worker keeps no count of its own on top of that.
    handleActivatedJob(
        job,
        executor::executeWithoutWaiting,
        this::handleJobFinished,
        // nothing to give back by hand: the executor frees the slot it took when the command
        // returns, whether the handler ran or the job was dropped for having expired
        () -> {},
        (refusedJob, cause) -> {
          // Only a job the executor refused before it ran reaches this. Counting them, and the
          // failed ones below, lets the poll that activated them tell a response nobody took from
          // one that is being worked through.
          refusedJobsInPoll.incrementAndGet();
          returnJobToBroker(refusedJob, ERROR_MSG, RETURN_JOB_ERROR_MSG, cause);
        },
        (failedJob, cause) -> {
          failedJobsInPoll.incrementAndGet();
          returnJobToBroker(failedJob, FAILED_HAND_OFF_MSG, FAILED_HAND_OFF_ERROR_MSG, cause);
        });
  }

  private void handleStreamedJob(final ActivatedJob job) {
    handleActivatedJob(
        job,
        executor::execute,
        this::handleJobFinished,
        // nothing to give back by hand: the executor frees the slot it took when the command
        // returns, early or not
        () -> {},
        (refusedJob, cause) -> leaveStreamedJobToBroker(refusedJob, STREAMED_ERROR_MSG, cause),
        (failedJob, cause) ->
            leaveStreamedJobToBroker(failedJob, STREAMED_FAILED_HAND_OFF_MSG, cause));
  }

  /**
   * Hands the job over to the executor that runs the job handler.
   *
   * @param dispatch how the job is handed over to the executor. A job the worker asked for is
   *     refused right away when there is no capacity for it, because waiting would block the thread
   *     that carries the activation response, and with it every other request the client sends over
   *     the same connection. A job the broker pushed waits for capacity instead, since a blocked
   *     push is what tells the broker to offer the job to somebody else.
   * @param onExpired what to give back for a job that waited out its activation before a handler
   *     thread was free for it, which is everything the caller took for it other than what the
   *     finalizer reports about a handler that ran. Runs in place of the finalizer, since the
   *     handler never gets to run.
   * @param onRefused what to do with a job the executor would not take, which differs between a job
   *     the worker asked for and one the broker pushed to it. It is also what tells the user about
   *     the refusal, since the two paths leave the job in very different places.
   * @param onFailed the same for a job that failed to reach its handler for any other reason, for
   *     example because the executor or the metrics threw. Such a job is reported as refused too,
   *     unless reporting its activation is what failed.
   */
  private void handleActivatedJob(
      final ActivatedJob job,
      final Consumer<Runnable> dispatch,
      final Runnable finalizer,
      final Runnable onExpired,
      final BiConsumer<ActivatedJob, RejectedExecutionException> onRefused,
      final BiConsumer<ActivatedJob, Throwable> onFailed) {
    // The executor may run the job on the calling thread and still report it as refused. Once the
    // handler has started, only it knows what became of the job, so the flag below keeps the
    // worker from stepping in afterwards.
    final AtomicBoolean handlerStarted = new AtomicBoolean(false);
    // A job is only reported as refused once its activation was reported, so that activated minus
    // refused, expired and handled still gives the jobs in flight when jobActivated throws.
    boolean activationReported = false;
    try {
      metrics.jobActivated(1);
      activationReported = true;
      // Starts here rather than where the handler runs, so that the wait for a free handler thread
      // counts against the activation the same way the handler's own runtime does.
      final ActivationDeadline deadline = ActivationDeadline.startingNow(nanoClock, jobTimeout);
      final Runnable jobRunnable = jobHandlerFactory.create(job, finalizer);
      dispatch.accept(
          () -> {
            // Set before the check as well, so that a job dropped here is never also handed back by
            // the caller: what it held has been given back already.
            handlerStarted.set(true);
            if (deadline.hasPassed()) {
              metrics.jobExpired(1);
              LOG.debug(EXPIRED_MSG, job.getKey(), deadline.elapsed(), jobTimeout);
              onExpired.run();
              return;
            }
            jobRunnable.run();
          });
    } catch (final RejectedExecutionException e) {
      if (isClosed()) {
        return;
      }

      if (scheduledExecutorService.isShutdown() || scheduledExecutorService.isTerminated()) {
        LOG.warn("Underlying executor was closed before the worker. Closing the worker now.", e);
        close();
        return;
      }

      if (handlerStarted.get()) {
        LOG.debug(
            "Job with key {} ran on the calling thread even though the executor reported it as "
                + "refused. Leaving the job to the handler that ran it.",
            job.getKey(),
            e);
        return;
      }

      // handed back before it is counted, so a metric that throws cannot keep it out of reach
      onRefused.accept(job, e);
      if (activationReported) {
        metrics.jobRefused(1);
      }
    } catch (final Throwable e) {
      // Throwable rather than RuntimeException or Error: user code written in Kotlin, for example,
      // can throw a checked exception without declaring it, and that must not stall polling either
      if (handlerStarted.get()) {
        LOG.warn(
            "Job with key {} ran on the calling thread and failed there, in its handler or right "
                + "after it. Leaving the job to the handler that ran it.",
            job.getKey(),
            e);
        return;
      }

      // handed back before it is counted, since the metrics may be what failed
      onFailed.accept(job, e);
      if (activationReported) {
        metrics.jobRefused(1);
      }
    }
  }

  /**
   * Fails the job without using up a retry, so that the broker offers it again right away instead
   * of holding it back until its timeout expires.
   *
   * <p>Never throws: a job that could not be handed back simply stays out of reach until its
   * timeout expires, which is where it would have been anyway. Letting a failure out of here would
   * stop the worker from handling the rest of the jobs it just activated.
   *
   * @param warning what to log about why the job is handed back, with the job key as placeholder
   * @param errorMessage the error message the job is failed with
   */
  private void returnJobToBroker(
      final ActivatedJob job,
      final String warning,
      final String errorMessage,
      final Throwable cause) {
    LOG.warn(warning, job.getKey(), cause);
    try {
      jobClient
          .newFailCommand(job)
          .retries(job.getRetries())
          .errorMessage(errorMessage)
          .send()
          .exceptionally(
              error -> {
                logFailedReturn(job, error);
                return null;
              });
    } catch (final RuntimeException e) {
      // sending can also fail on the spot, for example once the client starts shutting down
      logFailedReturn(job, e);
    }
  }

  /**
   * Leaves a streamed job the worker will not run to the broker, which holds on to it until its
   * timeout expires.
   *
   * <p>The broker takes a streamed job back by itself when the push to the worker fails, which is
   * how the streaming path recovers without the worker having to say anything. That does not cover
   * this case: the push had already succeeded and the job was only turned down afterwards, so
   * nothing tells the broker that this worker will never run it.
   *
   * @param warning what to log about why the job is left, with the job key as placeholder
   */
  private void leaveStreamedJobToBroker(
      final ActivatedJob job, final String warning, final Throwable cause) {
    LOG.warn(warning, job.getKey(), cause);
  }

  private void logFailedReturn(final ActivatedJob job, final Throwable error) {
    LOG.debug(
        "Failed to return job with key {} to the broker. It stays out of reach until its "
            + "timeout expires.",
        job.getKey(),
        error);
  }

  private void handleJobFinished() {
    metrics.jobHandled(1);
  }
}
