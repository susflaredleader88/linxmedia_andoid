package com.eduard.linxmedia

import android.content.pm.ActivityInfo
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class MediaEntry(
    val title: String,
    val id: String,
    val type: String, // "anime", "yt", "proxy"
    val extra: String = ""
)

class MainActivity : AppCompatActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var statusText: TextView
    private lateinit var searchInput: EditText
    private lateinit var tabLayout: TabLayout
    private lateinit var resultsList: ListView
    private lateinit var btnPrevEp: Button
    private lateinit var btnNextEp: Button
    private lateinit var btnAudioOnly: Button
    private lateinit var btnFull: Button

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var activeProxy: Proxy? = null
    private var activeProxyLabel = "Напрямую"

    private val animeItems = mutableListOf<MediaEntry>()
    private val trackItems = mutableListOf<MediaEntry>()
    private val remixItems = mutableListOf<MediaEntry>()
    private val proxyItems = mutableListOf<MediaEntry>()

    private var currentTab = 0
    private var audioOnly = false
    private var isFullscreen = false

    private var kodikAid = ""
    private var kodikDub = ""
    private var kodikEp = 1

    private val linservHost = "linserv.lxri." + "org"
    private val invidiousMirrors = listOf(
        "https://inv.nadeko." + "net/api/v1",
        "https://invidious.nerdvpn." + "de/api/v1"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        playerView = findViewById(R.id.playerView)
        statusText = findViewById(R.id.statusText)
        searchInput = findViewById(R.id.searchInput)
        tabLayout = findViewById(R.id.tabLayout)
        resultsList = findViewById(R.id.resultsList)
        btnPrevEp = findViewById(R.id.btnPrevEp)
        btnNextEp = findViewById(R.id.btnNextEp)
        btnAudioOnly = findViewById(R.id.btnAudioOnly)
        btnFull = findViewById(R.id.btnFull)

        player = ExoPlayer.Builder(this).build()
        playerView.player = player

        listOf("Аниме (Kodik)", "Треки и Клипы", "Ремиксы", "Прокси-сканер").forEach {
            tabLayout.addTab(tabLayout.newTab().setText(it))
        }

        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                currentTab = tab.position
                refreshList()
                if (currentTab == 3 && proxyItems.isEmpty()) {
                    scanProxies()
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {
                if (tab.position == 3) scanProxies()
            }
        })

        findViewById<Button>(R.id.btnSearch).setOnClickListener { performSearch() }
        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                performSearch()
                true
            } else false
        }

        btnPrevEp.setOnClickListener { if (kodikEp > 1) { kodikEp--; playKodikEpisode() } }
        btnNextEp.setOnClickListener { kodikEp++; playKodikEpisode() }

        btnAudioOnly.setOnClickListener {
            audioOnly = !audioOnly
            btnAudioOnly.text = if (audioOnly) "Только звук" else "Видео"
            playerView.visibility = if (audioOnly) View.GONE else View.VISIBLE
        }

        btnFull.setOnClickListener {
            isFullscreen = !isFullscreen
            requestedOrientation = if (isFullscreen) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            val lp = playerView.layoutParams
            lp.height = if (isFullscreen) LinearLayout.LayoutParams.MATCH_PARENT else (220 * resources.displayMetrics.density).toInt()
            playerView.layoutParams = lp
        }

        resultsList.setOnItemClickListener { _, _, pos, _ ->
            val list = getCurrentList()
            if (pos in list.indices) handleItemClick(list[pos])
        }
    }

    private fun buildClient(useProxy: Boolean): OkHttpClient {
        val b = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
        if (useProxy && activeProxy != null) b.proxy(activeProxy)
        return b.build()
    }

    private fun getCurrentList(): List<MediaEntry> = when (currentTab) {
        0 -> animeItems
        1 -> trackItems
        2 -> remixItems
        else -> proxyItems
    }

    private fun refreshList() {
        val titles = getCurrentList().map { it.title }
        resultsList.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, titles)
    }

    private fun performSearch() {
        val q = searchInput.text.toString().trim()
        if (q.isEmpty()) return
        statusText.text = "Поиск «$q»..."

        scope.launch {
            val isId = q.all { it.isDigit() } && q.length in 1..7
            val foundAnime = withContext(Dispatchers.IO) { queryShikimori(q, isId) }
            animeItems.clear()
            animeItems.addAll(foundAnime)

            if (!isId) {
                val foundTracks = withContext(Dispatchers.IO) { queryInvidious(q) }
                val foundRemixes = withContext(Dispatchers.IO) { queryInvidious("$q remix") }
                trackItems.clear(); trackItems.addAll(foundTracks)
                remixItems.clear(); remixItems.addAll(foundRemixes)
            }

            refreshList()
            statusText.text = "Найдено: Аниме (${animeItems.size}), Треки (${trackItems.size}), Ремиксы (${remixItems.size})"
        }
    }

    private fun queryShikimori(q: String, isId: Boolean): List<MediaEntry> {
        val client = buildClient(true)
        val enc = URLEncoder.encode(q, "UTF-8")
        for (dom in listOf("https://shikimori." + "io", "https://shikimori." + "one")) {
            try {
                val url = if (isId) "$dom/api/animes/$q" else "$dom/api/animes?search=$enc&limit=15"
                val req = Request.Builder().url(url).header("User-Agent", "LinxMediaAndroid/1.0").build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string() ?: return@use
                        val res = mutableListOf<MediaEntry>()
                        val arr = if (isId) JSONArray().put(JSONObject(body)) else JSONArray(body)
                        for (i in 0 until arr.length()) {
                            val obj = arr.getJSONObject(i)
                            val id = obj.optInt("id", 0)
                            if (id == 0) continue
                            val ru = obj.optString("russian", "")
                            val en = obj.optString("name", "")
                            val title = if (ru.isNotEmpty() && en.isNotEmpty()) "$ru / $en" else (ru + en)
                            res.add(MediaEntry("[ID: $id] $title", id.toString(), "anime"))
                        }
                        if (res.isNotEmpty()) return res
                    }
                }
            } catch (_: Exception) {}
        }
        return if (isId) listOf(MediaEntry("[ID: $q] Открыть в Kodik (linserv)", q, "anime")) else emptyList()
    }

    private fun queryInvidious(q: String): List<MediaEntry> {
        val client = buildClient(true)
        val enc = URLEncoder.encode(q, "UTF-8")
        for (base in invidiousMirrors) {
            try {
                val req = Request.Builder().url("$base/search?q=$enc&type=video").build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val arr = JSONArray(resp.body?.string() ?: "[]")
                        val res = mutableListOf<MediaEntry>()
                        for (i in 0 until minOf(arr.length(), 15)) {
                            val obj = arr.getJSONObject(i)
                            val vid = obj.optString("videoId", "")
                            if (vid.isEmpty()) continue
                            val title = obj.optString("title", "Без названия")
                            val author = obj.optString("author", "")
                            res.add(MediaEntry("$title — $author", vid, "yt", base))
                        }
                        if (res.isNotEmpty()) return res
                    }
                }
            } catch (_: Exception) {}
        }
        return emptyList()
    }

    private fun handleItemClick(item: MediaEntry) {
        when (item.type) {
            "anime" -> openAnimeDubs(item.id)
            "yt" -> playYoutubeStream(item.id, item.title, item.extra)
            "proxy" -> {
                if (item.id == "DIRECT") {
                    activeProxy = null
                    activeProxyLabel = "Напрямую"
                } else {
                    val parts = item.id.split(":")
                    val type = if (item.extra == "SOCKS") Proxy.Type.SOCKS else Proxy.Type.HTTP
                    activeProxy = Proxy(type, InetSocketAddress(parts[0], parts[1].toInt()))
                    activeProxyLabel = "${item.extra} ${item.id}"
                }
                statusText.text = "Прокси подключён: $activeProxyLabel"
            }
        }
    }

    private fun openAnimeDubs(aid: String) {
        statusText.text = "Загружаем озвучки с linserv (ID: $aid)..."
        scope.launch {
            val html = withContext(Dispatchers.IO) {
                try {
                    val req = Request.Builder().url("http://$linservHost:5000/download/sh/$aid/").build()
                    buildClient(false).newCall(req).execute().body?.string() ?: ""
                } catch (_: Exception) { "" }
            }
            val regex = Regex("""([0-9]+:[0-9]+-[0-9]+)/[^>]+>([^<]+)<""")
            val seen = mutableSetOf<String>()
            val dubs = mutableListOf<Pair<String, String>>()
            for (m in regex.findAll(html)) {
                val code = m.groupValues[1]
                val name = m.groupValues[2].trim()
                if (!name.lowercase().contains("смотреть") && seen.add(code)) dubs.add(name to code)
            }
            if (dubs.isEmpty()) { statusText.text = "Озвучки для ID $aid не найдены"; return@launch }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Выберите озвучку (ID: $aid)")
                .setItems(dubs.map { it.first }.toTypedArray()) { _, idx ->
                    kodikAid = aid; kodikDub = dubs[idx].second; askEpisodeNumber()
                }.show()
        }
    }

    private fun askEpisodeNumber() {
        val input = EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; setText("1") }
        AlertDialog.Builder(this).setTitle("Номер серии").setView(input)
            .setPositiveButton("Смотреть") { _, _ ->
                kodikEp = input.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: 1
                playKodikEpisode()
            }.show()
    }

    private fun playKodikEpisode() {
        statusText.text = "Подключаем серию $kodikEp (ID: $kodikAid)..."
        scope.launch {
            val stream = withContext(Dispatchers.IO) {
                try {
                    val url = "http://$linservHost:5000/download/sh/$kodikAid/$kodikDub/watch-$kodikEp/"
                    val html = buildClient(false).newCall(Request.Builder().url(url).build()).execute().body?.string() ?: ""
                    html.replace("'", "\"").split("\"").firstOrNull { it.contains(".mp4") || it.contains(".m3u8") } ?: ""
                } catch (_: Exception) { "" }
            }
            if (stream.isEmpty()) { statusText.text = "Серия $kodikEp не найдена"; return@launch }
            val finalUrl = if (stream.startsWith("//")) "https:$stream" else stream
            btnPrevEp.visibility = View.VISIBLE; btnNextEp.visibility = View.VISIBLE
            statusText.text = "Аниме (Kodik) — Серия $kodikEp [720p]"
            player.setMediaItem(MediaItem.fromUri(finalUrl)); player.prepare(); player.play()
        }
    }

    private fun playYoutubeStream(vid: String, title: String, mirror: String) {
        statusText.text = "Получаем поток: $title..."
        scope.launch {
            val streamUrl = withContext(Dispatchers.IO) {
                for (base in listOf(mirror) + invidiousMirrors) {
                    try {
                        val req = Request.Builder().url("$base/videos/$vid").build()
                        buildClient(true).newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val obj = JSONObject(resp.body?.string() ?: "{}")
                                val formats = obj.optJSONArray("formatStreams") ?: JSONArray()
                                if (formats.length() > 0) return@withContext formats.getJSONObject(formats.length() - 1).optString("url", "")
                            }
                        }
                    } catch (_: Exception) {}
                }
                ""
            }
            if (streamUrl.isEmpty()) { statusText.text = "Включите прокси во вкладке «Прокси-сканер»"; return@launch }
            btnPrevEp.visibility = View.GONE; btnNextEp.visibility = View.GONE
            statusText.text = "Играет: $title"
            player.setMediaItem(MediaItem.fromUri(streamUrl)); player.prepare(); player.play()
        }
    }

    private fun scanProxies() {
        statusText.text = "Сканируем рабочие SOCKS5/HTTP прокси..."
        proxyItems.clear()
        proxyItems.add(MediaEntry("Без прокси (Напрямую / VPN)", "DIRECT", "proxy", "DIRECT"))
        refreshList()
        scope.launch(Dispatchers.IO) {
            val sources = listOf(
                "SOCKS" to ("https://raw.githubusercontent." + "com/TheSpeedX/PROXY-List/master/socks5.txt"),
                "HTTP" to ("https://raw.githubusercontent." + "com/TheSpeedX/PROXY-List/master/http.txt")
            )
            val candidates = mutableListOf<Pair<String, String>>()
            val baseClient = OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).build()
            for ((proto, src) in sources) {
                try {
                    val body = baseClient.newCall(Request.Builder().url(src).build()).execute().body?.string() ?: ""
                    body.lines().map { it.trim() }.filter { it.contains(":") }.take(60).forEach { candidates.add(proto to it) }
                } catch (_: Exception) {}
            }
            for ((proto, addr) in candidates) {
                launch {
                    val parts = addr.split(":")
                    if (parts.size != 2) return@launch
                    val port = parts[1].toIntOrNull() ?: return@launch
                    val pType = if (proto == "SOCKS") Proxy.Type.SOCKS else Proxy.Type.HTTP
                    val proxy = Proxy(pType, InetSocketAddress(parts[0], port))
                    val testClient = OkHttpClient.Builder().proxy(proxy).connectTimeout(2500, TimeUnit.MILLISECONDS).readTimeout(2500, TimeUnit.MILLISECONDS).build()
                    val t0 = System.currentTimeMillis()
                    try {
                        val req = Request.Builder().url("https://www.google." + "com/generate_204").build()
                        testClient.newCall(req).execute().use { r ->
                            if (r.code == 204 || r.code == 200) {
                                val ping = System.currentTimeMillis() - t0
                                withContext(Dispatchers.Main) {
                                    proxyItems.add(MediaEntry("[$proto] $addr — ${ping} мс (HTTPS OK)", addr, "proxy", proto))
                                    refreshList()
                                    statusText.text = "Найдено рабочих прокси: ${proxyItems.size - 1}"
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (isFullscreen) {
            btnFull.performClick()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() { super.onDestroy(); scope.cancel(); player.release() }
}
