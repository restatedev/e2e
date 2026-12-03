// Copyright (c) 2023 - Restate Software, Inc., Restate GmbH
//
// This file is part of the Restate SDK Test suite tool,
// which is released under the MIT license.
//
// You can find a copy of the license in file LICENSE in the root
// directory of this repository or package, or at
// https://github.com/restatedev/sdk-test-suite/blob/main/LICENSE
package dev.restate.sdktesting.tests

import dev.restate.client.Client
import dev.restate.client.kotlin.*
import dev.restate.common.reflections.ReflectionUtils.extractServiceName
import dev.restate.sdktesting.contracts.Proxy
import dev.restate.sdktesting.contracts.TestUtilsService
import dev.restate.sdktesting.contracts.VirtualObjectCommandInterpreter
import dev.restate.sdktesting.contracts.VirtualObjectCommandInterpreter.AwaitOne
import dev.restate.sdktesting.contracts.VirtualObjectCommandInterpreter.CreateSignal
import dev.restate.sdktesting.contracts.VirtualObjectCommandInterpreter.InterpretRequest
import dev.restate.sdktesting.contracts.VirtualObjectCommandInterpreter.RunSleeps
import dev.restate.sdktesting.infra.*
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.Json
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.await
import org.awaitility.kotlin.withAlias
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.extension.RegisterExtension

/**
 * Verifies eager suspension (preemption): when an invocation waits for a free slot of the node's
 * invoker concurrency limit, the runtime suspends a running invocation that the SDK reported as
 * idle on an await point (AwaitingOn message), instead of waiting for the inactivity timeout.
 *
 * The node is configured with a concurrency limit of 1 and an inactivity timeout of 1 hour, so
 * without preemption the waiting invocation can never run within the test timeout.
 *
 * Note on the runtime behavior these tests are built around: a blocked queue asks for an eager
 * suspension only once, when it starts blocking. If at that moment the slot holder is not (yet)
 * marked idle, the waiter stays blocked until the inactivity timeout. The tests therefore make sure
 * the waiter starts blocking only after the holder reported it is idle, or rely on the holder never
 * being idle.
 *
 * Single-node and single-partition only: the concurrency limit is per node, and eager suspension
 * only preempts invocations of the partition whose queue is blocked.
 */
class Preemption {

  companion object {
    @RegisterExtension
    @JvmField
    val deployerExt: RestateDeployerExtension = RestateDeployerExtension {
      withServiceSpec(
          ServiceSpec.defaultBuilder()
              .withServices(
                  Proxy::class,
                  TestUtilsService::class,
                  VirtualObjectCommandInterpreter::class,
              )
      )
      // Eager suspension works within a partition: use a single one so all invocations share it.
      withEnv("RESTATE_DEFAULT_NUM_PARTITIONS", "1")
      withEnv("RESTATE_WORKER__INVOKER__CONCURRENT_INVOCATIONS_LIMIT", "1")
      withEnv("RESTATE_WORKER__INVOKER__INACTIVITY_TIMEOUT", "1h")
    }
  }

  /**
   * The signal holder holds the only slot and awaits a signal. An echo call must preempt it and
   * complete right away. Resolving the signal afterwards resumes the holder, which then completes
   * too.
   */
  @Test
  @Timeout(value = 60, unit = TimeUnit.SECONDS)
  @DisplayName("An invocation awaiting a signal is preempted to free the slot for another one")
  fun preemptWhileAwaitingSignal(
      @InjectClient ingressClient: Client,
      @InjectAdminURI adminURI: URI,
  ) =
      runTest(timeout = 60.seconds) {
        val signalName = "unblock"
        val holder =
            ingressClient
                .toVirtualObject<VirtualObjectCommandInterpreter>(UUID.randomUUID().toString())
                .request {
                  interpretCommands(InterpretRequest(listOf(AwaitOne(CreateSignal(signalName)))))
                }
                .options(idempotentCallOptions)
                .send()
        val holderId = holder.invocationId()

        // Send the echo only once the runtime got the holder's AwaitingOn, otherwise the echo can
        // start blocking on the slot before the holder is idle (see the class KDoc).
        await withAlias
            "holder to report it's awaiting" untilAsserted
            {
              assertThat(getLastAwaitingOnFuture(adminURI, holderId)).isNotNull()
            }

        // Can only run if the holder gets preempted: the inactivity timeout is 1h.
        assertThat(
                ingressClient
                    .toService<TestUtilsService>()
                    .request { echo("ping") }
                    .options(idempotentCallOptions)
                    .call()
                    .response
            )
            .isEqualTo("ping")
        assertThat(getVQueueEntry(adminURI, holderId)?.numSuspensions)
            .`as`("holder suspensions")
            .isGreaterThanOrEqualTo(1)

        ingressClient
            .toService<TestUtilsService>()
            .request {
              resolveSignal(TestUtilsService.ResolveSignalRequest(holderId, signalName, "done"))
            }
            .options(idempotentCallOptions)
            .call()

        assertThat(holder.attachSuspend().response).isEqualTo("done")
      }

