package com.smnexstudio.panelglass.core.ocr

import android.content.Context
import com.smnexstudio.panelglass.core.data.download.SystemDownloads
import com.smnexstudio.panelglass.core.model.ModelState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Optional experimental English recogniser: PaddlePaddle `en_PP-OCRv5_mobile_rec` ONNX plus its matching
 * `inference.yml` character dictionary (Apache-2.0, about 7.9 MB together). It is downloaded only from
 * Settings, checked against pinned SHA-256 values, and never replaces ML Kit by default: [ComicTextDetector]
 * uses it as a second path for English free text (captions/titles/signs) and weak ML Kit readings.
 */
@Singleton
class EnglishOcrStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloads: SystemDownloads,
) {
    class Files(val model: File, val dictionary: File)

    private val dir: File get() = downloads.finalFile(REL_DIR) ?: File(File(context.filesDir, "models"), "en-ppocrv5")
    val files: Files get() = Files(File(dir, MODEL), File(dir, DICTIONARY))

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val _state = MutableStateFlow(onDisk())
    val state: StateFlow<ModelState> = _state
    val isReady: Boolean get() = _state.value is ModelState.Ready

    init {
        if (PARTS.any { downloads.isActive(key(it.name)) }) follow()
        else if (unchecked().isNotEmpty()) check()
    }

    private fun isGood(file: File, part: Part) = file.length() >= part.min && downloads.isVerified(file, part.sha256)
    private fun have(part: Part) = isGood(File(dir, part.name), part)
    private fun isReadyOnDisk() = PARTS.all(::have)
    private fun sizeOnDisk() = PARTS.sumOf { File(dir, it.name).length() }
    private fun key(name: String) = "en-ppocrv5:$name"
    private fun unchecked() = PARTS.filter { !have(it) && File(dir, it.name).length() >= it.min }

    private fun onDisk(): ModelState = when {
        isReadyOnDisk() -> ModelState.Ready(sizeOnDisk())
        unchecked().isNotEmpty() -> ModelState.Downloading(EXPECTED_BYTES, EXPECTED_BYTES, SystemDownloads.CHECKING)
        else -> ModelState.Missing
    }

    /** Hashes files already on disk once; a mismatch is removed by [SystemDownloads.adopt]. */
    private fun check() {
        val todo = unchecked()
        _state.value = ModelState.Downloading(EXPECTED_BYTES, EXPECTED_BYTES, SystemDownloads.CHECKING)
        job = scope.launch {
            val bad = todo.count { downloads.adopt(File(dir, it.name), it.sha256) == null }
            _state.value = when {
                bad > 0 -> ModelState.Failed(SystemDownloads.CORRUPT)
                isReadyOnDisk() -> ModelState.Ready(sizeOnDisk())
                else -> ModelState.Missing
            }
        }
    }

    fun download() {
        if (job?.isActive == true || isReadyOnDisk()) return
        try {
            for (part in PARTS) {
                if (have(part)) continue
                downloads.start(
                    key(part.name), "$BASE/${part.name}", "$REL_DIR/${part.name}",
                    "Panelglass · English OCR (${part.name})",
                )
            }
        } catch (e: IOException) {
            _state.value = ModelState.Failed(e.message ?: "Download failed")
            return
        }
        follow()
    }

    private fun follow() {
        _state.value = ModelState.Downloading(0, EXPECTED_BYTES)
        job = scope.launch {
            val done = ConcurrentHashMap<String, Long>()
            val notes = ConcurrentHashMap<String, String>()
            fun publish() {
                _state.value = ModelState.Downloading(done.values.sum(), EXPECTED_BYTES, notes.values.firstOrNull())
            }
            try {
                coroutineScope {
                    PARTS.map { part ->
                        async {
                            val file = File(dir, part.name)
                            if (!downloads.isActive(key(part.name))) {
                                done[part.name] = file.length()
                                return@async
                            }
                            downloads.await(key(part.name), "$REL_DIR/${part.name}", part.min, part.sha256) { p ->
                                done[part.name] = p.bytes
                                p.note?.let { notes[part.name] = it } ?: notes.remove(part.name)
                                publish()
                            }.also { done[part.name] = it.length() }
                        }
                    }.awaitAll()
                }
                _state.value = if (isReadyOnDisk()) {
                    ModelState.Ready(sizeOnDisk())
                } else {
                    ModelState.Failed("Download incomplete; tap Retry")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = ModelState.Failed(e.message?.takeIf { it.length < 80 } ?: "Download failed")
            }
        }
    }

    fun cancel() {
        job?.cancel(); job = null
        PARTS.forEach { downloads.cancel(key(it.name)) }
        _state.value = if (isReadyOnDisk()) ModelState.Ready(sizeOnDisk()) else ModelState.Missing
    }

    fun delete() {
        cancel()
        dir.listFiles()?.forEach { it.delete() }
        _state.value = ModelState.Missing
    }

    private class Part(val name: String, val min: Long, val sha256: String)

    companion object {
        /**
         * Official PaddlePaddle Hugging Face repository, pinned to the short revision shown for the upload.
         * The SHA-256 checks below are the exact integrity gate if that revision ever moves.
         */
        const val BASE = "https://huggingface.co/PaddlePaddle/en_PP-OCRv5_mobile_rec_onnx/resolve/3fafbc3"
        const val MODEL = "inference.onnx"
        const val DICTIONARY = "inference.yml"
        const val MODEL_BYTES = 7_848_423L
        const val DICTIONARY_BYTES = 3_964L
        const val EXPECTED_BYTES = MODEL_BYTES + DICTIONARY_BYTES
        const val MODEL_SHA256 = "b5f833dfc5d0eb71da397b4efa06ebeee9b431b690a47d6af40d77d8eabc557f"
        const val DICTIONARY_SHA256 = "27e91d0582f40168aa218303c76e184bc78fa7a5d105aad0cfbad8458b441067"
        private const val REL_DIR = "models/en-ppocrv5"
        private val PARTS = listOf(
            Part(MODEL, 7_000_000L, MODEL_SHA256),
            Part(DICTIONARY, 3_000L, DICTIONARY_SHA256),
        )
    }
}
