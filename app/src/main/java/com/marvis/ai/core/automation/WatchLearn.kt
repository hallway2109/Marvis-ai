package com.marvis.ai.core.automation

import android.content.Context
import android.view.accessibility.AccessibilityEvent
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import com.marvis.ai.core.RuntimeLog
import com.marvis.ai.device.MarvisAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

@Entity(tableName = "workflows")
data class WorkflowEntity(@PrimaryKey val name: String, val stepsJson: String, val createdAt: Long)

@Dao
interface WorkflowDao {
    @Query("SELECT * FROM workflows ORDER BY createdAt DESC") fun all(): Flow<List<WorkflowEntity>>
    @Query("SELECT name FROM workflows ORDER BY createdAt DESC") suspend fun names(): List<String>
    @Query("SELECT * FROM workflows WHERE name = :n COLLATE NOCASE") suspend fun get(n: String): WorkflowEntity?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(e: WorkflowEntity)
    @Query("DELETE FROM workflows WHERE name = :n COLLATE NOCASE") suspend fun delete(n: String): Int
}

@Database(entities = [WorkflowEntity::class], version = 1, exportSchema = false)
abstract class AutomationDb : RoomDatabase() { abstract fun workflows(): WorkflowDao }

/** One recorded action. Targets are described by id, text, description and bounds so replay survives small layout changes. */
data class ReplayStep(
    val kind: String,            // launch | click | text | scroll_fwd | scroll_back
    val pkg: String, val viewId: String, val text: String, val desc: String,
    val bounds: IntArray, val input: String, val waitMs: Long,
) {
    fun toJson(): JSONObject = JSONObject().put("k", kind).put("p", pkg).put("id", viewId).put("t", text).put("d", desc)
        .put("b", JSONArray(bounds.toList())).put("i", input).put("w", waitMs)

    companion object {
        fun fromJson(o: JSONObject): ReplayStep {
            val b = o.optJSONArray("b")
            return ReplayStep(o.optString("k"), o.optString("p"), o.optString("id"), o.optString("t"), o.optString("d"),
                IntArray(4) { b?.optInt(it) ?: 0 }, o.optString("i"), o.optLong("w", 500))
        }
    }
}

/** What the accessibility callback hands over. Built in microseconds on the main thread, processed on Dispatchers.Default. */
class RawEvent(
    val t: Long, val type: Int, val pkg: String, val viewId: String, val text: String, val desc: String,
    val bounds: IntArray, val password: Boolean, val editable: Boolean, val scrollDy: Int, val scrollDx: Int, val newText: String,
)

/**
 * Watch & Learn: "learn this as morning routine", do the steps once, "stop learning". Marvis stores the UI targets and
 * transitions in a local Room database under that voice name and replays them on command.
 *  - Recording: the accessibility callback only copies a few fields into a channel; all the work happens on Dispatchers.Default.
 *  - Privacy: password fields are never recorded (text is dropped), and Marvis's own screens are ignored.
 *  - Replay: cancellable at any moment (Volume Up + Down panic stop, "stop").
 */
object WatchLearn {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var db: AutomationDb? = null
    private var ownPkg = ""
    private val channel = Channel<RawEvent>(Channel.UNLIMITED)
    private var consumer: Job? = null
    private var replayJob: Job? = null
    private val steps = ArrayList<ReplayStep>()
    private var lastT = 0L
    private var lastPkg = ""
    private var skippedPassword = false
    @Volatile var recording = false; private set
    private var recordingName = ""

    val replaying: Boolean get() = replayJob?.isActive == true

    private fun dao(ctx: Context): WorkflowDao {
        val d = db ?: synchronized(this) {
            db ?: Room.databaseBuilder(ctx.applicationContext, AutomationDb::class.java, "marvis_automation.db")
                .fallbackToDestructiveMigration().build().also { db = it }
        }
        return d.workflows()
    }

    suspend fun names(ctx: Context): List<String> = dao(ctx).names()
    suspend fun exists(ctx: Context, name: String): Boolean = dao(ctx).get(name) != null
    suspend fun delete(ctx: Context, name: String): Boolean = dao(ctx).delete(name) > 0

    // ---------------------------------------------------------------- recording
    fun start(ctx: Context, name: String) {
        ownPkg = ctx.packageName
        synchronized(steps) { steps.clear() }
        lastT = 0; lastPkg = ""; skippedPassword = false
        recordingName = name
        recording = true
        consumer?.cancel()
        consumer = scope.launch { for (e in channel) process(e) }
        RuntimeLog.add("learn", "Recording \"$name\"")
    }

    /** Called from the accessibility service for every relevant event. Cheap: no node walking, no I/O. */
    fun capture(event: AccessibilityEvent) {
        if (!recording) return
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_VIEW_CLICKED && type != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED &&
            type != AccessibilityEvent.TYPE_VIEW_SCROLLED && type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val src = event.source
        val r = android.graphics.Rect()
        src?.getBoundsInScreen(r)
        channel.trySend(RawEvent(
            t = System.currentTimeMillis(), type = type, pkg = event.packageName?.toString().orEmpty(),
            viewId = src?.viewIdResourceName.orEmpty(),
            text = (src?.text ?: event.text.firstOrNull())?.toString().orEmpty().take(80),
            desc = (src?.contentDescription ?: event.contentDescription)?.toString().orEmpty().take(80),
            bounds = intArrayOf(r.left, r.top, r.right, r.bottom),
            password = src?.isPassword == true || event.isPassword, editable = src?.isEditable == true,
            scrollDy = event.scrollDeltaY, scrollDx = event.scrollDeltaX,
            newText = if (type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) event.text.joinToString("").take(500) else "",
        ))
    }

