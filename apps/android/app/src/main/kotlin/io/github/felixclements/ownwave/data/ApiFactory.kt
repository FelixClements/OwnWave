package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.apis.AdminApi
import io.github.felixclements.ownwave.api.apis.AuthApi
import io.github.felixclements.ownwave.api.apis.GenresApi
import io.github.felixclements.ownwave.api.apis.LibraryApi
import io.github.felixclements.ownwave.api.apis.PersonalPlaylistsApi
import io.github.felixclements.ownwave.api.apis.PlaybackApi
import io.github.felixclements.ownwave.api.apis.PlaylistsApi
import io.github.felixclements.ownwave.api.apis.StationsApi
import io.github.felixclements.ownwave.api.apis.YourMusicApi
import io.github.felixclements.ownwave.api.infrastructure.Serializer
import io.github.felixclements.ownwave.api.models.CreateInviteRequest
import io.github.felixclements.ownwave.api.models.FeedbackRequest
import io.github.felixclements.ownwave.api.models.StartScanRequest
import io.github.felixclements.ownwave.auth.SentBy
import io.github.felixclements.ownwave.auth.Session
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.serializer
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import retrofit2.Converter
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.HTTP
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.converter.scalars.ScalarsConverterFactory
import java.lang.reflect.Type
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Builds the generated Retrofit APIs for one server, sharing the app's OkHttp client. */
class ApiFactory(private val client: OkHttpClient) {

    class Apis(
        val auth: AuthApi,
        val stations: StationsApi,
        /** For a request that must not be sent twice. */
        val stationsOnce: StationsApi,
        val playback: PlaybackApi,
        val feedback: FeedbackApi,
        val library: LibraryApi,
        val playlists: PlaylistsApi,
        val personalPlaylists: PersonalPlaylistsApi,
        val yourMusic: YourMusicApi,
        val genres: GenresApi,
        val admin: AdminApi,
        val untyped: UntypedApi,
    )

    /**
     * Calls the generated client cannot make. Retrofit refuses `@Body` on `@DELETE`, so the generated
     * `PlaybackApi.deleteFeedback` always throws; the spec's DELETE needs the body to say like or ban.
     */
    interface FeedbackApi {
        @HTTP(method = "DELETE", path = "api/tracks/{id}/feedback", hasBody = true)
        suspend fun deleteFeedback(@Path("id") id: UUID, @Body feedbackRequest: FeedbackRequest): Response<Unit>
    }

    /**
     * Endpoints the spec types as plain objects (the analytics service owns their shape). The generated
     * client returns `Any` for them, which kotlinx.serialization cannot read; these return raw JSON.
     */
    interface UntypedApi {
        @GET("api/admin/health")
        suspend fun health(): Response<JsonElement>

        @GET("api/admin/scans")
        suspend fun scans(@Query("limit") limit: Int = 10): Response<JsonElement>

        @POST("api/admin/scan")
        suspend fun startScan(@Body body: StartScanRequest): Response<JsonElement>

        @GET("api/admin/genres/report")
        suspend fun genreReport(): Response<JsonElement>

        @POST("api/admin/rebuild-genres")
        suspend fun refreshGenres(): Response<JsonElement>

        @POST("api/admin/invites")
        suspend fun createInvite(@Body body: CreateInviteRequest): Response<JsonElement>
    }

    /**
     * OkHttp sends a request again when its connection breaks, also when the server has it already. For a
     * song that is added a second time or a new playlist that is one too many, and an "on" that comes
     * again after an "off" undoes it. A body that can be sent once is not sent again, not even an empty
     * one.
     */
    private val sendsOnce = client.newBuilder().addInterceptor { chain ->
        val request = chain.request()
        val body = request.body ?: ByteArray(0).toRequestBody()
        chain.proceed(if (request.method == "GET") request else request.newBuilder().method(request.method, SentOnce(body)).build())
    }.build()

    private class SentOnce(private val body: RequestBody) : RequestBody() {
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        override fun isOneShot() = true
    }