  /**
   * Proxy.call holds the only slot and awaits a call to TestUtilsService.echo. Without preemption
   * the callee never runs, and the caller never completes (deadlock until the 1h inactivity
   * timeout).
   *
   * Disabled because of a race in the runtime: a blocked queue asks for an eager suspension only
   * once, when it starts blocking. The callee is journaled and starts blocking on the slot before
   * the caller's AwaitingOn reaches the invoker, so nothing is marked idle at that moment, and when
   * the AwaitingOn arrives a few ms later nothing asks again. Trace of a failing run with the TS
   * SDK (SDK = shared core, RT = runtime, times in ms):
   * ```
   * RT   .1170  Proxy/call  inbox -> running, invoker opens stream to deployment
   * SDK  .1350  sys_call(TestUtilsService/echo)  -> CallHandle{ inv_id: 17, result: 18 }
   * SDK  .1360  take_output ==> CallCommand{ echo, invocation_id_notification_idx=1, result_completion_id=2 }
   * SDK  .1380  do_await(first_completed(18, cancel=1)) -> WaitingExternalProgress
   * RT   .1387  Write journal Command(Call), write + forward Notification(CallInvocationId)
   * RT   .1405  callee ->inbox      <== blocks on the slot, asks for an eager suspension (once)
   * SDK  .1400  take_output ==> AwaitingOn{ completions:[2], signals:[1], FIRST_COMPLETED,
   *                                         executing_side_effects: false }      (#1)
   * SDK  .1410  notify_input <== Notification(CallInvocationId)
   * SDK  .1430  take_output ==> AwaitingOn{ same as #1 }                         (#2)
   *       ...   nothing until the test timeout
   * ```
   *
   * The SDK behaves correctly. Re-enable once the runtime re-requests the eager suspension when an
   * invocation becomes idle while a queue is blocked on its slot.
   */
  @Disabled("Race in the runtime eager suspension, see KDoc")
  @Test
  @Timeout(value = 60, unit = TimeUnit.SECONDS)
  @DisplayName("An invocation awaiting a call is preempted to free the slot for the callee")
  fun preemptWhileAwaiting(@InjectClient ingressClient: Client) =
      runTest(timeout = 60.seconds) {
        val response =
            ingressClient
                .toService<Proxy>()
                .request {
                  call(
                      Proxy.ProxyRequest(
                          extractServiceName(TestUtilsService::class.java),
                          null,
                          "echo",
                          Json.encodeToString("ping").encodeToByteArray(),
                      )
                  )
                }
                .options(idempotentCallOptions)
                .call()
                .response

        assertThat(response).isEqualTo(Json.encodeToString("ping").encodeToByteArray())
      }

  /**
   * The holder executes a long `RunSleeps`. While a ctx.run executes, the SDK must not report the
   * invocation as idle, so the runtime must not preempt it, and the waiter (an echo call) must keep
   * waiting for the slot until the holder completes.
   *
   * The waiter is sent only once the holder is running, so it starts blocking on the slot (and asks
   * for an eager suspension) while the holder is inside the run. Afterwards, the holder's
   * `num_suspensions` in sys_vqueues must be 0. The finished entry is kept because the holder is
   * sent with an idempotency key.
   */
  @Test
  @Timeout(value = 60, unit = TimeUnit.SECONDS)
  @DisplayName("An invocation executing a ctx.run is not preempted")
  fun noPreemptionWhileRunning(
      @InjectClient ingressClient: Client,
      @InjectAdminURI adminURI: URI,
  ) =
      runTest(timeout = 60.seconds) {
        val holder =
            ingressClient
                .toVirtualObject<VirtualObjectCommandInterpreter>(UUID.randomUUID().toString())
                .request {
                  interpretCommands(
                      InterpretRequest(
                          listOf(AwaitOne(RunSleeps(10.seconds.inWholeMilliseconds, "done")))
                      )
                  )
                }
                .options(idempotentCallOptions)
                .send()
        val holderId = holder.invocationId()

        await withAlias
            "holder to be running" untilAsserted
            {
              assertThat(getVQueueEntry(adminURI, holderId)?.stage).isEqualTo("running")
            }

        // Blocks until the holder completes, as the holder can't be preempted.
        val waiterResponse =
            ingressClient
                .toService<TestUtilsService>()
                .request { echo("ping") }
                .options(idempotentCallOptions)
                .call()
                .response
        assertThat(waiterResponse).isEqualTo("ping")
        assertThat(holder.attachSuspend().response).isEqualTo("done")

        val holderEntry = getVQueueEntry(adminURI, holderId)
        assertThat(holderEntry).isNotNull()
        assertThat(holderEntry!!.stage).isEqualTo("finished")
        assertThat(holderEntry.numSuspensions)
            .`as`("holder suspensions; > 0 means it was preempted while executing ctx.run")
            .isEqualTo(0)
      }
}
