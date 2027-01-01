import dev.inmo.kslog.common.KSLog
import dev.inmo.kslog.common.warning
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/**
 * The public place at a coordinate, from the place describer (`PLACE_URL`, a small
 * headless-claude service over OpenStreetMap data; OpenCage named places poorly).
 * The post's text and photos go along so the describer can pick the place the post is about.
 * So do the last posts and the places they got: a series of posts usually comes from one venue.
 * Answers are cached per geohash-7 cell, post text and recent places, empty ones too; posts with photos skip the cache.
 */
object PlaceService {
    @Serializable
    private data class Request(
        val lat: Double,
        val lon: Double,
        val acc: Int? = null,
        val text: String? = null,
        val recent: List<RecentPost>? = null,
    )

    /** An earlier post, as seen from the new one. */
    @Serializable
    data class RecentPost(
        val text: String,
        val place: String,
        @SerialName("minutes_ago") val minutesAgo: Long,
        @SerialName("distance_m") val distanceM: Int,
    )

    @Serializable
    private data class Response(val place: String = "", val street: Boolean = false)

    /** The line for a place; a [street] is long, so its name alone does not say where on it he is. */
    data class Place(val name: String, val street: Boolean)

    /** A place the post names: [text] as written there, [query] for a map search. */
    @Serializable
    data class Mention(val text: String, val query: String)

    @Serializable
    private data class MentionsRequest(val text: String, val locality: String? = null, val country: String? = null)

    @Serializable
    private data class MentionsResponse(val mentions: List<Mention> = emptyList())

    private val url: String? = System.getenv("PLACE_URL")?.trimEnd('/')?.ifBlank { null }
    private val cache = ConcurrentHashMap<String, Place>()

    private val client = HttpClient(CIO) {
        install(HttpTimeout) { connectTimeoutMillis = 5_000; requestTimeoutMillis = 70_000 }
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        expectSuccess = false
    }

    /** The places the post's own words name; empty when there is no service or anything fails. */
    suspend fun mentions(text: String, locality: String, country: String): List<Mention> {
        val base = url ?: return emptyList()
        if (text.isBlank()) return emptyList()
        return runCatching {
            val response = client.post("$base/mentions") {
                contentType(ContentType.Application.Json)
                setBody(MentionsRequest(text, locality.ifBlank { null }, country.ifBlank { null }))
            }
            check(response.status.isSuccess()) { "${response.status}: ${response.bodyAsText().take(200)}" }
            response.body<MentionsResponse>().mentions
        }.onFailure { KSLog.warning("Place mentions failed: ${it.message}") }.getOrDefault(emptyList())
    }

    /** The place's one-line description, or null: no service, no answer, or not a public place. */
    suspend fun describe(
        ghash: String,
        lat: Double,
        lon: Double,
        acc: Int?,
        text: String = "",
        photos: (suspend () -> List<ByteArray>)? = null,
        recent: List<RecentPost> = emptyList(),
    ): Place? {
        val base = url ?: return null
        val key = "$ghash|${text.hashCode()}|${recent.map { it.place }}"
        if (photos == null) cache[key]?.let { return it.takeIf { p -> p.name.isNotEmpty() } }
        val place = runCatching {
            val images = photos?.invoke().orEmpty()
            val postText = text.take(1000)
            // Photos go as multipart files; without them a plain JSON body is enough.
            val response = if (images.isEmpty()) {
                client.post("$base/place") {
                    contentType(ContentType.Application.Json)
                    setBody(Request(lat, lon, acc, postText.ifBlank { null }, recent.ifEmpty { null }))
                }
            } else {
                client.submitFormWithBinaryData("$base/place", formData {
                    append("lat", lat.toString())
                    append("lon", lon.toString())
                    acc?.let { append("acc", it.toString()) }
                    if (postText.isNotBlank()) append("text", postText)
                    if (recent.isNotEmpty()) append("recent", Json.encodeToString(recent))
                    images.forEachIndexed { i, bytes ->
                        append("image", bytes, Headers.build {
                            append(HttpHeaders.ContentType, "image/jpeg")
                            append(HttpHeaders.ContentDisposition, "filename=\"photo$i.jpg\"")
                        })
                    }
                })
            }
            check(response.status.isSuccess()) { "${response.status}: ${response.bodyAsText().take(200)}" }
            response.body<Response>().let { Place(it.place.trim(), it.street) }
        }.onFailure { KSLog.warning("Place describer failed for $ghash: ${it.message}") }.getOrNull() ?: return null
        if (photos == null) cache[key] = place
        return place.takeIf { it.name.isNotEmpty() }
    }
}
