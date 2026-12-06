package tv.purple.xp

import android.content.res.Resources
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

object ChatImages {

    const val KEY = "chat_link_images"

    private class Marker
    private class Job(val msgId: String, val urls: List<String>, val model: WeakReference<Any>)

    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "ptv-chat-img").apply { isDaemon = true }
    }

    private val cache = object : LruCache<String, Drawable>(48) {}
    private val failed = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val inflight = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private val URL_RE = Regex("https?://[^\\s<>\"'\\)\\]]+", RegexOption.IGNORE_CASE)
    private val EXT_RE = Regex("\\.(jpe?g|png|gif|webp)(?:$|[?#&])", RegexOption.IGNORE_CASE)
    private val FORMAT_RE = Regex("[?&]format=(jpe?g|png|gif|webp)(?:$|[&#])", RegexOption.IGNORE_CASE)

    fun on(): Boolean = Settings.get(KEY, true)

    fun onLine(model: Any?, args: Array<Any?>?) {
        model ?: return
        if (!on()) return
        val msg = ChatTokens.message(args) ?: return
        val msgId = ChatTokens.messageId(msg) ?: return
        val urls = extractImageUrls(msg)
        if (urls.isEmpty()) return

        val ready = urls.mapNotNull { u -> cache.get(u)?.let { u to it } }
        if (ready.size == urls.size) {
            append(model, ready)
            return
        }

        val missing = urls.filter { cache.get(it) == null && it !in failed }
        if (missing.isEmpty()) {
            if (ready.isNotEmpty()) append(model, ready)
            return
        }

        val job = Job(msgId, urls, WeakReference(model))
        for (url in missing) {
            if (!inflight.add(url)) continue
            pool.execute {
                try {
                    val d = downloadAndDecode(url)
                    if (d != null) {
                        cache.put(url, d)
                    } else {
                        failed.add(url)
                    }
                } catch (t: Throwable) {
                    failed.add(url)
                    log("CI img fail: $t")
                } finally {
                    inflight.remove(url)
                    main.post { runCatching { onImageReady(job) }.onFailure { log("CI post fail: $it") } }
                }
            }
        }
    }

    private fun extractImageUrls(msg: Any): List<String> {
        val out = LinkedHashSet<String>(2)
        for (token in ChatTokens.matchableOf(msg)) {
            for (m in URL_RE.findAll(token)) {
                val clean = m.value.trimEnd('.', ',', '!', '?', ';', ':')
                if (isImageUrl(clean)) {
                    out.add(clean)
                    if (out.size >= 2) return out.toList()
                }
            }
        }
        return out.toList()
    }

    private fun isImageUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.startsWith("https://jtvnw.net")) return false
        if (EXT_RE.containsMatchIn(lower)) return true
        if (FORMAT_RE.containsMatchIn(lower)) return true
        if (lower.contains("://https://imgur.com") || lower.contains("://i.redd.it/")) return true
        return false
    }

    private fun downloadAndDecode(url: String): Drawable? {
        val bytes = EmoteRepo.httpBytes(url)
        if (bytes.isEmpty() || bytes.size > 8 * 1024 * 1024) return null

        val dm = Resources.getSystem().displayMetrics
        val maxH = (160f * dm.density).toInt().coerceAtLeast(160)
        val maxW = (240f * dm.density).toInt().coerceAtLeast(240)

        fun fitSize(iw: Int, ih: Int): Pair<Int, Int> {
            if (iw <= 0 || ih <= 0) return maxH to maxH
            var tw = iw
            var th = ih
            if (th > maxH) {
                tw = (tw * (maxH.toFloat() / th)).toInt()
                th = maxH
            }
            if (tw > maxW) {
                th = (th * (maxW.toFloat() / tw)).toInt()
                tw = maxW
            }
            return tw.coerceAtLeast(24) to th.coerceAtLeast(24)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val decoded = runCatching {
                val src = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                var boundsW = maxH
                var boundsH = maxH
                val d = ImageDecoder.decodeDrawable(src) { dec, info, _ ->
                    val (w, h) = fitSize(info.size.width, info.size.height)
                    boundsW = w
                    boundsH = h
                    dec.setTargetSize(w, h)
                }
                if (d is AnimatedImageDrawable) {
                    d.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                }
                d.setBounds(0, 0, boundsW, boundsH)
                d
            }.getOrNull()
            if (decoded != null) return decoded
        }

        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val (tw, th) = fitSize(opts.outWidth, opts.outHeight)
        var sample = 1
        while (opts.outWidth / sample > tw * 2 && opts.outHeight / sample > th * 2) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
        return BitmapDrawable(Resources.getSystem(), bmp).apply {
            setBounds(0, 0, tw, th)
        }
    }

    private fun onImageReady(job: Job) {
        val m = job.model.get() ?: return
        val ready = job.urls.mapNotNull { u -> cache.get(u)?.let { u to it } }
        if (ready.isEmpty()) return
        val (old, new) = append(m, ready) ?: return
        val bs = old.toString()
        if (bs.isEmpty()) return

        val root = ViewHider.currentActivity()?.window?.decorView ?: return
        val ids = listOf("chat_message_item", "chat_message")
            .map { Res.id(root.context, it) }
            .filter { it != 0 }
        if (ids.isEmpty()) return

        val stack = ArrayDeque<View>().apply { add(root) }
        while (stack.isNotEmpty()) {
            val v = stack.removeLast()
            if (v is TextView && v.id in ids) {
                patch(v, bs, new)
                continue
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) stack.add(v.getChildAt(i))
            }
        }
    }

    private fun body(m: Any): CharSequence? =
        runCatching { XposedHelpers.getObjectField(m, Names.BODY_FIELD) as? CharSequence }.getOrNull()

    private fun append(model: Any, items: List<Pair<String, Drawable>>): Pair<CharSequence, CharSequence>? {
        val b = body(model) ?: return null
        if (b is Spanned && b.getSpans(0, b.length, Marker::class.java).isNotEmpty()) return null

        val out = SpannableStringBuilder(b)
        val startAll = out.length
        for ((_, drawable) in items) {
            out.append("\n")
            val s = out.length
            out.append("\uFFFC")
            val e = out.length
            val copy = drawable.constantState?.newDrawable()?.mutate()?.apply {
                bounds = drawable.bounds
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && this is AnimatedImageDrawable) {
                    repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                }
            } ?: drawable
            out.setSpan(ImageSpan(copy), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        out.setSpan(Marker(), startAll, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        runCatching { XposedHelpers.setObjectField(model, Names.BODY_FIELD, out) }.getOrElse { return null }
        return b to out
    }

    private fun patch(tv: TextView, bs: String, new: CharSequence) {
        val t = tv.text ?: return
        if (t is Spanned && t.getSpans(0, t.length, Marker::class.java).isNotEmpty()) return
        val ts = t.toString()
        if (!ts.trimEnd { it.isWhitespace() || it.category == CharCategory.FORMAT }.endsWith(bs.trimEnd())) return
        val at = ts.lastIndexOf(bs)
        if (at < 0) return
        tv.text = SpannableStringBuilder(t).replace(at, at + bs.length, new)
    }
}
