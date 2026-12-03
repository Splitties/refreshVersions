package de.fayard.refreshVersions.core.internal

import de.fayard.refreshVersions.core.DependencyVersionsFetcher
import de.fayard.refreshVersions.core.Version
import de.fayard.refreshVersions.core.internal.VersionCandidatesResultMode.FilterMode.*
import de.fayard.refreshVersions.core.internal.VersionCandidatesResultMode.SortingMode.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.TimeUnit

internal suspend fun List<DependencyVersionsFetcher>.getVersionCandidates(
    currentVersion: Version,
    resultMode: VersionCandidatesResultMode,
    minimumReleaseAgeInDays: Int? = RefreshVersionsConfigHolder.minimumReleaseAgeInDays,
    nowMillis: Long = System.currentTimeMillis()
): Pair<List<Version>, List<DependencyVersionsFetcher.Result.Failure>> {
    val results = getVersionCandidates(versionFilter = { it > currentVersion }).let { results ->
        if (minimumReleaseAgeInDays == null) results.map { (_, result) -> result }
        else results.withoutVersionsPublishedAfter(
            cutoffMillis = nowMillis - TimeUnit.DAYS.toMillis(minimumReleaseAgeInDays.toLong())
        )
    }
    return results.sortWith(resultMode)
}

/** Versions with an unknown publication time are kept. */
private suspend fun List<Pair<DependencyVersionsFetcher, DependencyVersionsFetcher.Result>>.withoutVersionsPublishedAfter(
    cutoffMillis: Long
): List<DependencyVersionsFetcher.Result> = coroutineScope {
    map { (fetcher, result) ->
        async {
            if (result !is DependencyVersionsFetcher.Result.Success) return@async result
            val versionsWithPublicationTime = result.availableVersions.map { version ->
                async { version to fetcher.attemptGettingPublicationTimestampMillis(version) }
            }.awaitAll()
            result.copy(
                availableVersions = versionsWithPublicationTime.mapNotNull { (version, publishedAtMillis) ->
                    version.takeIf { publishedAtMillis == null || publishedAtMillis <= cutoffMillis }
                }
            )
        }
    }.awaitAll()
}

internal fun List<DependencyVersionsFetcher.Result>.sortWith(
    resultMode: VersionCandidatesResultMode
): Pair<List<Version>, List<DependencyVersionsFetcher.Result.Failure>> {
    val results = this
    val versionsList = results.filterIsInstance<DependencyVersionsFetcher.Result.Success>()
    val failures = results.filterIsInstance<DependencyVersionsFetcher.Result.Failure>()
    return when (resultMode.filterMode) {
        AllIntermediateVersions -> when (resultMode.sortingMode) {
            is ByRepo -> versionsList.byRepoSorting(resultMode.sortingMode).flatMap {
                it.availableVersions.asSequence()
            }
            ByVersion -> versionsList.flatMap { it.availableVersions.asSequence() }.sorted()
        }.distinct().toList()
        LatestByStabilityLevel -> when (resultMode.sortingMode) {
            is ByRepo -> versionsList.byRepoSorting(resultMode.sortingMode).flatMap {
                it.availableVersions.filterLatestByStabilityLevel().asSequence()
            }
            ByVersion -> versionsList.flatMap {
                it.availableVersions.filterLatestByStabilityLevel().asSequence()
            }.sorted()
        }.distinct().toList()
        Latest -> when (resultMode.sortingMode) {
            is ByRepo -> versionsList.byRepoSorting(resultMode.sortingMode).map {
                it.availableVersions.last()
            }.distinct().toList()
            is ByVersion -> listOf(versionsList.flatMap { it.availableVersions.asSequence() }.sorted().last())
        }
    } to failures
}

private fun List<DependencyVersionsFetcher.Result.Success>.byRepoSorting(
    sortingMode: ByRepo
): List<DependencyVersionsFetcher.Result.Success> = when (sortingMode) {
    ByRepo -> this
    ByRepo.LastUpdated -> sortedBy { it.lastUpdateTimestampMillis }
    ByRepo.LastVersionComparison -> sortedBy { it.availableVersions.last() }
}

private fun List<Version>.filterLatestByStabilityLevel(): List<Version> {
    return sortedDescending().fold<Version, List<Version>>(emptyList()) { acc, versionCandidate ->
        val previousStabilityLevel = acc.lastOrNull()?.stabilityLevel
            ?: return@fold acc + versionCandidate
        if (versionCandidate.stabilityLevel isMoreStableThan previousStabilityLevel) {
            acc + versionCandidate
        } else acc
    }.asReversed()
}

private suspend fun List<DependencyVersionsFetcher>.getVersionCandidates(
    versionFilter: ((Version) -> Boolean)? = null
): List<Pair<DependencyVersionsFetcher, DependencyVersionsFetcher.Result>> {

    require(isNotEmpty()) { "Cannot get version candidates with an empty fetchers list." }
    val moduleId = first().moduleId
    require(all { it.moduleId == moduleId })

    return coroutineScope {
        map { fetcher ->
            async {
                fetcher to fetcher.attemptGettingAvailableVersions(versionFilter = versionFilter)
            }
        }
    }.awaitAll().also { results ->
        if (results.isEmpty()) throw NoSuchElementException(buildString {
            append("$moduleId not found. ")
            appendLine("Searched the following repositories:")
            this@getVersionCandidates.forEach { appendLine("- ${it.repoUrlOrKey}") }
        })
    }.distinctBy { (_, result) ->
        when (result) {
            is DependencyVersionsFetcher.Result.Success -> result.availableVersions
            else -> result
        }
    }
}
