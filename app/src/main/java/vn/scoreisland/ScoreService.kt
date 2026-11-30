package vn.scoreisland

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Build
import android.os.IBinder
import android.view.View
import android.widget.RemoteViews
import com.caverock.androidsvg.SVG
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private data class Team(val id: Int, val tla: String, val crest: String?)
private data class Match(
    val id: Int, val league: String, val home: Team, val away: Team,
    val hs: Int, val aws: Int, val status: String, val minute: String?, val utc: String
) {
    val live get() = status == "IN_PLAY" || status == "PAUSED"
}

private fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k)

class ScoreService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null
    private var lastCode = 0
    private val logos = HashMap<String, Bitmap>()

    private var curId = -1
    private var pH = 0
    private var pA = 0
    private var pStatus = ""
    private var lastGoal: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_LIVE, "Tỉ số trực tiếp", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_ALERT, "Bàn thắng và sự kiện", NotificationManager.IMPORTANCE_HIGH))
        startForeground(ID_LIVE, ongoing("Đang tải tỉ số…", "", null), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (!running) {
            running = true
            worker = Thread {
                while (running) {
                    val wait = try { poll() } catch (e: InterruptedException) { break }
                    catch (e: Exception) { updateOngoing("Lỗi mạng", e.message ?: "", null); 60_000L }
                    try { Thread.sleep(wait) } catch (e: InterruptedException) { break }
                }
            }.also { it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        super.onDestroy()
    }

    private fun get(url: String, key: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("X-Auth-Token", key)
        c.connectTimeout = 10_000
        c.readTimeout = 10_000
        lastCode = c.responseCode
        return if (lastCode == 200) c.inputStream.bufferedReader().use { it.readText() } else null
    }

    private fun parseTeam(o: JSONObject) = Team(
        o.optInt("id"),
        o.str("tla").ifEmpty { o.str("shortName") },
        o.str("crest").ifEmpty { null }
    )

    private fun parseMatch(m: JSONObject): Match {
        val ft = m.getJSONObject("score").getJSONObject("fullTime")
        val min = if (m.isNull("minute") || !m.has("minute")) null else "${m.getInt("minute")}'"
        return Match(
            m.getInt("id"), m.getJSONObject("competition").str("name"),
            parseTeam(m.getJSONObject("homeTeam")), parseTeam(m.getJSONObject("awayTeam")),
            if (ft.isNull("home")) 0 else ft.getInt("home"),
            if (ft.isNull("away")) 0 else ft.getInt("away"),
            m.getString("status"), min, m.getString("utcDate")
        )
    }

    private fun poll(): Long {
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val key = prefs.getString("key", "") ?: ""
        val team = prefs.getString("team", "81") ?: "81"
        val body = get(
            "https://api.football-data.org/v4/teams/$team/matches?status=IN_PLAY,PAUSED,TIMED,SCHEDULED&limit=1", key
        )
        if (body == null) {
            updateOngoing("Lỗi API ($lastCode)", "Kiểm tra API key và ID đội", null)
            return 60_000
        }
        val arr = JSONObject(body).getJSONArray("matches")
        if (arr.length() == 0) {
            updateOngoing("Không có trận sắp tới", "", null)
            return 30 * 60_000L
        }
        val m = parseMatch(arr.getJSONObject(0))

        var alert = false
        if (m.id != curId) {
            curId = m.id; lastGoal = null
        } else if (m.live) {
            if (m.hs > pH || m.aws > pA) {
                lastGoal = goalText(m, key); alert = true
            } else if (pStatus != "IN_PLAY" && pStatus != "PAUSED") {
                alert = true
            } else if (m.status == "PAUSED" && pStatus == "IN_PLAY") {
                alert = true
            }
        }
        pH = m.hs; pA = m.aws; pStatus = m.status

        if (m.live) {
            updateOngoing("${m.home.tla} ${m.hs} – ${m.aws} ${m.away.tla}", "${m.league} • ${pill(m)}", "${m.hs}-${m.aws}")
            if (alert) popup(m, lastGoal)
            return 30_000
        }
        updateOngoing("${m.home.tla} vs ${m.away.tla}", "${m.league} • ${pill(m)}", null)
        return 5 * 60_000L
    }

    private fun goalText(m: Match, key: String): String {
        val homeScored = m.hs > pH
        val team = if (homeScored) m.home else m.away
        var who = ""
        var minute = ""
        try {
            val body = get("https://api.football-data.org/v4/matches/${m.id}", key)
            val goals = body?.let { JSONObject(it).optJSONArray("goals") }
            if (goals != null && goals.length() > 0) {
                val g = goals.getJSONObject(goals.length() - 1)
                who = g.optJSONObject("scorer")?.str("name") ?: ""
                minute = if (g.isNull("minute")) "" else "${g.getInt("minute")}'"
            }
        } catch (e: Exception) { }
        if (who.isEmpty()) return "BÀN THẮNG!!! ${team.tla} ghi bàn!"
        val before = if (homeScored) pH - pA else pA - pH
        val tail = when (before) {
            0 -> "đưa ${team.tla} vượt lên dẫn trước!"
            -1 -> "gỡ hòa cho ${team.tla}!"
            else -> "ghi bàn cho ${team.tla}!"
        }
        val mm = if (minute.isNotEmpty()) " ($minute)" else ""
        return "BÀN THẮNG!!! $who$mm $tail"
    }

    private fun pill(m: Match): String = when {
        m.status == "PAUSED" -> "HT"
        m.status == "IN_PLAY" -> m.minute ?: "LIVE"
        else -> DateTimeFormatter.ofPattern("dd/MM HH:mm")
            .format(Instant.parse(m.utc).atZone(ZoneId.systemDefault()))
    }

    private fun logo(url: String?): Bitmap? {
        if (url == null) return null
        logos[url]?.let { return it }
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 10_000; c.readTimeout = 10_000
            val bmp: Bitmap? = c.inputStream.use { s ->
                if (url.endsWith(".svg", true)) {
                    val svg = SVG.getFromInputStream(s)
                    svg.documentWidth = 128f
                    svg.documentHeight = 128f
                    val b = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
                    svg.renderToCanvas(Canvas(b))
                    b
                } else {
                    BitmapFactory.decodeStream(s)?.let { Bitmap.createScaledBitmap(it, 128, 128, true) }
                }
            }
            if (bmp != null) logos[url] = bmp
            bmp
        } catch (e: Exception) { null }
    }

    private fun dominant(b: Bitmap?): Int {
        val fallback = Color.rgb(55, 71, 79)
        if (b == null) return fallback
        val counts = HashMap<Int, Int>()
        for (x in 0 until b.width step 4) for (y in 0 until b.height step 4) {
            val p = b.getPixel(x, y)
            if (Color.alpha(p) < 128) continue
            val r = Color.red(p); val g = Color.green(p); val bl = Color.blue(p)
            if (maxOf(r, g, bl) - minOf(r, g, bl) < 40) continue
            val key = ((r shr 5) shl 6) or ((g shr 5) shl 3) or (bl shr 5)
            counts[key] = (counts[key] ?: 0) + 1
        }
        val best = counts.maxByOrNull { it.value }?.key ?: return fallback
        val r = ((best shr 6) and 7) * 32 + 16
        val g = ((best shr 3) and 7) * 32 + 16
        val bl = (best and 7) * 32 + 16
        return Color.rgb((r * 0.7).toInt(), (g * 0.7).toInt(), (bl * 0.7).toInt())
    }

    private fun gradient(c1: Int, c2: Int): Bitmap {
        val w = 600
        val h = 220
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply {
            shader = LinearGradient(0f, 0f, w.toFloat(), h * 0.6f, c1, c2, Shader.TileMode.CLAMP)
        }
        Canvas(bmp).drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        return bmp
    }

    private fun card(m: Match, goal: String?): RemoteViews {
        val v = RemoteViews(packageName, R.layout.notif_score)
        val hl = logo(m.home.crest)
        val al = logo(m.away.crest)
        v.setImageViewBitmap(R.id.bg, gradient(dominant(hl), dominant(al)))
        hl?.let { v.setImageViewBitmap(R.id.homeLogo, it) }
        al?.let { v.setImageViewBitmap(R.id.awayLogo, it) }
        v.setTextViewText(R.id.league, m.league)
        v.setTextViewText(R.id.homeName, m.home.tla)
        v.setTextViewText(R.id.awayName, m.away.tla)
        v.setTextViewText(R.id.homeScore, if (m.live) "${m.hs}" else "–")
        v.setTextViewText(R.id.awayScore, if (m.live) "${m.aws}" else "–")
        if (m.live) {
            v.setTextViewText(R.id.status, pill(m))
            v.setViewVisibility(R.id.sub, View.GONE)
        } else {
            val t = Instant.parse(m.utc).atZone(ZoneId.systemDefault())
            v.setTextViewText(R.id.status, DateTimeFormatter.ofPattern("HH:mm").format(t))
            v.setTextViewText(R.id.sub, DateTimeFormatter.ofPattern("dd/MM").format(t))
            v.setViewVisibility(R.id.sub, View.VISIBLE)
        }
        if (goal != null) {
            v.setTextViewText(R.id.goal, goal)
            v.setViewVisibility(R.id.goal, View.VISIBLE)
        } else {
            v.setViewVisibility(R.id.goal, View.GONE)
        }
        return v
    }

    private fun popup(m: Match, goal: String?) {
        val card = card(m, goal)
        val n = Notification.Builder(this, CH_ALERT)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(card)
            .setCustomBigContentView(card)
            .setCustomHeadsUpContentView(card)
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .setTimeoutAfter(15_000)
            .build()
        getSystemService(NotificationManager::class.java).notify(ID_ALERT, n)
    }

    private fun openApp() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    private fun updateOngoing(title: String, text: String, shortText: String?) {
        getSystemService(NotificationManager::class.java).notify(ID_LIVE, ongoing(title, text, shortText))
    }

    private fun ongoing(title: String, text: String, shortText: String?): Notification {
        val b = Notification.Builder(this, CH_LIVE)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
        if (Build.VERSION.SDK_INT >= 36) {
            b.addExtras(android.os.Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
            if (shortText != null) b.setShortCriticalText(shortText)
        }
        return b.build()
    }

    companion object {
        const val CH_LIVE = "score_live"
        const val CH_ALERT = "score_alert"
        const val ID_LIVE = 1
        const val ID_ALERT = 2
    }
}
