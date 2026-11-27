package org.schabi.newpipe.contentfilter

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import coil3.Image
import coil3.toBitmap
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.schabi.newpipe.DownloaderImpl
import org.schabi.newpipe.R

/**
 * Checks the pictures that are shown in lists, previews, avatars and so on (not the videos
 * themselves, see [ContentFilterChecker]). Pictures are collected for a moment and sent to Gemini
 * together, and the verdict is remembered for every picture address.
 */
object ImageFilter {
    private const val TAG = "ImageFilter"
    private const val PREFS_NAME = "content_filter_images"
    private const val MAX_BATCH = 20
    private const val BATCH_WINDOW_MILLIS = 300L
    private const val MAX_SIDE_PIXELS = 384
    private const val JPEG_QUALITY = 70
    private const val MAX_STORED_VERDICTS = 20000
    private const val CLEANUP_INTERVAL = 500

    private class Job(val key: String, val jpeg: ByteArray) {
        val answer = CompletableDeferred<Boolean?>()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Job>(Channel.UNLIMITED)
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Boolean?>>()
    private val verdicts = ConcurrentHashMap<String, Boolean>()
    private val workerLock = Any()
    private var workerStarted = false
    private var storedSinceCleanup = 0

    /** Whether pictures have to be checked right now. */
    @JvmStatic
    fun isActive(context: Context): Boolean {
        if (!ContentFilter.isEnabled(context)) {
            return false
        }
        val apiKey = ContentFilter.prefs(context)
            .getString(context.getString(R.string.content_filter_api_key_key), "")
        return !apiKey.isNullOrBlank()
    }

    /** The remembered verdict: true = fine, false = hidden, null = not checked yet. */
    @JvmStatic
    fun cached(context: Context, url: String): Boolean? {
        val key = keyOf(url)
        verdicts[key]?.let { return it }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains(key)) {
            return null
        }
        val allowed = prefs.getBoolean(key, false)
        verdicts[key] = allowed
        return allowed
    }

    /** For pictures of videos that were already approved, so they need no check of their own. */
    @JvmStatic
    fun markAllowed(context: Context, url: String?) {
        if (url.isNullOrEmpty() || !isActive(context)) {
            return
        }
        store(context, keyOf(url), true)
    }

    @JvmStatic
    fun clear(context: Context) {
        verdicts.clear()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }

    /** Small JPEG of the picture, as it is sent to Gemini. */
    fun toJpeg(image: Image): ByteArray? {
        try {
            var bitmap = image.toBitmap()
            if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            }
            val longSide = max(bitmap.width, bitmap.height)
            if (longSide > MAX_SIDE_PIXELS) {
                val factor = MAX_SIDE_PIXELS.toFloat() / longSide
                bitmap = Bitmap.createScaledBitmap(
                    bitmap,
                    max(1, (bitmap.width * factor).toInt()),
                    max(1, (bitmap.height * factor).toInt()),
                    true
                )
            }
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            return out.toByteArray()
        } catch (e: Exception) {
            Log.w(TAG, "Could not prepare a picture for checking", e)
            return null
        }
    }

    /**
     * Checks one picture.
     *
     * @return true if it may be shown, false if it shows a woman, null if it could not be checked
     */
    suspend fun check(context: Context, url: String, jpeg: ByteArray): Boolean? {
        val key = keyOf(url)
        val job = Job(key, jpeg)
        val running = inFlight.putIfAbsent(key, job.answer)
        if (running != null) {
            return running.await()
        }
        startWorker(context.applicationContext)
        queue.send(job)
        return job.answer.await()
    }

    private fun startWorker(context: Context) {
        synchronized(workerLock) {
            if (workerStarted) {
                return
            }
            workerStarted = true
        }
        scope.launch {
            while (true) {
                val batch = mutableListOf(queue.receive())
                withTimeoutOrNull(BATCH_WINDOW_MILLIS) {
                    while (batch.size < MAX_BATCH) {
                        batch.add(queue.receive())
                    }
                }
                process(context, batch)
            }
        }
    }

    private fun process(context: Context, batch: List<Job>) {
        val results = HashMap<Job, Boolean?>()
        try {
            val prefs = ContentFilter.prefs(context)
            val apiKey = prefs
                .getString(context.getString(R.string.content_filter_api_key_key), "")
                .orEmpty()
                .trim()
            val model = prefs.getString(
                context.getString(R.string.content_filter_model_key),
                GeminiClient.DEFAULT_MODEL
            ).orEmpty()
            val strict = prefs.getBoolean(
                context.getString(R.string.content_filter_strict_key),
                false
            )
            val gemini = GeminiClient(
                context,
                DownloaderImpl.getInstance().client,
                apiKey,
                model
            )
            classify(gemini, batch, strict, results)
        } catch (e: Exception) {
            Log.w(TAG, "Checking ${batch.size} pictures failed", e)
        }
        for (job in batch) {
            val allowed = results[job]
            if (allowed != null) {
                store(context, job.key, allowed)
            }
            inFlight.remove(job.key)
            job.answer.complete(allowed)
        }
    }

    private fun classify(
        gemini: GeminiClient,
        jobs: List<Job>,
        strict: Boolean,
        results: MutableMap<Job, Boolean?>
    ) {
        val verdict = try {
            gemini.findWomen(jobs.map { it.jpeg }, strict)
        } catch (e: IOException) {
            Log.w(TAG, "Gemini could not check ${jobs.size} pictures: ${e.message}")
            return // unknown, the pictures stay hidden and are tried again next time
        }
        if (verdict.isUnsafe) {
            if (jobs.size == 1) {
                results[jobs[0]] = false
            } else {
                // find out which pictures made Gemini refuse
                val middle = jobs.size / 2
                classify(gemini, jobs.subList(0, middle), strict, results)
                classify(gemini, jobs.subList(middle, jobs.size), strict, results)
            }
            return
        }
        val hidden = verdict.hits.map { it - 1 }.filter { it in jobs.indices }.toSet()
        Log.i(TAG, "Checked ${jobs.size} pictures, ${hidden.size} hidden")
        jobs.forEachIndexed { index, job -> results[job] = index !in hidden }
    }

    private fun store(context: Context, key: String, allowed: Boolean) {
        verdicts[key] = allowed
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(key, allowed).apply()
        synchronized(workerLock) {
            storedSinceCleanup++
            if (storedSinceCleanup < CLEANUP_INTERVAL) {
                return
            }
            storedSinceCleanup = 0
        }
        if (prefs.all.size > MAX_STORED_VERDICTS) {
            clear(context) // keeps the file small, pictures simply get checked again
        }
    }

    private fun keyOf(url: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(url.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
