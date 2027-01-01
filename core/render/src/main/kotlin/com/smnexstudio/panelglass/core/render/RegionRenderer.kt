package com.smnexstudio.panelglass.core.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import com.smnexstudio.panelglass.core.model.FontRole
import com.smnexstudio.panelglass.core.model.FreeTextMode
import com.smnexstudio.panelglass.core.model.GlyphMask
import com.smnexstudio.panelglass.core.model.IntRect
import com.smnexstudio.panelglass.core.model.Lang
import com.smnexstudio.panelglass.core.model.Patch
import com.smnexstudio.panelglass.core.model.RegionKind
import com.smnexstudio.panelglass.core.model.SfxMode
import com.smnexstudio.panelglass.core.model.TextRegion
import com.smnexstudio.panelglass.core.model.TranslateConfig
import com.smnexstudio.panelglass.core.ocr.raster.PixelSource
import com.smnexstudio.panelglass.core.ocr.raster.Gray
import com.smnexstudio.panelglass.core.ocr.raster.Raster
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Erases and redraws one region, returning a small WEBP patch positioned in page-percentage space.
 * Paints are per-thread so the two render workers never share mutable state.
 */
@Singleton
class RegionRenderer @Inject constructor(
    private val eraser: TextEraser,
    private val encoder: PatchEncoder,
) {
    private class Paints {
        val text = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
        val stroke = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    }
    private val paints = ThreadLocal.withInitial { Paints() }

    /**
     * Only erases [region]: a sound effect nothing could read ([TextRegion.unreadable]) when the user replaces sound
     * effects. Null when the eraser refuses (art too busy to repaint): unlike text, nothing is drawn in its place, so
     * a masking panel over the art would only be a blank box.
     */
    fun eraseOnly(page: PixelSource, region: TextRegion, cfg: TranslateConfig, debug: ((String) -> Unit)? = null): Patch? {
        val pad = max(MASK_PAD * 4, (minOf(region.bbox.width, region.bbox.height) * 0.1f).toInt())
        val cropRect = region.bbox.inflate(pad).clamp(page.width, page.height)
        if (cropRect.isEmpty) return null
        val crop = page.crop(cropRect)
        val erase = eraser.erase(crop, cropRect, region)
        debug?.invoke("eraseOnly crop=$cropRect erase=${erase.method} erased=${erase.erased}")
        if (!erase.erased) return null
        val pixels = IntArray(crop.width * crop.height)
        var changed = 0
        for (i in pixels.indices) if (erase.raster.argb[i] != crop.argb[i]) { pixels[i] = erase.raster.argb[i]; changed++ }
        if (changed == 0) return null
        val bmp = Bitmap.createBitmap(pixels, crop.width, crop.height, Bitmap.Config.ARGB_8888)
        return patchOf(bmp, cropRect, page, cfg)
    }

    /**
     * @param energy Sobel energy map of the page at 1/8 scale, used only for FREE placement; null skips placement.
     */
    /**
     * @param avoid Boxes belonging to other regions (their text and balloons): a widened layout keeps out of them.
     */
    fun render(page: PixelSource, region: TextRegion, translated: String, cfg: TranslateConfig, energy: Gray?, avoid: List<IntRect> = emptyList(), debug: ((String) -> Unit)? = null): Patch? {
        val text = translated.trim()
        if (text.isEmpty()) return null
        when (region.kind) {
            RegionKind.FREE, RegionKind.IN_SCENE -> if (cfg.freeTextMode == FreeTextMode.OFF) return null
            RegionKind.SFX -> if (cfg.sfxMode == SfxMode.SKIP) return null
            else -> Unit
        }
        val pad = max(8, (region.fontSizePx * 0.4f).toInt())
        var cropRect = region.bbox.inflate(pad).clamp(page.width, page.height)
        // An effect's label lies along its axis but is never drawn on its side, so a tall effect gets a wide label:
        // give it a square crop, or the label is cut at the crop edge.
        if (region.kind == RegionKind.SFX) {
            val half = (max(region.bbox.width, region.bbox.height) * SFX_CROP_HALF).toInt()
            val cx = region.bbox.centerX.toInt(); val cy = region.bbox.centerY.toInt()
            cropRect = IntRect(cx - half, cy - half, cx + half, cy + half).clamp(page.width, page.height)
        }
        if (cropRect.isEmpty) return null

        // Free text may drift toward emptier art; expand the crop to include the destination.
        var target = region.bbox
        // A container shared with sibling regions (or one vastly larger than this text, e.g. a whole panel
        // boxed as a balloon) is not this region's layout room: lettering every sibling centred in it and
        // erasing it whole stacked all their translations in one white block. Such a region keeps its own box.
        val sharedContainer = region.container != null && avoid.any { it == region.container }
        val usableContainer = region.container?.takeIf {
            !sharedContainer && it.width <= region.bbox.width * BALLOON_MAX_WIDTH_X &&
                it.height <= region.bbox.height * BALLOON_MAX_HEIGHT_X
        }
        // Balloon text lays out in the balloon, inset so it stays off the outline and out of the tail corners.
        val balloon = usableContainer?.takeIf { region.kind == RegionKind.ENCLOSED && it.width > region.bbox.width }
        if (balloon != null) {
            val inset = (minOf(balloon.width, balloon.height) * BALLOON_INSET).toInt()
            var t = balloon.inflate(-inset).union(region.bbox)
            // Joined balloons come as one wide box: keep the layout near its own text, not across the neighbour's.
            val maxW = (region.bbox.width * BALLOON_MAX_WIDTH_X).toInt()
            if (t.width > maxW) {
                val left = (region.bbox.centerX - maxW / 2f).toInt().coerceIn(t.left, t.right - maxW)
                t = IntRect(left, t.top, left + maxW, t.bottom)
            }
            // A one-line title seeded as balloon text in a tall container lettered centred far below
            // its English, which stayed visible at the top: layout room stays anchored to the source
            // box, at most one text height of slack on any side.
            target = anchored(t, region.bbox, anchorSlack(region)).clamp(page.width, page.height)
            cropRect = cropRect.union(target.inflate(pad)).clamp(page.width, page.height)
        }
        // The erase covers the whole balloon, not only the text box: a line the reading left out ("……" above the
        // dialogue) is lettering too and stayed on the page next to the translation. The balloon's outline is kept
        // (it touches the outside, see TextEraser); joined balloons, far wider than the text, are not taken whole.
        val ownBalloon = usableContainer?.takeIf { region.kind == RegionKind.ENCLOSED }
        if (ownBalloon != null) cropRect = cropRect.union(ownBalloon.inflate(pad)).clamp(page.width, page.height)
        if ((region.kind == RegionKind.FREE) && energy != null) {
            target = FreeTextPlacer.place(energy, ENERGY_SCALE, region.bbox, region.fontSizePx.toInt(), page.width, page.height)
            cropRect = cropRect.union(target.inflate(pad)).clamp(page.width, page.height)
        }
        // A vertical column of free text is a poor box for a horizontal sentence, and a one-line caption
        // box is a poor box for a longer Arabic line: the fit ends at a few pixels, small and compressed.
        // Only then does the box grow, by the least that makes the text legible, and the mask grows with it.
        val widened = if (balloon == null && region.kind != RegionKind.SFX &&
            (region.vertical || region.kind == RegionKind.CAPTION || region.kind == RegionKind.FREE || region.kind == RegionKind.IN_SCENE)
        ) legibleBox(region, text, cfg, page.width, page.height, avoid) else null
        if (widened != null) cropRect = cropRect.union(widened.inflate(pad)).clamp(page.width, page.height)
        // Should the eraser refuse, the fallback is a mask over the source text's own footprint.
        // The pad grows with the lettering: a fixed 2 px left caption glyph edges (and the second
        // line of a tight two-line label) showing beside the Arabic as English residue.
        val maskPad = maskPad(region.fontSizePx, region.bbox)
        // If erasing is refused, this mask is the only thing between the Arabic and the source
        // residue: for lettering on art it covers the detector container footprint, not just
        // the tight OCR box.
        val container = region.container
        val maskFootprint = if ((region.kind == RegionKind.ENCLOSED && container != null) || container == null ||
            container.width > region.bbox.width * 3 || container.height > max(region.bbox.height * 5, (region.fontSizePx * 7).toInt())
        ) region.bbox else container
        val maskBox = (widened?.let { maskFootprint.union(it) } ?: maskFootprint)
            .inflate(
                max(maskPad, (region.fontSizePx * 0.75f).toInt()),
                max(maskPad, (region.fontSizePx * 1.6f).toInt()),
            ).clamp(page.width, page.height)
        cropRect = cropRect.union(maskBox.inflate(pad)).clamp(page.width, page.height)

        val crop = page.crop(cropRect)
        val wantErase = when (region.kind) {
            RegionKind.ENCLOSED, RegionKind.CAPTION -> true
            RegionKind.FREE, RegionKind.IN_SCENE -> cfg.freeTextMode == FreeTextMode.ERASE
            RegionKind.SFX -> cfg.sfxMode == SfxMode.REPLACE
        }
        val erase = if (wantErase || region.kind == RegionKind.SFX) eraser.erase(crop, cropRect, region) else null
        val raster = if (erase != null && erase.erased && wantErase) erase.raster else crop
        val erased = erase?.erased == true && wantErase
        // Repaint even when the pixels could not be restored: cover the source text with an opaque panel.
        // (FreeTextMode.OVERLAY skips the inpaint attempt and goes straight to the panel.)
        val panel = !erased && region.kind != RegionKind.SFX
        // Balloon text goes where the Studio puts it: inside the balloon's paper, found on the erased pixels, not in its
        // box, whose corners on an oval, a spiky shout or a slanted balloon are art (text fitted to the box ran over the
        // outline). Of the rectangles of several shapes that fit on the paper, the one the translation letters largest
        // in wins (one shaped like the box is small in a spiky balloon), and the lettering is clipped to the outline. A
        // balloon whose paper is not found (a caption on art, a dark balloon) keeps its box.
        val shape = if (erased && ownBalloon != null && region.kind == RegionKind.ENCLOSED) balloonShapeOf(raster, cropRect, ownBalloon) else null
        val shaped = shape?.boxes
            // Paper room is anchored to the source text like every other layout box: a tall
            // container's paper rectangle centred far below a one-line title lettered the Arabic
            // there and left the English standing at the top.
            ?.map { anchored(it, region.bbox, anchorSlack(region)) }
            ?.filter { legibleIn(it, text, cfg) }
            ?.maxByOrNull { fittedSize(it, text, region, cfg) }
        debug?.invoke("render crop=$cropRect target=$target balloon=$balloon shaped=$shaped of ${shape?.boxes?.size ?: 0} erase=${erase?.method} erased=$erased panel=$panel maskBox=$maskBox")

        // The patch is transparent wherever the page is unchanged: only erased pixels, masks and lettering are
        // opaque, so overlapping patches never paint one bubble's surroundings over its neighbour's translation.
        val pixels = IntArray(raster.width * raster.height)
        if (erased) for (i in pixels.indices) if (raster.argb[i] != crop.argb[i]) pixels[i] = raster.argb[i]
        val bmp = Bitmap.createBitmap(pixels, raster.width, raster.height, Bitmap.Config.ARGB_8888).copy(Bitmap.Config.ARGB_8888, true)
        try {
            val canvas = Canvas(bmp)
            // Free text moves toward calmer art only when it is drawn over the untouched art; once its footprint is
            // erased or masked, that is where it goes (moved away, it sat over the art above a wiped strip).
            val placed = if (balloon == null && (panel || erased)) region.bbox else target
            // Whatever room was found, the lettering stays at the source text: a box that does not
            // reach the source box (within one text height) is not this region's place.
            val chosen = (widened ?: shaped ?: placed)
                .takeIf { it.intersects(region.bbox.inflate(anchorSlack(region))) } ?: region.bbox
            val local = chosen.offset(-cropRect.left, -cropRect.top)
                .clamp(raster.width, raster.height)
            // The translation takes the source text's place, at whatever size fits there: the art around it is untouched.
            if (panel) drawMask(canvas, maskBox.offset(-cropRect.left, -cropRect.top), region)
            val outline = !erased && !panel
            // Erasing can flip the ground under the lettering (white caption ink on dark art,
            // halo-filled light): the source ink colour then vanishes on its own cleaned patch,
            // which read as an empty strip. Letter in whichever of the source ink, black or
            // white actually contrasts with the ground inside the box actually lettered in —
            // sampling the source box while lettering in a widened/shaped box elsewhere on
            // different art chose an ink that vanished there.
            val erasedInk = if (erased) inkOnErased(raster, local, region.fgColor) else null
            when (region.kind) {
                RegionKind.ENCLOSED, RegionKind.CAPTION -> {
                    val clip = if (shaped != null) shape?.outline?.takeIf { it.size >= 3 }?.let { pts ->
                        Path().apply {
                            pts.forEachIndexed { i, (x, y) -> if (i == 0) moveTo(x - cropRect.left, y - cropRect.top) else lineTo(x - cropRect.left, y - cropRect.top) }
                            close()
                        }
                    } else null
                    if (clip != null) { canvas.save(); canvas.clipPath(clip) }
                    drawFitted(canvas, local, text, region, cfg, outline = outline, onPanel = panel, inkOverride = erasedInk, debug = debug)
                    if (clip != null) canvas.restore()
                }
                RegionKind.FREE -> drawFitted(canvas, local, text, region, cfg, outline = outline, onPanel = panel, inkOverride = erasedInk, debug = debug)
                RegionKind.IN_SCENE -> {
                    canvas.save(); canvas.rotate(region.angle, local.centerX, local.centerY)
                    drawFitted(canvas, local, text, region, cfg, outline = outline, onPanel = panel, inkOverride = erasedInk, debug = debug); canvas.restore()
                }
                RegionKind.SFX -> drawSfx(canvas, local, text, region, erase?.glyphMask, cfg)
            }
            return patchOf(bmp, cropRect, page, cfg)
        } catch (t: Throwable) {
            bmp.recycle()
            throw t
        }
    }

    /**
     * [bmp] at [cropRect] as a patch that owns it: the reader shows the pixels as they are, and the WEBP is encoded only
     * when the patch cache (or the dump) asks. [bmp] is never drawn on again.
     */
    private fun patchOf(bmp: Bitmap, cropRect: IntRect, page: PixelSource, cfg: TranslateConfig): Patch = Patch(
        xPct = cropRect.left * 100f / page.width, yPct = cropRect.top * 100f / page.height,
        wPct = cropRect.width * 100f / page.width, hPct = cropRect.height * 100f / page.height,
        image = bmp,
    ) { encoder.encode(bmp, cfg.patchQuality) }

    // ---- dialogue / captions / free text ---------------------------------------------------

    /**
     * Flat mask over the source text when its pixels could not be restored: the balloon's own colour inside a
     * balloon or caption box, plain white on open art. No border, no widening — the footprint of the original
     * lettering is all that changes.
     */
    private fun drawMask(canvas: Canvas, box: IntRect, region: TextRegion) {
        val p = paints.get()!!
        p.fill.color = maskColor(region)
        val r = (region.fontSizePx * 0.15f).coerceIn(1f, 6f)
        canvas.drawRoundRect(android.graphics.RectF(box.left.toFloat(), box.top.toFloat(), box.right.toFloat(), box.bottom.toFloat()), r, r, p.fill)
    }

    // The mask takes the colour the lettering sat on, free text included: a plain white panel on
    // coloured art read as a blank strip, and white caption ink on it vanished. panelInk then
    // keeps the translation readable on whatever colour that is.
    private fun maskColor(region: TextRegion): Int = region.bgColor or 0xFF000000.toInt()

    /** Ink that reads on the mask: the region's own when it contrasts, else black on a light mask, white on a dark one. */
    private fun panelInk(region: TextRegion): Int = panelInk(region.fgColor, maskColor(region))

    /** [fg] when it contrasts with the erased ground inside [box] (crop-local), else black/white. */
    private fun inkOnErased(raster: Raster, box: IntRect, fg: Int): Int {
        val local = box.clamp(raster.width, raster.height)
        if (local.isEmpty) return fg
        var sum = 0L; var n = 0
        val step = max(1, min(local.width, local.height) / 24)
        var y = local.top
        while (y < local.bottom) {
            var x = local.left
            while (x < local.right) { sum += Raster.lum(raster[x, y]); n++; x += step }
            y += step
        }
        if (n == 0) return fg
        val ground = (sum / n).toInt()
        return if (abs(Raster.lum(fg) - ground) >= 100) fg else if (ground < 128) Color.WHITE else Color.BLACK
    }

    /** The size [drawFitted] letters [text] at in [box]. */
    private fun fittedSize(box: IntRect, text: String, region: TextRegion, cfg: TranslateConfig): Float {
        val tp = paints.get()!!.text
        tp.typeface = StudioFonts.typeface(cfg.fontId, cfg.tgt, bold = false, italic = false)
        val inset = max(1, (min(box.width, box.height) * 0.04f).toInt())
        val inner = box.inflate(-inset)
        val maxSize = max(10f, region.fontSizePx * (if (region.container != null) 1.3f else 1.2f))
        TextFit.fit(text, inner.width.coerceAtLeast(8), inner.height.coerceAtLeast(8), tp, maxSize, min(MIN_LEGIBLE_PX, maxSize), null, rtl = cfg.tgt == Lang.AR)
        return tp.textSize
    }

    /** Whether [text] fits [box] (inset as [drawFitted] insets it) at [MIN_LEGIBLE_PX], whole words and all. */
    private fun legibleIn(box: IntRect, text: String, cfg: TranslateConfig): Boolean {
        val tp = paints.get()!!.text
        tp.typeface = StudioFonts.typeface(cfg.fontId, cfg.tgt, bold = false, italic = false)
        tp.textSize = MIN_LEGIBLE_PX
        val inset = max(1, (min(box.width, box.height) * 0.04f).toInt())
        val inner = box.inflate(-inset)
        return TextFit.fitsAt(text, inner.width.coerceAtLeast(8), inner.height.coerceAtLeast(8), tp, rtl = cfg.tgt == Lang.AR)
    }

    private fun drawFitted(canvas: Canvas, box: IntRect, text: String, region: TextRegion, cfg: TranslateConfig, outline: Boolean, onPanel: Boolean = false, inkOverride: Int? = null, debug: ((String) -> Unit)? = null) {
        val p = paints.get()!!
        val tp = p.text
        tp.typeface = StudioFonts.typeface(cfg.fontId, cfg.tgt, bold = false, italic = false)
        tp.color = when { onPanel -> panelInk(region); inkOverride != null -> inkOverride; outline -> darkOrLight(region.fgColor); else -> region.fgColor }
        val inset = max(1, (min(box.width, box.height) * 0.04f).toInt())
        val inner = box.inflate(-inset)
        // Latin lettering reads smaller than kanji of the same em; allow the fit to grow past the source size.
        val maxSize = max(10f, region.fontSizePx * (if (region.container != null) 1.3f else 1.2f))
        val why = if (debug != null) StringBuilder() else null
        val layout = TextFit.fit(text, inner.width.coerceAtLeast(8), inner.height.coerceAtLeast(8), tp, maxSize, min(MIN_LEGIBLE_PX, maxSize), why, rtl = cfg.tgt == Lang.AR)
        debug?.invoke("fit box=${inner.width}x${inner.height} max=${maxSize.toInt()} size=${tp.textSize.toInt()} lines=${layout.lineCount} tried:$why")
        val x = inner.left + (inner.width - layout.width) / 2f
        val y = inner.top + (inner.height - layout.height) / 2f
        // Never letter outside this region's box, however the fit came out: overflow painted over
        // neighbouring panels (and past the page edge) when a long translation met a small box.
        canvas.save()
        canvas.clipRect(box.left, box.top, box.right, box.bottom)
        canvas.translate(x, y)
        if (outline) {
            val sp = p.stroke
            sp.typeface = tp.typeface; sp.textSize = tp.textSize
            sp.strokeWidth = (tp.textSize * 0.16f).coerceIn(3f, 4.5f)
            sp.color = if (Raster.lum(tp.color) < 128) Color.WHITE else Color.BLACK
            StaticLayout.Builder.obtain(text, 0, text.length, sp, layout.width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setLineSpacing(0f, LINE_SPACING).setIncludePad(false)
                .setTextDirection(if (cfg.tgt == Lang.AR) TextDirectionHeuristics.RTL else TextDirectionHeuristics.LTR)
                .build().draw(canvas)
        }
        layout.draw(canvas)
        canvas.restore()
    }

    /**
     * The source box when the translation fits it at a legible size; otherwise the narrowest box, centred on the
     * source and no wider than [MAX_WIDEN] times it, in which the text lays out at that size within the source
     * height. Kept inside the page.
     */
    private fun legibleBox(region: TextRegion, text: String, cfg: TranslateConfig, pageW: Int, pageH: Int, avoid: List<IntRect>): IntRect? {
        val box = region.bbox
        val tp = paints.get()!!.text
        tp.typeface = StudioFonts.typeface(cfg.fontId, cfg.tgt, bold = false, italic = false)
        val inset = max(1, (min(box.width, box.height) * 0.04f).toInt())
        val minLegible = max(MIN_LEGIBLE_PX, region.fontSizePx * MIN_LEGIBLE_OF_SOURCE)
        tp.textSize = minLegible
        fun fits(w: Int, h: Int) = TextFit.fitsAt(text, w - 2 * inset, h - 2 * inset, tp, rtl = cfg.tgt == Lang.AR)
        if (fits(box.width, box.height)) return null
        val maxW = (box.width * MAX_WIDEN).toInt().coerceAtMost(pageW)
        // One extra line of height at most: a caption may wrap, it may not become a panel.
        val maxH = (box.height + region.fontSizePx * MAX_GROW_LINES).toInt().coerceAtMost(pageH)
        var w = box.width; var h = box.height
        val stepW = max(4, box.width / 8)
        while (w < maxW && !fits(w, h)) w = min(maxW, w + stepW)
        if (!fits(w, h)) {
            // Widening alone was not enough (a long Arabic caption in a one-line box): grow height
            // too, first at the source width, then with the widened width.
            val stepH = max(4, box.height / 4)
            var grown = box.height
            while (grown < maxH && !fits(box.width, grown)) grown = min(maxH, grown + stepH)
            if (fits(box.width, grown)) { w = box.width; h = grown } else {
                h = box.height
                while (h < maxH && !fits(w, h)) h = min(maxH, h + stepH)
            }
        }
        var left = box.centerX.toInt() - w / 2
        left = left.coerceIn(0, max(0, pageW - w))
        var top = box.centerY.toInt() - h / 2
        top = top.coerceIn(0, max(0, pageH - h))
        var out = IntRect(left, top, min(pageW, left + w), min(pageH, top + h))
        // Never over a neighbour: trim the grown box back to the nearest other region on each side.
        for (o in avoid) {
            if (!o.intersects(out) || o.intersects(box)) continue
            if (o.right <= box.left) out = out.copy(left = max(out.left, o.right + MASK_PAD + 1))
            else if (o.left >= box.right) out = out.copy(right = min(out.right, o.left - MASK_PAD - 1))
            if (o.bottom <= box.top) out = out.copy(top = max(out.top, o.bottom + MASK_PAD + 1))
            else if (o.top >= box.bottom) out = out.copy(bottom = min(out.bottom, o.top - MASK_PAD - 1))
        }
        return if (out.width > box.width || out.height > box.height) out else null
    }

    // Fitting (`fit`, `fitsAt`, `layout`) lives in [TextFit], shared with the Studio's renderer.

    // ---- sound effects ---------------------------------------------------------------------

    /**
     * Overlay the translated effect on the original lettering. Geometry comes from PCA over the glyph
     * mask: rotation from the principal axis, size from the extents, area matched to the original.
     * Arabic is a joined script: it keeps the target script's SFX face, no paint skew, and a straight
     * shaped baseline below instead of glyphs laid along a curved path.
     */
    private fun drawSfx(canvas: Canvas, box: IntRect, text: String, region: TextRegion, mask: GlyphMask?, cfg: TranslateConfig) {
        val p = paints.get()!!
        val tp = p.text; val sp = p.stroke
        val arabic = isArabicSfx(text, cfg.tgt)
        tp.typeface = if (arabic) StudioFonts.typeface(cfg.fontId, cfg.tgt, bold = false, italic = false, FontRole.SFX) else Fonts.sfx()
        sp.typeface = tp.typeface
        tp.textSkewX = if (arabic) 0f else -0.12f; sp.textSkewX = tp.textSkewX
        tp.letterSpacing = 0f; sp.letterSpacing = 0f
        tp.color = if (Raster.lum(region.fgColor) < 128) Color.BLACK else Color.WHITE
        sp.color = if (tp.color == Color.BLACK) Color.WHITE else Color.BLACK
        tp.textAlign = Paint.Align.CENTER; sp.textAlign = Paint.Align.CENTER
        val label = text.uppercase(Locale.forLanguageTag(cfg.tgt.code))

        val geom = mask?.let { MaskGeometry.of(it) }
        val cx = geom?.cx ?: box.centerX; val cy = geom?.cy ?: box.centerY
        var angle = geom?.angleDeg ?: (if (region.vertical) 90f else 0f)
        if (abs(angle) > 80f) angle = if (angle > 0) angle - 90f else angle + 90f // never lay text on its side
        val length = geom?.length ?: max(box.width, box.height).toFloat()
        val thickness = geom?.thickness ?: min(box.width, box.height).toFloat()

        // Start from the cross-axis extent and scale so the drawn glyph area approximates the mask area.
        tp.textSize = thickness.coerceIn(12f, 400f)
        var measured = tp.measureText(label)
        if (measured > length * 1.15f) tp.textSize *= length * 1.15f / measured
        if (geom != null) {
            measured = tp.measureText(label)
            val drawnArea = measured * tp.textSize * 0.55f
            val s = sqrt(geom.area / max(1f, drawnArea)).coerceIn(0.7f, 1.4f)
            tp.textSize *= s
        }
        sp.textSize = tp.textSize
        sp.strokeWidth = (tp.textSize * 0.14f).coerceIn(3f, 8f)

        canvas.save()
        canvas.rotate(angle, cx, cy)
        val baseline = cy - (tp.ascent() + tp.descent()) / 2f
        if (!arabic && geom != null && geom.isCurved) {
            val half = tp.measureText(label) / 2f + tp.textSize * 0.3f
            val bend = geom.curvature * half * half
            val path = Path().apply { moveTo(cx - half, baseline + bend); quadTo(cx, baseline - bend, cx + half, baseline + bend) }
            canvas.drawTextOnPath(label, path, 0f, 0f, sp)
            canvas.drawTextOnPath(label, path, 0f, 0f, tp)
        } else {
            canvas.drawText(label, cx, baseline, sp)
            canvas.drawText(label, cx, baseline, tp)
        }
        canvas.restore()
        tp.textSkewX = 0f; sp.textSkewX = 0f
        tp.textAlign = Paint.Align.LEFT; sp.textAlign = Paint.Align.LEFT
    }

    private fun darkOrLight(fg: Int) = if (Raster.lum(fg) < 128) Color.BLACK else Color.WHITE

    companion object {
        /** Arabic target or Arabic-script lettering needs joined-script-safe SFX drawing. */
        internal fun isArabicSfx(text: String, tgt: Lang): Boolean =
            tgt == Lang.AR || text.any { it in '\u0600'..'\u06FF' || it in '\u0750'..'\u077F' || it in '\u08A0'..'\u08FF' || it in '\uFB50'..'\uFDFF' || it in '\uFE70'..'\uFEFF' }

        /** A balloon found on erased pixels, in page pixels: rectangles text may go in, and its traced outline. */
        internal class BalloonShape(val boxes: List<IntRect>, val outline: List<Pair<Float, Float>>)

        /**
         * [balloon] (page pixels) on the erased [raster] (the crop at [cropRect]): the largest centred rectangle of each
         * shape in [BALLOON_ASPECTS] on its paper ([BalloonFit.shape]) and its outline. Null when the balloon is not in the
         * crop or its paper is not found from near its centre. The rectangles are not inset: [drawFitted] insets once.
         */
        internal fun balloonShapeOf(raster: Raster, cropRect: IntRect, balloon: IntRect): BalloonShape? {
            val b = balloon.intersect(cropRect)?.takeIf { !it.isEmpty } ?: return null
            val bx = b.left - cropRect.left; val by = b.top - cropRect.top
            if (bx + b.width > raster.width || by + b.height > raster.height) return null
            val px = IntArray(b.width * b.height)
            for (y in 0 until b.height) System.arraycopy(raster.argb, (by + y) * raster.width + bx, px, y * b.width, b.width)
            val s = BalloonFit.shape(px, b.width, b.height, BALLOON_ASPECTS, insetShare = 0f) ?: return null
            val boxes = s.boxes
                .filter { it.width >= MIN_BALLOON_BOX_PX && it.height >= MIN_BALLOON_BOX_PX }
                .map { r -> IntRect(b.left + r.left.toInt(), b.top + r.top.toInt(), b.left + r.right.toInt(), b.top + r.bottom.toInt()) }
            if (boxes.isEmpty()) return null
            return BalloonShape(boxes, s.outline.map { (x, y) -> (b.left + x) to (b.top + y) })
        }

        /** Width : height ratios tried inside a balloon (null: the box's own). */
        private val BALLOON_ASPECTS = listOf(null, 0.5f, 0.75f, 1f, 1.33f, 2f)

        /** A rectangle narrower or lower than this is no place to letter. */
        private const val MIN_BALLOON_BOX_PX = 16f

        /**
         * [fg] when it stands out from [bg]; otherwise the opposite of [bg]. (Not [darkOrLight] of the background:
         * that matches its tone, and a light-grey caption on a white mask came out white on white — a blank bar.)
         */
        internal fun panelInk(fg: Int, bg: Int): Int =
            if (abs(Raster.lum(fg) - Raster.lum(bg)) >= 100) fg else if (Raster.lum(bg) < 128) Color.WHITE else Color.BLACK

        /**
         * The widest run a line break may not split, by [width] of `[start, end)`: words between whitespace, and each
         * kanji / kana / fullwidth mark alone (Japanese and Chinese break between any two of them). A hyphen ends a
         * run, since the layout may break after it.
         */
        internal fun longestRun(text: String, width: (Int, Int) -> Float): Float {
            var best = 0f
            var start = -1
            for (i in text.indices) {
                val c = text[i]
                val cjk = breaksAnywhere(c)
                if (c.isWhitespace() || cjk) {
                    if (start >= 0) { best = max(best, width(start, i)); start = -1 }
                    if (cjk) best = max(best, width(i, i + 1))
                } else {
                    if (start < 0) start = i
                    if (c == '-') { best = max(best, width(start, i + 1)); start = -1 }
                }
            }
            if (start >= 0) best = max(best, width(start, text.length))
            return best
        }

        private fun breaksAnywhere(c: Char): Boolean {
            val b = Character.UnicodeBlock.of(c) ?: return false
            return b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS || b == Character.UnicodeBlock.HIRAGANA ||
                b == Character.UnicodeBlock.KATAKANA || b == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
                b == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS || b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
        }

        const val ENERGY_SCALE = 8
        const val LINE_SPACING = TextFit.LINE_SPACING
        /** Pixels the mask extends past the source text box, to cover anti-aliased edges. */
        const val MASK_PAD = 2
        /** Mask padding as a fraction of the source glyph size, so caption edges stay covered. */
        const val MASK_PAD_OF_GLYPH = 0.35f
        /** Hard cap on mask padding: an inflated glyph estimate must not inflate the white panel with it. */
        const val MAX_MASK_PAD = 24

        /** Mask padding for [fontSizePx] lettering in [box]: glyph-scaled, but never a panel of its own. */
        internal fun maskPad(fontSizePx: Float, box: IntRect): Int =
            max(MASK_PAD, (fontSizePx * MASK_PAD_OF_GLYPH).toInt())
                .coerceAtMost(MAX_MASK_PAD)
                .coerceAtMost(max(MASK_PAD, min(box.width, box.height) / 2))
        /** Fraction of a balloon's short side kept clear inside its box: balloons are round, boxes are not. */
        const val BALLOON_INSET = 0.14f
        /** Widest the balloon layout may get, as a multiple of the source text box (vertical Japanese is narrow). */
        const val BALLOON_MAX_WIDTH_X = 3.5f
        /** Tallest a balloon may be against its text box before it is a panel, not a balloon. */
        const val BALLOON_MAX_HEIGHT_X = 6f
        /** A vertical column widens rather than letter the translation below this fraction of the source glyph size (nor [MIN_LEGIBLE_PX]). */
        const val MIN_LEGIBLE_OF_SOURCE = 0.55f
        const val MIN_LEGIBLE_PX = 12f
        /** How far a vertical free-text column may widen for a horizontal translation. */
        const val MAX_WIDEN = 2.5f
        /** Extra lines of height a caption/free box may grow by to stay legible. */
        const val MAX_GROW_LINES = 1.2f

        /** One text height: how far layout room may reach past the source box on any side. */
        internal fun anchorSlack(region: TextRegion): Int = max(8, region.fontSizePx.toInt())

        /** [box] kept within [slack] of [source] on every side, still covering [source] itself. */
        internal fun anchored(box: IntRect, source: IntRect, slack: Int): IntRect =
            box.intersect(source.inflate(slack))?.union(source) ?: source
        /** Half-side of an effect's crop as a multiple of its longer side. */
        const val SFX_CROP_HALF = 0.75f
    }
}

/** The reader's sound-effect face; its lettering comes from [StudioFonts] (Settings › Fonts). */
object Fonts {
    private val sfx: Typeface by lazy { Typeface.create("sans-serif-black", Typeface.BOLD) }

    fun sfx(): Typeface = sfx
}

