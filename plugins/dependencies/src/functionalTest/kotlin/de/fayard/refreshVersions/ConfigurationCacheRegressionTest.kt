package de.fayard.refreshVersions

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.UnexpectedBuildFailure
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.StringWriter

/**
 * Regression test for the configuration cache crash.
 *
 * Before the fix, running `refreshVersions` with the configuration cache enabled stored a
 * configuration cache entry, and a later invocation in a fresh process reused it. Reusing the entry
 * skips the configuration phase, so the plugin's configuration-time singletons (notably
 * `OutputFile.rootDir`, initialized in the plugin's `apply` block) were never set, and the task
 * failed at execution with:
 *
 *     lateinit property rootDir has not been initialized
 *
 * The fix marks the `refreshVersions` (and `refreshVersionsCleanup`) tasks as
 * `notCompatibleWithConfigurationCache`. As a result Gradle refuses to store a cache entry for them,
 * so a stale entry can never be reused in a fresh process.
 *
 * Reproducing the raw crash from TestKit is impractical: TestKit keeps a long-lived daemon, so the
 * singleton stays populated between runs and masks the failure. Instead this test verifies the
 * fix's mechanism directly: with the configuration cache enabled, the task must be reported as
 * incompatible and no entry must be stored. On the unpatched plugin, Gradle stores (and would
 * reuse) an entry, so both assertions fail.
 */
class ConfigurationCacheRegressionTest {

    @Test
    fun `refreshVersions opts out of the configuration cache`(
        @TempDir projectDir: File,
        @TempDir testKitDir: File,
    ) {
        setupFixtureProject(projectDir)

        val output = runRefreshVersions(projectDir, testKitDir)

        assertTrue(
            output.contains("incompatible task was found"),
            "Expected the refreshVersions task to be reported as incompatible with the " +
                "configuration cache, but it was not:\n$output",
        )
        assertFalse(
            output.contains("Configuration cache entry stored"),
            "refreshVersions must not store a configuration cache entry (it is " +
                "notCompatibleWithConfigurationCache):\n$output",
        )
    }

    private fun setupFixtureProject(projectDir: File) {
        projectDir.resolve("settings.gradle.kts").writeText(
            """
            import de.fayard.refreshVersions.core.FeatureFlag

            plugins {
                id("de.fayard.refreshVersions")
            }

            refreshVersions {
                featureFlags {
                    // Avoid the network round-trip that checks for newer Gradle versions.
                    disable(FeatureFlag.GRADLE_UPDATES)
                }
            }

            rootProject.name = "refresh-versions-config-cache-fixture"
            """.trimIndent(),
        )
        projectDir.resolve("build.gradle.kts").writeText("")
    }

    /**
     * Runs the task and returns the captured Gradle output whether the build succeeds or fails, so
     * the test can assert on the output regardless of unrelated failures (for instance no network
     * access).
     */
    private fun runRefreshVersions(projectDir: File, testKitDir: File): String {
        val output = StringWriter()
        val runner = GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withPluginClasspath()
            .withArguments("refreshVersions", "--configuration-cache", "--stacktrace")
            .forwardStdOutput(output)
            .forwardStdError(output)
        return try {
            runner.build()
            output.toString()
        } catch (failure: UnexpectedBuildFailure) {
            output.toString()
        } catch (other: Throwable) {
            throw IllegalStateException("Build did not run. Captured output:\n$output", other)
        }
    }
}
