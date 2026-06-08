// Copyright 2022-2026 The Connect Authors
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.connectrpc.cronet

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import java.io.File

/**
 * Guards cronet-driver.AC7.1: the driver must use only the stable Cronet
 * `BidirectionalStream` API, never the deprecated `Experimental*` types or reflection
 * to reach them.
 */
class StableApiTest {
    @Test
    fun driverUsesNoExperimentalCronetApiOrReflection() {
        val sourceRoot = File("src/main/kotlin")
        assertThat(sourceRoot)
            .withFailMessage("expected to find driver sources at %s (cwd=%s)", sourceRoot.absolutePath, File(".").absolutePath)
            .exists()

        val offenders = mutableListOf<String>()
        sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                file.readLines().forEachIndexed { index, line ->
                    for (forbidden in FORBIDDEN) {
                        if (line.contains(forbidden)) {
                            offenders.add("${file.name}:${index + 1}: $forbidden")
                        }
                    }
                }
            }

        assertThat(offenders)
            .withFailMessage("driver must not use experimental Cronet API or reflection: %s", offenders)
            .isEmpty()
    }

    private companion object {
        val FORBIDDEN = listOf(
            "ExperimentalCronetEngine",
            "ExperimentalBidirectionalStream",
            "org.chromium.net.Experimental",
            "java.lang.reflect",
            "kotlin.reflect",
        )
    }
}
