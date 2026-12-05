package com.aistudio.newtube.data.extractor

import android.net.Uri
import com.aistudio.newtube.data.local.ErrorLogDao
import com.aistudio.newtube.data.local.ErrorLogEntity
import com.aistudio.newtube.data.local.SubscriptionEntity
import com.aistudio.newtube.data.network.OkHttpDownloader
import com.aistudio.newtube.data.network.SponsorBlockAndDeArrowClient
import com.aistudio.newtube.domain.model.AudioStreamOption
import com.aistudio.newtube.domain.model.ChannelSummary
import com.aistudio.newtube.domain.model.ChapterItem
import com.aistudio.newtube.domain.model.CommentItem
import com.aistudio.newtube.domain.model.PlaylistSummary
import com.aistudio.newtube.domain.model.SearchContentFilter
import com.aistudio.newtube.domain.model.SearchResultItem
import com.aistudio.newtube.domain.model.SearchSortOption
import com.aistudio.newtube.domain.model.StreamDetails
import com.aistudio.newtube.domain.model.SubtitleOption
import com.aistudio.newtube.domain.model.VideoItem
import com.aistudio.newtube.domain.model.VideoStreamOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo
import org.schabi.newpipe.extractor.comments.CommentsInfo
import org.schabi.newpipe.extractor.comments.CommentsInfoItem
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.SubtitlesStream
import org.schabi.newpipe.extractor.stream.VideoStream
import java.util.concurrent.ConcurrentHashMap

data class PagedResult<T>(
    val items: List<T>,
    val nextPage: Page?,
    val handlerUrl: String = ""
)

data class ChannelPageData(
    val summary: ChannelSummary,
    val tabs: List<ChannelTabDescriptor>
)

data class ChannelTabDescriptor(
    val title: String,
    val handler: ListLinkHandler
)

data class PlaylistPageData(
    val summary: PlaylistSummary,
    val items: List<VideoItem>,
    val nextPage: Page?
)

