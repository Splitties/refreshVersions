package de.fayard.refreshVersions.core.internal

import de.fayard.refreshVersions.core.ModuleId
import de.fayard.refreshVersions.core.Version
import de.fayard.refreshVersions.core.extensions.okhttp.await
import de.fayard.refreshVersions.core.internal.xor.Xor
import okhttp3.OkHttpClient
import okhttp3.Request
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

internal class MavenDependencyVersionsFetcherHttp(
    private val httpClient: OkHttpClient,
    moduleId: ModuleId.Maven,
    val repoUrl: String,
    private val repoAuthorization: String?
) : MavenDependencyVersionsFetcher(
    moduleId = moduleId,
    repoUrl = repoUrl
) {

    init {
        require(repoUrl.endsWith('/'))
    }

    private val request = Request.Builder().apply {
        val metadataUrlForArtifact = moduleId.let { (group, name) ->
            "$repoUrl${group.replace('.', '/')}/$name/maven-metadata.xml"
        }
        url(metadataUrlForArtifact)
        header(
            name = "Authorization",
            value = repoAuthorization ?: return@apply
        )
    }.build()

    override suspend fun attemptGettingXmlMetadata(): Xor<String?, FailureCause.CommunicationIssue> = runCatching {
        httpClient.newCall(request).await().use { response ->
            if (response.isSuccessful) {
                Xor.First(response.use { it.body!!.string() })
            } else when (response.code) {
                403 -> when {
                    repoUrl.let {
                        it.startsWith("https://dl.bintray.com") || it.startsWith("https://jcenter.bintray.com")
                    } -> Xor.First(null) // Artifact not available on jcenter nor bintray, post "sunset" announcement.
                    else -> Xor.Second(
                        FailureCause.CommunicationIssue.HttpResponse(
                            statusCode = response.code,
                            exception = HttpException(Response.error<Any?>(response.code, response.body!!))
                        )
                    )
                }
                404 -> Xor.First(null) // Normal not found result
                401 -> Xor.First(null) // Returned by some repositories that have optional authentication (like jitpack.io)
                else -> Xor.Second(
                    FailureCause.CommunicationIssue.HttpResponse(
                        statusCode = response.code,
                        exception = HttpException(Response.error<Any?>(response.code, response.body!!))
                    )
                )
            }
        }
    }.getOrElse {
        Xor.Second(FailureCause.CommunicationIssue.NetworkIssue(it as? IOException ?: IOException(it)))
    }

    override suspend fun attemptGettingPublicationTimestampMillis(version: Version): Long? = runCatching {
        val group = moduleId.group!!.replace('.', '/')
        val name = moduleId.name
        val pomUrl = "$repoUrl$group/$name/${version.value}/$name-${version.value}.pom"
        val headRequest = Request.Builder().apply {
            url(pomUrl)
            head()
            repoAuthorization?.let { header(name = "Authorization", value = it) }
        }.build()
        httpClient.newCall(headRequest).await().use { response ->
            if (response.isSuccessful) response.headers.getDate("Last-Modified")?.time else null
        }
    }.getOrNull()
}
