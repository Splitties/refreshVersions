package de.fayard.refreshVersions.core.internal

import de.fayard.refreshVersions.core.DependencyVersionsFetcher
import de.fayard.refreshVersions.core.ModuleId
import de.fayard.refreshVersions.core.Version
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MinimumReleaseAgeTest {

    private val moduleId = ModuleId.Maven(group = "com.example", name = "lib")
    private val nowMillis = TimeUnit.DAYS.toMillis(1_000)
    private fun daysAgo(days: Long) = nowMillis - TimeUnit.DAYS.toMillis(days)

    private val resultMode = VersionCandidatesResultMode(
        filterMode = VersionCandidatesResultMode.FilterMode.AllIntermediateVersions,
        sortingMode = VersionCandidatesResultMode.SortingMode.ByVersion
    )

    private class FakeFetcher(
        moduleId: ModuleId,
        repoKey: String,
        private val publicationTimes: Map<String, Long?>
    ) : DependencyVersionsFetcher(moduleId, repoKey) {

        override suspend fun attemptGettingAvailableVersions(versionFilter: ((Version) -> Boolean)?): Result {
            val versions = publicationTimes.keys.map { Version(it) }
            return Result.Success(
                lastUpdateTimestampMillis = 0,
                availableVersions = if (versionFilter == null) versions else versions.filter(versionFilter)
            )
        }

        override suspend fun attemptGettingPublicationTimestampMillis(version: Version): Long? {
            return publicationTimes[version.value]
        }
    }

    @Test
    fun `Versions published within the minimum release age are hidden`() = runBlocking {
        val fetcher = FakeFetcher(
            moduleId = moduleId,
            repoKey = "repo",
            publicationTimes = mapOf(
                "1.0.0" to daysAgo(100),
                "1.1.0" to daysAgo(30),
                "1.1.1" to daysAgo(2),
                "1.2.0" to daysAgo(8),
                "2.0.0" to daysAgo(1),
            )
        )
        val (versions, failures) = listOf(fetcher).getVersionCandidates(
            currentVersion = Version("1.0.0"),
            resultMode = resultMode,
            minimumReleaseAgeInDays = 7,
            nowMillis = nowMillis
        )
        assertEquals(emptyList(), failures)
        assertEquals(listOf("1.1.0", "1.2.0"), versions.map { it.value })
    }

    @Test
    fun `Versions with an unknown publication time are kept`() = runBlocking {
        val fetcher = FakeFetcher(
            moduleId = moduleId,
            repoKey = "repo",
            publicationTimes = mapOf("1.0.0" to daysAgo(100), "1.1.0" to null, "1.2.0" to daysAgo(1))
        )
        val (versions, _) = listOf(fetcher).getVersionCandidates(
            currentVersion = Version("1.0.0"),
            resultMode = resultMode,
            minimumReleaseAgeInDays = 7,
            nowMillis = nowMillis
        )
        assertEquals(listOf("1.1.0"), versions.map { it.value })
    }

    @Test
    fun `Nothing is filtered when no minimum release age is set`() = runBlocking {
        val fetcher = FakeFetcher(
            moduleId = moduleId,
            repoKey = "repo",
            publicationTimes = mapOf("1.0.0" to daysAgo(100), "1.1.0" to daysAgo(1))
        )
        val (versions, _) = listOf(fetcher).getVersionCandidates(
            currentVersion = Version("1.0.0"),
            resultMode = resultMode,
            minimumReleaseAgeInDays = null,
            nowMillis = nowMillis
        )
        assertEquals(listOf("1.1.0"), versions.map { it.value })
    }

    @Test
    fun `Versions released before the current one are hidden`() = runBlocking {
        val fetcher = FakeFetcher(
            moduleId = moduleId,
            repoKey = "repo",
            publicationTimes = mapOf(
                "1.0.0" to daysAgo(100),
                "2.0.0" to daysAgo(50),
                "2.0.1" to daysAgo(40),
                "1.0.1" to daysAgo(30),
                "1.0.2" to null,
                "2.1.0" to daysAgo(1),
            )
        )
        val (versions, _) = listOf(fetcher).getVersionCandidates(
            currentVersion = Version("2.0.1"),
            resultMode = resultMode,
            minimumReleaseAgeInDays = null,
            hideVersionsReleasedBeforeCurrent = true,
            nowMillis = nowMillis
        )
        assertEquals(listOf("2.1.0"), versions.map { it.value })
    }

    @Test
    fun `Released before current and minimum release age combine`() = runBlocking {
        val fetcher = FakeFetcher(
            moduleId = moduleId,
            repoKey = "repo",
            publicationTimes = mapOf(
                "1.0.0" to daysAgo(30),
                "1.0.1" to daysAgo(20),
                "1.1.0" to daysAgo(60),
                "1.2.0" to daysAgo(10),
                "1.3.0" to daysAgo(2),
            )
        )
        val (versions, _) = listOf(fetcher).getVersionCandidates(
            currentVersion = Version("1.0.0"),
            resultMode = resultMode,
            minimumReleaseAgeInDays = 7,
            hideVersionsReleasedBeforeCurrent = true,
            nowMillis = nowMillis
        )
        assertEquals(listOf("1.0.1", "1.2.0"), versions.map { it.value })
    }

    @Test
    fun `Nothing is hidden as released before current when the current release date is unknown`() = runBlocking {
        val fetcher = FakeFetcher(
            moduleId = moduleId,
            repoKey = "repo",
            publicationTimes = mapOf("1.0.0" to null, "1.1.0" to daysAgo(300), "1.2.0" to daysAgo(1))
        )
        val (versions, _) = listOf(fetcher).getVersionCandidates(
            currentVersion = Version("1.0.0"),
            resultMode = resultMode,
            minimumReleaseAgeInDays = null,
            hideVersionsReleasedBeforeCurrent = true,
            nowMillis = nowMillis
        )
        assertEquals(listOf("1.1.0", "1.2.0"), versions.map { it.value })
    }

    @Test
    fun `Current release date is taken from any repository that knows it`() = runBlocking {
        val withoutDates = FakeFetcher(
            moduleId = moduleId,
            repoKey = "mirror",
            publicationTimes = mapOf("1.0.0" to null, "1.1.0" to daysAgo(200))
        )
        val withDates = FakeFetcher(
            moduleId = moduleId,
            repoKey = "repo",
            publicationTimes = mapOf("1.0.0" to daysAgo(100), "1.2.0" to daysAgo(150), "1.3.0" to daysAgo(10))
        )
        val (versions, _) = listOf(withoutDates, withDates).getVersionCandidates(
            currentVersion = Version("1.0.0"),
            resultMode = resultMode,
            minimumReleaseAgeInDays = null,
            hideVersionsReleasedBeforeCurrent = true,
            nowMillis = nowMillis
        )
        assertEquals(listOf("1.3.0"), versions.map { it.value })
    }

    @Test
    fun `Maven HTTP repositories report the POM Last-Modified date`() = runBlocking {
        val requests = mutableListOf<okhttp3.Request>()
        val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request().also { requests += it }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Last-Modified", "Tue, 17 Oct 2023 02:23:57 GMT")
                .body("".toResponseBody())
                .build()
        }.build()
        val fetcher = MavenDependencyVersionsFetcherHttp(
            httpClient = httpClient,
            moduleId = moduleId,
            repoUrl = "https://repo.example.com/maven2/",
            repoAuthorization = "Bearer token"
        )
        val timestamp = fetcher.attemptGettingPublicationTimestampMillis(Version("1.2.3"))
        assertEquals(1697509437000L, timestamp)
        val request = requests.single()
        assertEquals("HEAD", request.method)
        assertEquals("https://repo.example.com/maven2/com/example/lib/1.2.3/lib-1.2.3.pom", request.url.toString())
        assertEquals("Bearer token", request.header("Authorization"))
    }

    @Test
    fun `Maven HTTP repositories without a Last-Modified header report no date`() = runBlocking {
        val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(404)
                .message("Not Found")
                .body("".toResponseBody())
                .build()
        }.build()
        val fetcher = MavenDependencyVersionsFetcherHttp(
            httpClient = httpClient,
            moduleId = moduleId,
            repoUrl = "https://repo.example.com/maven2/",
            repoAuthorization = null
        )
        assertNull(fetcher.attemptGettingPublicationTimestampMillis(Version("1.2.3")))
    }

    @Test
    fun `Maven file repositories report the POM modification date`(@TempDir repoDir: File) = runBlocking {
        val pom = repoDir.resolve("com/example/lib/1.2.3/lib-1.2.3.pom")
        pom.parentFile.mkdirs()
        pom.writeText("<project/>")
        val lastModified = daysAgo(10)
        pom.setLastModified(lastModified)
        val fetcher = MavenDependencyVersionsFetcherFile(moduleId = moduleId, repoUrl = "file:${repoDir.path}/")

        assertEquals(lastModified, fetcher.attemptGettingPublicationTimestampMillis(Version("1.2.3")))
        assertNull(fetcher.attemptGettingPublicationTimestampMillis(Version("9.9.9")))
    }
}
