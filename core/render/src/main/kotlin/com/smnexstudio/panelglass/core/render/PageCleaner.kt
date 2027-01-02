package com.smnexstudio.panelglass.core.render

import android.graphics.Bitmap
import com.smnexstudio.panelglass.core.model.Bubble
import com.smnexstudio.panelglass.core.model.BrushMode
import com.smnexstudio.panelglass.core.model.BrushStroke
import com.smnexstudio.panelglass.core.model.GlyphMask
import com.smnexstudio.panelglass.core.model.IntRect
import com.smnexstudio.panelglass.core.model.RegionKind
import com.smnexstudio.panelglass.core.model.SfxEditMode
import com.smnexstudio.panelglass.core.model.TextRegion
import com.smnexstudio.panelglass.core.ocr.Inpainter
import com.smnexstudio.panelglass.core.ocr.raster.Raster
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The Studio's clean layer (docs/STUDIO_PLAN.md › Cleanup): the original page with the source text removed, then the
 * user's brush strokes applied. Rebuilt from scratch every time (original + bubbles + strokes), so it is never edited
 * in place and an undo only has to change the inputs.
 *
 * Per bubble, the reader's [TextEraser] runs on a crop around it (flood fill inside a balloon, halo fill or inpaint on
 * art) and only pixels inside the bubble's polygon are taken. Where the eraser refuses (busy art it would smear), the
 * text's footprint is masked flat inside the polygon, as the reader does. A brush stroke then inpaints what it covers
 * ([BrushMode.CLEAN]) or brings the original back ([BrushMode.RESTORE]); later strokes win. LaMa (phase 4b) will
 * replace the inpaint where it is installed.
 */
@Singleton
class PageCleaner @Inject constructor(private val eraser: TextEraser, private val inpainter: Inpainter) {

    fun clean(original: Bitmap, bubbles: List<Bubble>, strokes: List<BrushStroke>): Bitmap {
        val w = original.width
        val h = original.height
        val px = IntArray(w * h)
        original.getPixels(px, 0, w, 0, 0, w, h)
        val out = clean(Raster(w, h, px), bubbles, strokes)
        return Bitmap.createBitmap(out.argb, w, h, Bitmap.Config.ARGB_8888)
    }

    /** The same on plain pixels: what the unit tests run. [original] is not changed. */
    fun clean(original: Raster, bubbles: List<Bubble>, strokes: List<BrushStroke>): Raster {
        val out = original.copy()
        for (b in bubbles) if (cleans(b)) cleanBubble(out, b)
        for (s in strokes) applyStroke(out, original, s)
        return out
    }

    /** Dismissed bubbles and sound effects not set to Replace keep their original pixels. */
    fun cleans(b: Bubble): Boolean =
        !b.ignored && b.polygon.size >= 3 && (b.kind != RegionKind.SFX || b.sfx?.mode == SfxEditMode.REPLACE)

    private fun cleanBubble(out: Raster, b: Bubble) {
        val poly = b.polygon
        val bounds = PolygonFit.bounds(poly)
        val shape = IntRect(floor(bounds.left).toInt(), floor(bounds.top).toInt(), ceil(bounds.right).toInt(), ceil(bounds.bottom).toInt())
            .clamp(out.width, out.height)
        if (shape.isEmpty) return
        // The detected region keeps the colours and glyph size the eraser needs; a drawn bubble gets one from its shape.
        val region = (b.region ?: TextRegion(bbox = shape, kind = b.kind, text = b.sourceText, container = shape))
            .let { r -> r.copy(bbox = (r.bbox.intersect(shape) ?: shape)) }
        // A caption/free-text polygon is often the tight detector box. Clipping the erase/mask to
        // it discarded glyph parts the eraser had found in the container (a second line, an
        // outline), leaving English residue beside the Arabic. Balloons keep their polygon;
        // lettering on art may clean its container footprint.
        val container = region.container
        val footprintBase = if (container == null || container.width > region.bbox.width * 3 ||
            container.height > max(region.bbox.height * 5, (region.fontSizePx * 7).roundToInt())
        ) region.bbox else container
        val ballooned = b.kind == RegionKind.SFX || (b.kind == RegionKind.ENCLOSED && container != null)
        val footprint = if (ballooned) shape else footprintBase
                .inflate(
                    max(RegionRenderer.maskPad(region.fontSizePx, region.bbox), (region.fontSizePx * 0.75f).roundToInt()),
                    max(RegionRenderer.maskPad(region.fontSizePx, region.bbox), (region.fontSizePx * 1.6f).roundToInt()),
                )
                .clamp(out.width, out.height)
        fun allowed(x: Int, y: Int) = PolygonFit.contains(poly, x + 0.5f, y + 0.5f) ||
            (!ballooned && footprint.contains(x, y))
        val pad = max(8, (region.fontSizePx * 0.4f).roundToInt())
        val cropRect = shape.union(region.bbox).union(footprint).inflate(pad).clamp(out.width, out.height)
        val crop = RasterCrop.of(out, cropRect)
        val result = eraser.erase(crop, cropRect, region)
        // A plain balloon's flat fill is exact; anything over art (free text, a replaced effect, a halo or ray fill)
        // goes to LaMa when it is installed, on exactly the pixels the eraser decided were text.
        // A sound effect's lettering carries thick outlines the glyph test does not count: its mask grows with it.
        val grow = if (b.kind == RegionKind.SFX) max(LAMA_GROW, (region.fontSizePx * SFX_GROW_OF_GLYPH).roundToInt()) else LAMA_GROW
        if (inpainter.available && result.method != EraseResult.Method.CONTAINER_FILL &&
            lama(out, crop, cropRect, result, grow) { x, y -> allowed(x, y) }
        ) return
        if (result.erased) {
            for (y in cropRect.top until cropRect.bottom) for (x in cropRect.left until cropRect.right) {
                if (allowed(x, y)) out.set(x, y, result.raster[x - cropRect.left, y - cropRect.top])
            }
        } else {
            // The flat mask takes the colour the lettering sat on, free text included (as the reader
            // does): a plain white panel under white caption ink read as a blank strip, because the
            // Studio letters in an ink chosen against the region's ground, not against white.
            val pad = if (ballooned) RegionRenderer.maskPad(region.fontSizePx, region.bbox)
                else max(RegionRenderer.maskPad(region.fontSizePx, region.bbox), (region.fontSizePx * 0.75f).roundToInt())
            // Erase refused: the mask must cover the whole caption footprint, not only the OCR
            // box, or the Arabic is lettered over the residue outside it.
            val box = if (ballooned) region.bbox.inflate(pad).clamp(out.width, out.height) else footprint
            // region.bgColor is averaged over the text box itself, so it carries the lettering's own tint (a caption
            // on a pale-yellow panel was masked in a yellow that read as a painted block). The ring just outside the
            // box is the ground the lettering sat on.
            val color = ringColor(crop, cropRect, box) ?: (region.bgColor or 0xFF000000.toInt())
            maskFlat(out, box, color) { x, y -> allowed(x, y) }
        }
    }

