package dev.earshine

import ai.moonshine.voice.JNI
import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * A Moonshine model variant: which files it consists of, the arch constant the
 * native library needs, and where to fetch the files if they are not bundled.
 */
data class ModelSpec(
    val name: String,
    val arch: Int,
    val files: List<String>,
    val baseUrl: String,
    /** BCP-47 tags this model can transcribe; drives the service's language checks. */
    val languages: List<String>,
)

object Models {
    /**
     * Int8-quantized streaming tiny model (~51 MB on disk). The streaming
     * arch decodes incrementally with KV caches, so live partial results are
     * cheap; the quantized .ort files are memory-mapped by OnnxRuntime, so
     * weights don't live on the heap. `decoder_kv_with_attention.ort` is
     * deliberately omitted: the core only loads it for word timestamps.
     */
    val TINY_STREAMING_EN = ModelSpec(
        name = "tiny-streaming-en",
        arch = JNI.MOONSHINE_MODEL_ARCH_TINY_STREAMING,
        files = listOf(
            "adapter.ort",
            "cross_kv.ort",
            "decoder_kv.ort",
            "encoder.ort",
            "frontend.ort",
            "streaming_config.json",
            "tokenizer.bin",
        ),
        baseUrl = "https://download.moonshine.ai/model/tiny-streaming-en/quantized",
        languages = listOf("en-US"),
    )

    val DEFAULT = TINY_STREAMING_EN
}

/**
 * Makes sure a model's files exist on internal storage. Files are preferably
 * copied out of APK assets (`assets/models/<name>/`, see scripts/fetch-models.sh);
 * any file missing from assets is downloaded from the Moonshine CDN instead.
 * Readiness is derived from the spec itself: the model is provisioned when
 * every file it lists exists non-empty (files are staged via .tmp + rename,
 * so a present file is a complete file).
 */
object ModelProvisioner {
    private const val TAG = "ModelProvisioner"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 60_000

    fun modelDir(context: Context, spec: ModelSpec): File =
        File(context.noBackupFilesDir, "models/${spec.name}")

    @Throws(IOException::class)
    fun ensure(
        context: Context,
        spec: ModelSpec,
        onProgress: (String) -> Unit = {},
    ): File {
        val dir = modelDir(context, spec)
        if (isProvisioned(dir, spec)) return dir
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("Failed to create model directory $dir")
        }

        val assetDir = "models/${spec.name}"
        val bundled = context.assets.list(assetDir)?.toSet() ?: emptySet()
        for (file in spec.files) {
            val dest = File(dir, file)
            if (dest.length() > 0) continue
            val tmp = File(dir, "$file.tmp")
            try {
                if (file in bundled) {
                    onProgress("Unpacking $file…")
                    copyFromAssets(context, "$assetDir/$file", tmp)
                } else {
                    onProgress("Downloading $file…")
                    download("${spec.baseUrl}/$file", tmp)
                }
                if (!tmp.renameTo(dest)) {
                    throw IOException("Failed to move ${tmp.name} into place")
                }
            } catch (e: Exception) {
                // Never leave a partial file behind: a stale .tmp wastes
                // disk and a half-written file must not survive to be
                // mistaken for a complete one.
                tmp.delete()
                throw e
            }
        }

        Log.i(TAG, "Model ${spec.name} provisioned at $dir")
        return dir
    }

    private fun isProvisioned(dir: File, spec: ModelSpec): Boolean =
        spec.files.all { File(dir, it).length() > 0 }

    @Throws(IOException::class)
    private fun copyFromAssets(context: Context, assetPath: String, dest: File) {
        context.assets.open(assetPath).use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        }
    }

    @Throws(IOException::class)
    private fun download(url: String, out: File) {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("GET $url returned HTTP ${connection.responseCode}")
            }
            val expected = connection.contentLengthLong
            val copied = connection.inputStream.use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
            // A connection that closes early can end the stream without an
            // exception; if a truncated file were renamed into place it would
            // pass the provisioning check forever and the model would never
            // load. Catch that here while the file is still a .tmp.
            if (expected >= 0 && copied != expected) {
                throw IOException(
                    "GET $url truncated: got $copied of $expected bytes"
                )
            }
        } finally {
            connection.disconnect()
        }
    }
}
