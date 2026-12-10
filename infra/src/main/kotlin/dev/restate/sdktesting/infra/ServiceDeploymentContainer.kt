// Copyright (c) 2023 - Restate Software, Inc., Restate GmbH
//
// This file is part of the Restate SDK Test suite tool,
// which is released under the MIT license.
//
// You can find a copy of the license in file LICENSE in the root
// directory of this repository or package, or at
// https://github.com/restatedev/sdk-test-suite/blob/main/LICENSE
package dev.restate.sdktesting.infra

import dev.restate.sdktesting.infra.RestateDeployer.Companion.RESTATE_URI_ENV
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.PullPolicy
import org.testcontainers.utility.DockerImageName

class ServiceDeploymentContainer(
    dockerImageName: DockerImageName,
    private val hostname: String,
    network: Network,
    restateURI: String,
    envs: Map<String, String>,
) : GenericContainer<ServiceDeploymentContainer>(dockerImageName) {

  init {
    // we set the pull policy to default as usually the service image is local
    withImagePullPolicy(PullPolicy.defaultPolicy())

    withEnv(envs)
    withEnv("PORT", "9080")
    withEnv(RESTATE_URI_ENV, restateURI)

    this.network = network
    this.networkAliases = arrayListOf(hostname)
    withCreateContainerCmdModifier { it.withHostName(hostname) }

    withStartupAttempts(3)

    // Use our own instance: by default a container uses GenericContainer.DEFAULT_WAIT_STRATEGY, a
    // single instance that keeps its target container in a field. Test classes start containers in
    // parallel, so sharing it lets them check each other's containers. That instance is also used
    // by the Testcontainers sshd container behind exposeHostPort, which then fails to start.
    waitingFor(Wait.defaultWaitStrategy())
  }

  fun configureLogger(testReportDir: String): ServiceDeploymentContainer {
    this.withLogConsumer(ContainerLogger(testReportDir, hostname))
    return this
  }
}