    /** What the outbox sends for one session, one request at a time: [by] tells about the last one. */
    class Reports(val by: SentBy, val playback: PlaybackApi, val feedback: FeedbackApi, val stations: StationsApi)

    private val reportsClient = sendsOnce.newBuilder()
        // One that hangs would hold back all others.
        .callTimeout(30, TimeUnit.SECONDS)
        // Only here there is a connection to the server.
        .addNetworkInterceptor { chain ->
            chain.request().tag(SentBy::class.java)?.reached = true
            chain.proceed(chain.request())
        }
        .build()

    @Volatile private var lastReports: Reports? = null

    /** The outbox sends again by itself, so nothing here is sent twice, also not by OkHttp after a 408. */
    fun reports(session: Session): Reports {
        lastReports?.let { if (it.by.session == session) return it }
        val by = SentBy(session)
        val retrofit = retrofit(by)
        return Reports(
            by,
            playback = retrofit.create(PlaybackApi::class.java),
            feedback = retrofit.create(FeedbackApi::class.java),
            stations = retrofit.create(StationsApi::class.java),
        ).also { lastReports = it }
    }

    /** What the downloads ask, each with the token of one session or not at all. Nothing is sent twice. */
    class OfSession internal constructor(retrofit: Retrofit) {
        val playback: PlaybackApi = retrofit.create(PlaybackApi::class.java)
        val stations: StationsApi = retrofit.create(StationsApi::class.java)
        val library: LibraryApi = retrofit.create(LibraryApi::class.java)
        val playlists: PlaylistsApi = retrofit.create(PlaylistsApi::class.java)
        val personalPlaylists: PersonalPlaylistsApi = retrofit.create(PersonalPlaylistsApi::class.java)
    }

    fun ofSession(session: Session) = OfSession(retrofit(SentBy(session)))

    private fun retrofit(by: SentBy) = retrofit(by.session.server)
        .callFactory { reportsClient.newCall(it.newBuilder().tag(SentBy::class.java, by).build()) }.build()

    private fun retrofit(server: HttpUrl) = Retrofit.Builder()
        .baseUrl(server)
        .addConverterFactory(EnumQueryConverter)
        .addConverterFactory(ScalarsConverterFactory.create())
        .addConverterFactory(Serializer.kotlinxSerializationJson.asConverterFactory("application/json".toMediaType()))

    @Volatile private var cached: Pair<HttpUrl, Apis>? = null

    fun forServer(server: HttpUrl): Apis {
        cached?.let { (url, apis) -> if (url == server) return apis }
        val retrofit = retrofit(server).client(client).build()
        val once = retrofit.newBuilder().client(sendsOnce).build()
        return Apis(
            auth = retrofit.create(AuthApi::class.java),
            stations = retrofit.create(StationsApi::class.java),
            stationsOnce = once.create(StationsApi::class.java),
            playback = retrofit.create(PlaybackApi::class.java),
            feedback = retrofit.create(FeedbackApi::class.java),
            library = retrofit.create(LibraryApi::class.java),
            playlists = retrofit.create(PlaylistsApi::class.java),
            personalPlaylists = once.create(PersonalPlaylistsApi::class.java),
            yourMusic = once.create(YourMusicApi::class.java),
            genres = retrofit.create(GenresApi::class.java),
            admin = retrofit.create(AdminApi::class.java),
            untyped = retrofit.create(UntypedApi::class.java),
        ).also { cached = server to it }
    }

    /**
     * Enums in a URL, by the name the API has for them. Retrofit would send Kotlin's name (`LIKE` for
     * `like`), which the server refuses.
     */
    private object EnumQueryConverter : Converter.Factory() {
        override fun stringConverter(type: Type, annotations: Array<out Annotation>, retrofit: Retrofit): Converter<*, String>? {
            if (type !is Class<*> || !type.isEnum) return null
            val names = serializer(type).descriptor
            return Converter<Enum<*>, String> { names.getElementName(it.ordinal) }
        }
    }
}