    private fun process(e: RawEvent) {
        if (!recording || e.pkg.isEmpty() || e.pkg == ownPkg || e.pkg.startsWith("com.android.systemui")) return
        val wait = if (lastT == 0L) 800L else (e.t - lastT).coerceIn(250L, 3000L)
        synchronized(steps) {
            if (steps.size >= 200) return
            when (e.type) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ->
                    if (e.pkg != lastPkg) { steps += ReplayStep("launch", e.pkg, "", "", "", e.bounds, "", wait); lastPkg = e.pkg; lastT = e.t }
                AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                    lastPkg = e.pkg
                    steps += ReplayStep("click", e.pkg, e.viewId, e.text, e.desc, e.bounds, "", wait); lastT = e.t
                }
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                    if (e.password) { skippedPassword = true; return }          // passwords are NEVER recorded
                    val last = steps.lastOrNull()
                    if (last != null && last.kind == "text" && last.viewId == e.viewId && last.pkg == e.pkg) {
                        steps[steps.lastIndex] = last.copy(input = e.newText)    // typing: keep only the final text
                    } else steps += ReplayStep("text", e.pkg, e.viewId, e.text, e.desc, e.bounds, e.newText, wait)
                    lastT = e.t
                }
                AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                    val fwd = e.scrollDy > 0 || e.scrollDx > 0
                    val kind = if (fwd) "scroll_fwd" else "scroll_back"
                    val last = steps.lastOrNull()
                    if (last == null || last.kind != kind || e.t - lastT > 600) steps += ReplayStep(kind, e.pkg, "", "", "", e.bounds, "", wait)
                    lastT = e.t
                }
            }
        }
    }

    /** Stops recording and saves. Returns (name, number of steps, skipped a password field?) or null if nothing was recording. */
    suspend fun stop(ctx: Context): Triple<String, Int, Boolean>? {
        if (!recording) return null
        recording = false
        consumer?.cancel()
        while (channel.tryReceive().isSuccess) { /* drain */ }
        val list = synchronized(steps) { steps.toList() }
        val name = recordingName
        val arr = JSONArray().also { a -> list.forEach { a.put(it.toJson()) } }
        dao(ctx).put(WorkflowEntity(name, arr.toString(), System.currentTimeMillis()))
        RuntimeLog.add("learn", "Saved \"$name\" (${list.size} steps)")
        return Triple(name, list.size, skippedPassword)
    }

    fun cancelRecording() { recording = false; consumer?.cancel() }

    // ---------------------------------------------------------------- replay
    /** @return "" on success, otherwise a short reason. Honours cancellation between and inside steps. */
    suspend fun replay(ctx: Context, name: String): String {
        val e = dao(ctx).get(name) ?: return "I don't have a workflow called $name"
        val svc = MarvisAccessibilityService.instance ?: return "Turn on the Accessibility service so I can replay it"
        val list = try {
            JSONArray(e.stepsJson).let { a -> (0 until a.length()).map { ReplayStep.fromJson(a.getJSONObject(it)) } }
        } catch (x: Exception) { return "That workflow is damaged" }
        if (list.isEmpty()) return "That workflow has no steps"

        var reason = ""
        val job = scope.launch {
            RuntimeLog.add("learn", "Replaying \"${e.name}\"")
            for ((i, st) in list.withIndex()) {
                ensureActive()
                delay(st.waitMs.coerceIn(250L, 3000L))
                ensureActive()
                if (st.kind == "launch") {
                    if (MarvisAccessibilityService.currentPackage != st.pkg) {
                        ctx.packageManager.getLaunchIntentForPackage(st.pkg)?.let { Launcher.start(ctx, it) }
                        delay(1500)
                    }
                    continue
                }
                var ok = false
                var tries = 0
                while (!ok && tries < 4) {
                    ensureActive()
                    ok = svc.performReplayStep(st.kind, st.viewId, st.text, st.desc, st.bounds, st.input)
                    if (!ok) { tries++; delay(700) }
                }
                if (!ok) { reason = "I couldn't find \"${st.text.ifBlank { st.desc.ifBlank { st.kind } }}\" at step ${i + 1}"; return@launch }
            }
        }
        replayJob = job
        try {
            job.join()
        } catch (c: kotlinx.coroutines.CancellationException) {
            job.cancel()                  // the caller was cancelled (stop, new command): the replay must die with it
            throw c
        } finally {
            replayJob = null
        }
        return if (job.isCancelled) "Stopped" else reason
    }

    /** Panic stop: ends any replay (and recording) immediately. */
    fun halt() {
        replayJob?.cancel()
        if (recording) cancelRecording()
    }
}
