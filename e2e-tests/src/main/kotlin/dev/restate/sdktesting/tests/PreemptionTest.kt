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
import dev.restate.client.kotlin.response
import dev.restate.client.kotlin.toService
import dev.restate.sdk.annotation.Handler
import dev.restate.sdk.annotation.Name
import dev.restate.sdk.annotation.Service
import dev.restate.sdk.endpoint.Endpoint
import dev.restate.sdk.kotlin.toService
import dev.restate.sdktesting.infra.*
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.extension.RegisterExtension

/**
 * Copy of the disabled `Preemption.preemptWhileAwaiting` sdk-test, to try out the eager suspension
 * race (see the KDoc there for the trace).
 *
 * [Caller] holds the only invoker slot and awaits a call to [Callee]. The callee can only run if
 * the runtime preempts the caller; the inactivity timeout is 1h, so otherwise the test times out.
 *
 * To try it, remove `@Disabled`, then run:
 * ```
 * ./gradlew :e2e-tests:run --args='run --test-suite=default --test-name=PreemptionTest'
 * ```
 *
 * Note: the Java SDK used here doesn't send AwaitingOn yet, so with it the test always hangs,
 * independently of the race.
 */
class PreemptionTest {

  @Service
  @Name("PreemptionCaller")
  class Caller {
    @Handler
    suspend fun call(value: String): String =
        toService<Callee>().request { echo(value) }.call().await()
  }

  @Service
  @Name("PreemptionCallee")
  class Callee {
    @Handler suspend fun echo(value: String): String = value
  }

  companion object {
    @RegisterExtension
    @JvmField
    val deployerExt: RestateDeployerExtension = RestateDeployerExtension {
      withEndpoint(Endpoint.bind(Caller()).bind(Callee()))
      // Eager suspension only preempts invocations of the partition whose queue is blocked.
      withEnv("RESTATE_DEFAULT_NUM_PARTITIONS", "1")
      withEnv("RESTATE_WORKER__INVOKER__CONCURRENT_INVOCATIONS_LIMIT", "1")
      withEnv("RESTATE_WORKER__INVOKER__INACTIVITY_TIMEOUT", "1h")
    }
  }

  @Disabled(
      "Race in the runtime eager suspension, see Preemption.preemptWhileAwaiting in sdk-tests"
  )
  @Test
  @Timeout(value = 60, unit = TimeUnit.SECONDS)
  @DisplayName("An invocation awaiting a call is preempted to free the slot for the callee")
  fun preemptWhileAwaiting(@InjectClient ingressClient: Client) =
      runTest(timeout = 60.seconds) {
        assertThat(
                ingressClient
                    .toService<Caller>()
                    .request { call("ping") }
                    .options(idempotentCallOptions)
                    .call()
                    .response
            )
            .isEqualTo("ping")
      }
}