    /**
     * Median colour of the ring just outside [box] in [crop], whose top-left corner is [cropRect] on the page: the
     * ground the lettering sat on. A median resists the outline and the glyph edges a mean would pull in. Null when
     * the ring is too small or too little of it falls inside the crop to judge.
     */
    private fun ringColor(crop: Raster, cropRect: IntRect, box: IntRect): Int? {
        val local = box.offset(-cropRect.left, -cropRect.top)
        val band = max(2, min(RING_MAX, local.height / 4))
        val outer = local.inflate(band)
        val left = max(0, outer.left); val top = max(0, outer.top)
        val right = min(crop.width, outer.right); val bottom = min(crop.height, outer.bottom)
        if (right - left < 2 || bottom - top < 2) return null
        val r = ArrayList<Int>(); val g = ArrayList<Int>(); val b = ArrayList<Int>()
        for (y in top until bottom) for (x in left until right) {
            if (local.contains(x, y)) continue
            val c = crop[x, y]
            r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
        }
        if (r.size < RING_MIN_SAMPLES) return null
        return Raster.rgb(median(r), median(g), median(b)) or 0xFF000000.toInt()
    }

    private fun median(values: MutableList<Int>): Int {
        values.sort()
        return values[values.size / 2]
    }

    /**
     * [color] over the whole [box]. No feather: fading the edge blends the source glyphs back
     * through the mask, which is exactly the English residue this fallback exists to remove.
     */
    private fun maskFlat(out: Raster, box: IntRect, color: Int, allowed: (Int, Int) -> Boolean) {
        for (y in box.top until box.bottom) for (x in box.left until box.right) {
            if (allowed(x, y)) out.set(x, y, color)
        }
    }

    /**
     * Fills with LaMa what the eraser changed (or, when it refused, the text box), grown by [growBy] pixels and kept
     * inside the bubble's polygon. False when there was nothing to fill or the model did not run.
     */
    private fun lama(
        out: Raster, crop: Raster, cropRect: IntRect, result: EraseResult, growBy: Int,
        allowed: (Int, Int) -> Boolean,
    ): Boolean {
        val mask = GlyphMask.empty(0, 0, crop.width, crop.height)
        var any = false
        for (y in 0 until crop.height) for (x in 0 until crop.width) {
            val inside = allowed(cropRect.left + x, cropRect.top + y)
            if (inside && (!result.erased || result.raster[x, y] != crop[x, y])) { mask.set(x, y, true); any = true }
        }
        if (!any) return false
        val grown = grow(mask, growBy)
        // Grown pixels stay inside the polygon too.
        for (y in 0 until crop.height) for (x in 0 until crop.width) {
            if (grown[x, y] && !allowed(cropRect.left + x, cropRect.top + y)) grown.set(x, y, false)
        }
        val work = crop.copy()
        if (!inpainter.inpaint(work, grown)) return false
        for (y in 0 until crop.height) for (x in 0 until crop.width) if (grown[x, y]) out.set(cropRect.left + x, cropRect.top + y, work[x, y])
        return true
    }