class YouTubeRepository(
    private val downloader: OkHttpDownloader,
    private val sponsorBlockClient: SponsorBlockAndDeArrowClient,
    private val errorLogDao: ErrorLogDao
) {
    private val initMutex = Mutex()
    private var initialized = false

    private data class CachedFeed(val items: List<VideoItem>, val fetchedAt: Long)

    private val streamCache = ConcurrentHashMap<String, StreamDetails>()
    private val feedCache = ConcurrentHashMap<String, CachedFeed>()

    suspend fun ensureInitialized(languageCode: String = "en", countryCode: String = "US") {
        initMutex.withLock {
            if (!initialized) {
                NewPipe.init(
                    downloader,
                    Localization(languageCode, countryCode),
                    ContentCountry(countryCode)
                )
                initialized = true
            } else {
                NewPipe.setupLocalization(
                    Localization(languageCode, countryCode),
                    ContentCountry(countryCode)
                )
            }
        }
    }

    fun clearMemoryCaches() {
        streamCache.clear()
        feedCache.clear()
    }

    fun clearSessionCaches() {
        clearMemoryCaches()
    }

    fun trimCachesOnLowMemory() {
        if (streamCache.size > 8) {
            streamCache.clear()
        }
        if (feedCache.size > 4) {
            feedCache.clear()
        }
    }

    suspend fun fetchStreamEnhancements(
        videoId: String,
        fetchSponsorBlock: Boolean,
        fetchDeArrow: Boolean
    ): Pair<List<com.aistudio.newtube.domain.model.SponsorSegment>, String?> = withContext(Dispatchers.IO) {
        coroutineScope {
            val sbDeferred = async {
                if (fetchSponsorBlock) runCatching { sponsorBlockClient.fetchSkipSegments(videoId) }.getOrDefault(emptyList())
                else emptyList()
            }
            val daDeferred = async {
                if (fetchDeArrow) runCatching { sponsorBlockClient.fetchDeArrowTitle(videoId) }.getOrNull()
                else null
            }
            val segments = sbDeferred.await()
            val deArrow = daDeferred.await()
            streamCache[videoId]?.let { cached ->
                streamCache[videoId] = cached.copy(
                    sponsorSegments = if (segments.isNotEmpty()) segments else cached.sponsorSegments,
                    deArrowTitle = deArrow ?: cached.deArrowTitle
                )
            }
            segments to deArrow
        }
    }

    suspend fun fetchHomeRecommendations(
        recentWatchUrls: List<String>,
        subscriptions: List<SubscriptionEntity>,
        forceRefresh: Boolean = false
    ): Result<List<VideoItem>> = withContext(Dispatchers.IO) {
        runCatchingLogged("HomeRecommendations") {
            ensureInitialized()
            val cacheKey = "home_rec_${recentWatchUrls.take(3).joinToString(",")}_${subscriptions.size}"
            val cached = feedCache[cacheKey]
            if (!forceRefresh && cached != null && System.currentTimeMillis() - cached.fetchedAt < 8 * 60_000L) {
                return@runCatchingLogged cached.items
            }

            val yt = ServiceList.YouTube
            val results = coroutineScope {
                val historyRelatedDeferred = recentWatchUrls.take(2).map { url ->
                    async {
                        runCatching {
                            val details = extractStreamDetails(
                                videoUrlOrId = url,
                                forceRefresh = false,
                                fetchSponsorBlock = false,
                                fetchDeArrow = false
                            ).getOrNull()
                            details?.relatedVideos.orEmpty()
                        }.getOrDefault(emptyList())
                    }
                }

                val subUploadsDeferred = async {
                    if (subscriptions.isEmpty()) emptyList()
                    else fetchSubscriptionsFeed(subscriptions.take(6)).getOrDefault(emptyList())
                }

                val discoveryTopics = listOf(
                    "documentary science explained",
                    "live music performance full",
                    "technology engineering deep dive",
                    "gaming retrospective review"
                )
                val discoveryDeferred = discoveryTopics.map { topic ->
                    async {
                        runCatching {
                            val qh = yt.searchQHFactory.fromQuery(topic, listOf("videos"), "")
                            val info = SearchInfo.getInfo(yt, qh)
                            info.relatedItems
                                .filterIsInstance<StreamInfoItem>()
                                .filter { !it.isShortFormContent && !it.url.contains("/shorts/") }
                                .map { it.toVideoItem() }
                                .take(8)
                        }.getOrDefault(emptyList())
                    }
                }

                val related = historyRelatedDeferred.awaitAll().flatten()
                val subVideos = subUploadsDeferred.await()
                val discovery = discoveryDeferred.awaitAll()

                val interleaved = buildList {
                    val maxLen = maxOf(related.size, subVideos.size, discovery.maxOfOrNull { it.size } ?: 0)
                    for (i in 0 until maxLen) {
                        if (i < subVideos.size) add(subVideos[i])
                        if (i < related.size) add(related[i])
                        discovery.forEach { bucket ->
                            if (i < bucket.size) add(bucket[i])
                        }
                    }
                }
                interleaved
                    .filter { !it.isShorts && !it.url.contains("/shorts/") }
                    .distinctBy { it.videoId }
            }

            feedCache[cacheKey] = CachedFeed(results, System.currentTimeMillis())
            results
        }
    }

    suspend fun fetchCategoryFeed(categoryQuery: String, forceRefresh: Boolean = false): Result<List<VideoItem>> =
        withContext(Dispatchers.IO) {
            runCatchingLogged("Category:$categoryQuery") {
                ensureInitialized()
                val cacheKey = "cat_$categoryQuery"
                val cached = feedCache[cacheKey]
                if (!forceRefresh && cached != null && System.currentTimeMillis() - cached.fetchedAt < 10 * 60_000L) {
                    return@runCatchingLogged cached.items
                }
                val yt = ServiceList.YouTube
                val qh = yt.searchQHFactory.fromQuery(categoryQuery, listOf("videos"), "")
                val info = SearchInfo.getInfo(yt, qh)
                val videos = info.relatedItems
                    .filterIsInstance<StreamInfoItem>()
                    .filter { !it.isShortFormContent && !it.url.contains("/shorts/") }
                    .map { it.toVideoItem() }
                feedCache[cacheKey] = CachedFeed(videos, System.currentTimeMillis())
                videos
            }
        }

    suspend fun fetchSubscriptionsFeed(
        subscriptions: List<SubscriptionEntity>
    ): Result<List<VideoItem>> = withContext(Dispatchers.IO) {
        if (subscriptions.isEmpty()) return@withContext Result.success(emptyList())
        runCatchingLogged("SubscriptionsFeed") {
            ensureInitialized()
            val yt = ServiceList.YouTube
            coroutineScope {
                subscriptions.take(25).map { sub ->
                    async {
                        runCatching {
                            val feedExtractor = yt.getFeedExtractor(sub.channelUrl)
                            if (feedExtractor != null) {
                                feedExtractor.fetchPage()
                                feedExtractor.initialPage.items
                                    .filterIsInstance<StreamInfoItem>()
                                    .filter { !it.isShortFormContent && !it.url.contains("/shorts/") }
                                    .take(10)
                                    .map {
                                        it.toVideoItem().copy(
                                            channelAvatarUrl = sub.avatarUrl.ifBlank { it.uploaderAvatars.bestUrl() }
                                        )
                                    }
                            } else {
                                emptyList()
                            }
                        }.getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
            }
        }
    }

    suspend fun getSearchSuggestions(query: String): List<String> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        runCatching {
            ensureInitialized()
            ServiceList.YouTube.suggestionExtractor.suggestionList(query)
        }.getOrDefault(emptyList())
    }

    suspend fun search(
        query: String,
        filter: SearchContentFilter,
        sort: SearchSortOption,
        page: Page? = null
    ): Result<PagedResult<SearchResultItem>> = withContext(Dispatchers.IO) {
        runCatchingLogged("Search:$query") {
            ensureInitialized()
            val yt = ServiceList.YouTube
            val filters = if (filter == SearchContentFilter.ALL) emptyList() else listOf(filter.apiFilter)
            val sortParam = when (sort) {
                SearchSortOption.RELEVANCE -> ""
                SearchSortOption.UPLOAD_DATE -> "creation_date"
                SearchSortOption.VIEW_COUNT -> "views"
            }
            val qh = yt.searchQHFactory.fromQuery(query, filters, sortParam)
            val pageData = if (page == null) {
                val info = SearchInfo.getInfo(yt, qh)
                PagedResult(
                    items = info.relatedItems
                        .filterNot { it is StreamInfoItem && (it.isShortFormContent || it.url.contains("/shorts/")) }
                        .mapNotNull { it.toSearchResultItem() },
                    nextPage = info.nextPage,
                    handlerUrl = info.url
                )
            } else {
                val more = SearchInfo.getMoreItems(yt, qh, page)
                PagedResult(
                    items = more.items
                        .filterNot { it is StreamInfoItem && (it.isShortFormContent || it.url.contains("/shorts/")) }
                        .mapNotNull { it.toSearchResultItem() },
                    nextPage = more.nextPage,
                    handlerUrl = qh.url
                )
            }
            pageData
        }
    }

    suspend fun extractStreamDetails(
        videoUrlOrId: String,
        forceRefresh: Boolean = false,
        fetchSponsorBlock: Boolean = true,
        fetchDeArrow: Boolean = false
    ): Result<StreamDetails> = withContext(Dispatchers.IO) {
        val watchUrl = normalizeVideoUrl(videoUrlOrId)
        val videoId = extractVideoId(watchUrl)
        runCatchingLogged("ExtractStream:$videoId") {
            ensureInitialized()
            val cached = streamCache[videoId]
            if (!forceRefresh && cached != null && !cached.isExpired()) {
                return@runCatchingLogged cached
            }

            val info = StreamInfo.getInfo(ServiceList.YouTube, watchUrl)

            val muxed = info.videoStreams
                .filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
                .mapNotNull { it.toVideoStreamOption(isVideoOnly = false) }
                .filter { CodecCompatibility.isStreamPlayable(it) }
                .sortedWith(compareByDescending<VideoStreamOption> { it.height }.thenByDescending { it.fps })

            val videoOnly = info.videoOnlyStreams
                .filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
                .mapNotNull { it.toVideoStreamOption(isVideoOnly = true) }
                .filter { CodecCompatibility.isStreamPlayable(it) }
                .sortedWith(
                    compareByDescending<VideoStreamOption> { it.height }
                        .thenByDescending { it.fps }
                        .thenByDescending { CodecCompatibility.codecPriorityScore(it.codecLabel) }
                )

            val audio = info.audioStreams
                .filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
                .mapNotNull { it.toAudioStreamOption() }
                .sortedByDescending { it.bitrate }

            val subtitles = info.subtitles
                .mapNotNull { it.toSubtitleOption() }
                .distinctBy { "${it.languageCode}_${it.isAutoGenerated}" }

            val chapters = info.streamSegments.map { seg ->
                ChapterItem(
                    title = seg.title ?: "",
                    startTimeSeconds = seg.startTimeSeconds,
                    thumbnailUrl = seg.previewUrl.orEmpty()
                )
            }

            val related = info.relatedItems
                .filterIsInstance<StreamInfoItem>()
                .filter { !it.isShortFormContent && !it.url.contains("/shorts/") }
                .map { it.toVideoItem() }

            val sponsorSegments = if (fetchSponsorBlock) {
                sponsorBlockClient.fetchSkipSegments(info.id ?: videoId)
            } else emptyList()

            val deArrowTitle = if (fetchDeArrow) {
                sponsorBlockClient.fetchDeArrowTitle(info.id ?: videoId)
            } else null

            val details = StreamDetails(
                videoId = info.id ?: videoId,
                url = info.url ?: watchUrl,
                title = info.name ?: "",
                description = info.description?.content ?: "",
                channelName = info.uploaderName ?: "Unknown",
                channelId = extractChannelId(info.uploaderUrl),
                channelUrl = info.uploaderUrl ?: "",
                channelAvatarUrl = info.uploaderAvatars.bestUrl(),
                subscriberCount = info.uploaderSubscriberCount,
                thumbnailUrl = info.thumbnails.bestUrl(),
                viewCount = info.viewCount,
                likeCount = info.likeCount,
                uploadDateText = info.textualUploadDate ?: "",
                durationSeconds = info.duration,
                isLive = info.streamType.name.contains("LIVE", ignoreCase = true),
                isShorts = info.isShortFormContent,
                dashManifestUrl = info.dashMpdUrl?.takeIf { it.isNotBlank() },
                hlsManifestUrl = info.hlsUrl?.takeIf { it.isNotBlank() },
                videoOnlyStreams = videoOnly,
                muxedStreams = muxed,
                audioStreams = audio,
                subtitles = subtitles,
                chapters = chapters,
                relatedVideos = related,
                sponsorSegments = sponsorSegments,
                deArrowTitle = deArrowTitle
            )
            streamCache[details.videoId] = details
            details
        }
    }

    suspend fun fetchChannelDetails(channelUrl: String): Result<ChannelPageData> =
        withContext(Dispatchers.IO) {
            runCatchingLogged("Channel:$channelUrl") {
                ensureInitialized()
                val info = ChannelInfo.getInfo(ServiceList.YouTube, channelUrl)
                val summary = ChannelSummary(
                    channelId = info.id ?: extractChannelId(channelUrl),
                    url = info.url ?: channelUrl,
                    name = info.name ?: "Channel",
                    avatarUrl = info.avatars.bestUrl(),
                    bannerUrl = info.banners.bestUrl(),
                    subscriberCount = info.subscriberCount,
                    description = info.description ?: "",
                    isVerified = info.isVerified
                )
                val tabs = info.tabs.mapNotNull { handler ->
                    val label = handler.contentFilters.firstOrNull()?.replaceFirstChar { it.uppercase() }
                        ?: "Videos"
                    if (label.equals("Shorts", ignoreCase = true)) null
                    else ChannelTabDescriptor(title = label, handler = handler)
                }
                ChannelPageData(summary = summary, tabs = tabs)
            }
        }

    suspend fun fetchChannelTabItems(
        handler: ListLinkHandler,
        page: Page? = null
    ): Result<PagedResult<SearchResultItem>> = withContext(Dispatchers.IO) {
        runCatchingLogged("ChannelTab:${handler.url}") {
            ensureInitialized()
            val yt = ServiceList.YouTube
            if (page == null) {
                val tabInfo = ChannelTabInfo.getInfo(yt, handler)
                PagedResult(
                    items = tabInfo.relatedItems
                        .filterNot { it is StreamInfoItem && (it.isShortFormContent || it.url.contains("/shorts/")) }
                        .mapNotNull { it.toSearchResultItem() },
                    nextPage = tabInfo.nextPage,
                    handlerUrl = handler.url
                )
            } else {
                val more = ChannelTabInfo.getMoreItems(yt, handler, page)
                PagedResult(
                    items = more.items
                        .filterNot { it is StreamInfoItem && (it.isShortFormContent || it.url.contains("/shorts/")) }
                        .mapNotNull { it.toSearchResultItem() },
                    nextPage = more.nextPage,
                    handlerUrl = handler.url
                )
            }
        }
    }

    suspend fun fetchPlaylistDetails(
        playlistUrl: String,
        page: Page? = null
    ): Result<PlaylistPageData> = withContext(Dispatchers.IO) {
        runCatchingLogged("Playlist:$playlistUrl") {
            ensureInitialized()
            val yt = ServiceList.YouTube
            if (page == null) {
                val info = PlaylistInfo.getInfo(yt, playlistUrl)
                val summary = PlaylistSummary(
                    id = info.id ?: playlistUrl,
                    url = info.url ?: playlistUrl,
                    title = info.name ?: "Playlist",
                    uploaderName = info.uploaderName ?: "",
                    thumbnailUrl = info.thumbnails.bestUrl(),
                    streamCount = info.streamCount,
                    isLocal = false
                )
                PlaylistPageData(
                    summary = summary,
                    items = info.relatedItems.filterIsInstance<StreamInfoItem>().map { it.toVideoItem() },
                    nextPage = info.nextPage
                )
            } else {
                val more = PlaylistInfo.getMoreItems(yt, playlistUrl, page)
                PlaylistPageData(
                    summary = PlaylistSummary(id = playlistUrl, url = playlistUrl, title = "Playlist"),
                    items = more.items.filterIsInstance<StreamInfoItem>().map { it.toVideoItem() },
                    nextPage = more.nextPage
                )
            }
        }
    }

    suspend fun fetchComments(
        videoUrl: String,
        page: Page? = null
    ): Result<PagedResult<CommentItem>> = withContext(Dispatchers.IO) {
        runCatchingLogged("Comments:$videoUrl") {
            ensureInitialized()
            val yt = ServiceList.YouTube
            val url = normalizeVideoUrl(videoUrl)
            if (page == null) {
                val info = CommentsInfo.getInfo(yt, url)
                PagedResult(
                    items = info.relatedItems.map { it.toCommentItem() },
                    nextPage = info.nextPage,
                    handlerUrl = url
                )
            } else {
                val more = CommentsInfo.getMoreItems(yt, url, page)
                PagedResult(
                    items = more.items.map { it.toCommentItem() },
                    nextPage = more.nextPage,
                    handlerUrl = url
                )
            }
        }
    }

    private suspend fun <T> runCatchingLogged(tag: String, block: suspend () -> T): Result<T> {
        return try {
            Result.success(block())
        } catch (t: Throwable) {
            runCatching {
                errorLogDao.insert(
                    ErrorLogEntity(
                        tag = tag,
                        message = t.message ?: t.javaClass.simpleName,
                        details = t.stackTraceToString().take(2000)
                    )
                )
                errorLogDao.trimOld()
            }
            Result.failure(t)
        }
    }

    companion object {
        fun normalizeVideoUrl(urlOrId: String): String {
            return if (urlOrId.startsWith("http")) {
                urlOrId
            } else {
                "https://www.youtube.com/watch?v=$urlOrId"
            }
        }

        fun extractVideoId(urlOrId: String): String {
            if (!urlOrId.startsWith("http")) return urlOrId
            val uri = runCatching { Uri.parse(urlOrId) }.getOrNull() ?: return urlOrId
            uri.getQueryParameter("v")?.let { return it }
            val segments = uri.pathSegments
            val shortsIdx = segments.indexOf("shorts")
            if (shortsIdx >= 0 && shortsIdx + 1 < segments.size) {
                return segments[shortsIdx + 1]
            }
            return segments.lastOrNull() ?: urlOrId
        }

        fun extractChannelId(channelUrl: String?): String {
            if (channelUrl.isNullOrBlank()) return ""
            return runCatching {
                Uri.parse(channelUrl).pathSegments.lastOrNull().orEmpty()
            }.getOrDefault(channelUrl)
        }
    }
}

private fun List<Image>?.bestUrl(): String {
    if (this.isNullOrEmpty()) return ""
    return maxByOrNull { it.width * it.height }?.url.orEmpty()
}

private fun StreamInfoItem.toVideoItem(): VideoItem {
    val videoId = YouTubeRepository.extractVideoId(url)
    return VideoItem(
        videoId = videoId,
        url = url,
        title = name ?: "",
        channelName = uploaderName ?: "Unknown",
        channelId = YouTubeRepository.extractChannelId(uploaderUrl),
        channelUrl = uploaderUrl.orEmpty(),
        channelAvatarUrl = uploaderAvatars.bestUrl(),
        thumbnailUrl = thumbnails.bestUrl(),
        durationSeconds = duration,
        viewCount = viewCount,
        uploadDateText = textualUploadDate.orEmpty(),
        isLive = streamType.name.contains("LIVE", ignoreCase = true),
        isShorts = isShortFormContent
    )
}

private fun InfoItem.toSearchResultItem(): SearchResultItem? {
    return when (this) {
        is StreamInfoItem -> SearchResultItem.Video(toVideoItem())
        is ChannelInfoItem -> SearchResultItem.Channel(
            ChannelSummary(
                channelId = YouTubeRepository.extractChannelId(url),
                url = url,
                name = name ?: "Channel",
                avatarUrl = thumbnails.bestUrl(),
                subscriberCount = subscriberCount,
                description = description.orEmpty(),
                isVerified = isVerified
            )
        )
        is PlaylistInfoItem -> SearchResultItem.Playlist(
            PlaylistSummary(
                id = url,
                url = url,
                title = name ?: "Playlist",
                uploaderName = uploaderName.orEmpty(),
                thumbnailUrl = thumbnails.bestUrl(),
                streamCount = streamCount,
                isLocal = false
            )
        )
        else -> null
    }
}

private fun VideoStream.toVideoStreamOption(isVideoOnly: Boolean): VideoStreamOption? {
    val urlStr = content ?: return null
    val res = resolution.orEmpty()
    val parsedHeight = res.filter { it.isDigit() }.toIntOrNull() ?: 0
    val formatObj = format
    return VideoStreamOption(
        id = itag.toString(),
        url = urlStr,
        resolution = res.ifBlank { if (parsedHeight > 0) "${parsedHeight}p" else "Unknown" },
        height = parsedHeight,
        fps = fps,
        codecLabel = codec.orEmpty().ifBlank { formatObj?.name ?: "H.264" },
        mimeType = formatObj?.mimeType ?: "video/mp4",
        formatName = formatObj?.name ?: "MP4",
        bitrate = bitrate,
        isVideoOnly = isVideoOnly,
        contentLength = itagItem?.contentLength ?: -1L
    )
}

private fun AudioStream.toAudioStreamOption(): AudioStreamOption? {
    val urlStr = content ?: return null
    val formatObj = format
    return AudioStreamOption(
        id = itag.toString(),
        url = urlStr,
        codecLabel = codec.orEmpty().ifBlank { formatObj?.name ?: "AAC" },
        formatName = formatObj?.name ?: "M4A",
        bitrate = averageBitrate,
        languageCode = audioLocale?.language,
        trackName = audioTrackName,
        contentLength = itagItem?.contentLength ?: -1L
    )
}

private fun SubtitlesStream.toSubtitleOption(): SubtitleOption? {
    val urlStr = content ?: return null
    return SubtitleOption(
        url = urlStr,
        languageCode = languageTag ?: "en",
        displayName = displayLanguageName ?: languageTag ?: "Subtitles",
        isAutoGenerated = isAutoGenerated,
        mimeType = format?.mimeType ?: "text/vtt"
    )
}

private fun CommentsInfoItem.toCommentItem(): CommentItem {
    return CommentItem(
        id = commentId ?: "${uploaderName}_${commentText?.content?.hashCode()}",
        authorName = uploaderName ?: "User",
        authorAvatarUrl = uploaderAvatars.bestUrl(),
        text = commentText?.content ?: "",
        publishedText = textualUploadDate ?: "",
        likeCount = likeCount,
        replyCount = replyCount,
        isHearted = isHeartedByUploader
    )
}
