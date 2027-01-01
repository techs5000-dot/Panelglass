package com.smnexstudio.panelglass.core.ocr

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Downloaded OCR/inpainting models use https URLs pinned to a revision and checked by SHA-256. */
class ModelPinningTest {
    private val pinnedBase = Regex("""^https://huggingface\.co/[^/]+/[^/]+/resolve/[0-9a-f]{40}$""")

    @Test fun mangaOcrIsPinnedToACommit() {
        assertTrue(pinnedBase.matches(MangaOcrStore.BASE), MangaOcrStore.BASE)
        assertTrue(MangaOcrStore.MIN_ENCODER + MangaOcrStore.MIN_DECODER + MangaOcrStore.MIN_VOCAB < MangaOcrStore.EXPECTED_BYTES)
    }

    @Test fun englishPpOcrIsPinnedWithItsHashes() {
        assertTrue(EnglishOcrStore.BASE.startsWith("https://huggingface.co/PaddlePaddle/en_PP-OCRv5_mobile_rec_onnx/resolve/"))
        assertTrue(Regex("[0-9a-f]{64}").matches(EnglishOcrStore.MODEL_SHA256))
        assertTrue(Regex("[0-9a-f]{64}").matches(EnglishOcrStore.DICTIONARY_SHA256))
        assertEquals(7_852_387L, EnglishOcrStore.EXPECTED_BYTES)
    }

    @Test fun lamaIsPinnedToACommitWithItsHash() {
        assertTrue(pinnedBase.matches(LamaStore.BASE), LamaStore.BASE)
        assertTrue(Regex("[0-9a-f]{64}").matches(LamaStore.SHA256))
        assertTrue(LamaStore.MIN_BYTES in 1 until LamaStore.EXPECTED_BYTES)
    }
}