    /** [m] dilated by [r] pixels (a square neighbourhood). */
    private fun grow(m: GlyphMask, r: Int): GlyphMask {
        val g = GlyphMask.empty(0, 0, m.width, m.height)
        for (y in 0 until m.height) for (x in 0 until m.width) if (m[x, y]) {
            for (dy in -r..r) for (dx in -r..r) {
                val nx = x + dx; val ny = y + dy
                if (nx in 0 until m.width && ny in 0 until m.height) g.set(nx, ny, true)
            }
        }
        return g
    }

    /** Calls [f] for every pixel centre of [within] that lies inside [poly]. */
    private inline fun forEachInside(poly: List<com.smnexstudio.panelglass.core.model.Pt>, within: IntRect, f: (Int, Int) -> Unit) {
        for (y in within.top until within.bottom) for (x in within.left until within.right) {
            if (PolygonFit.contains(poly, x + 0.5f, y + 0.5f)) f(x, y)
        }
    }

    private fun applyStroke(out: Raster, original: Raster, s: BrushStroke) {
        val mask = StrokeMask.of(s, out.width, out.height) ?: return
        val area = mask.bounds
        when (s.mode) {
            BrushMode.RESTORE -> {
                for (y in 0 until mask.height) for (x in 0 until mask.width) {
                    if (mask[x, y]) out.set(area.left + x, area.top + y, original[area.left + x, area.top + y])
                }
            }
            BrushMode.CLEAN -> {
                // Inpaint a crop around the stroke (rays need unmasked pixels to reach), then write the stroke back.
                val reach = INPAINT_REACH
                val cropRect = area.inflate(reach).clamp(out.width, out.height)
                val crop = RasterCrop.of(out, cropRect)
                val local = GlyphMask.empty(0, 0, crop.width, crop.height)
                for (y in 0 until mask.height) for (x in 0 until mask.width) {
                    if (mask[x, y]) local.set(area.left + x - cropRect.left, area.top + y - cropRect.top, true)
                }
                // LaMa where it is installed (it sees the art around the stroke); the ray fill otherwise.
                if (!inpainter.inpaint(crop, local)) RayInpainter.inpaint(crop, local, reach)
                for (y in 0 until mask.height) for (x in 0 until mask.width) {
                    if (mask[x, y]) out.set(area.left + x, area.top + y, crop[area.left + x - cropRect.left, area.top + y - cropRect.top])
                }
            }
        }
    }

    companion object {
        /** How far an inpaint ray reaches for a pixel to copy (page pixels). */
        const val INPAINT_REACH = 64
        /** Pixels LaMa's mask reaches past the text the eraser found (anti-aliased edges, outlines). */
        const val LAMA_GROW = 3
        /** A sound effect's mask grows by this share of its glyph size (its outline is about that thick). */
        const val SFX_GROW_OF_GLYPH = 0.2f
        /** Thickness cap of the ring sampled for the flat mask's colour (page pixels). */
        const val RING_MAX = 8
        /** Fewest ring samples that make a colour worth trusting; below it the region's own ground is used. */
        const val RING_MIN_SAMPLES = 8
    }
}

/** A brush stroke as a bit mask: discs of the stroke's radius stamped along its polyline. Pure. */
object StrokeMask {
    fun of(s: BrushStroke, pageW: Int, pageH: Int): GlyphMask? {
        if (s.points.isEmpty() || s.radius <= 0f) return null
        val r = s.radius
        val left = max(0, floor(s.points.minOf { it.x } - r).toInt())
        val top = max(0, floor(s.points.minOf { it.y } - r).toInt())
        val right = min(pageW, ceil(s.points.maxOf { it.x } + r).toInt() + 1)
        val bottom = min(pageH, ceil(s.points.maxOf { it.y } + r).toInt() + 1)
        if (right <= left || bottom <= top) return null
        val mask = GlyphMask.empty(left, top, right - left, bottom - top)
        fun stamp(cx: Float, cy: Float) {
            val x0 = max(left, floor(cx - r).toInt()); val x1 = min(right - 1, ceil(cx + r).toInt())
            val y0 = max(top, floor(cy - r).toInt()); val y1 = min(bottom - 1, ceil(cy + r).toInt())
            for (y in y0..y1) for (x in x0..x1) {
                if (hypot(x + 0.5f - cx, y + 0.5f - cy) <= r) mask.set(x - left, y - top, true)
            }
        }
        stamp(s.points[0].x, s.points[0].y)
        for (i in 1 until s.points.size) {
            val a = s.points[i - 1]
            val b = s.points[i]
            val steps = max(1, (hypot(b.x - a.x, b.y - a.y) / max(1f, r / 2f)).toInt())
            for (k in 1..steps) {
                val t = k / steps.toFloat()
                stamp(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
            }
        }
        return mask
    }
}

/** A copy of [rect] of a raster, in the crop's own coordinates. */
internal object RasterCrop {
    fun of(r: Raster, rect: IntRect): Raster {
        val out = IntArray(rect.width * rect.height)
        for (y in 0 until rect.height) System.arraycopy(r.argb, (rect.top + y) * r.width + rect.left, out, y * rect.width, rect.width)
        return Raster(rect.width, rect.height, out)
    }
}
