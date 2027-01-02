package com.smnexstudio.panelglass.feature.studio.importer

import be.stef.rar.RarArchive
import com.smnexstudio.panelglass.core.model.ComicInfo
import com.smnexstudio.panelglass.feature.studio.StorageSpace
import org.apache.commons.compress.MemoryLimitException
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.zip.UnicodePathExtraField
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Reads a comic archive: zip (`.cbz`, `.zip`), 7z (`.cb7`, `.7z`) or RAR4/RAR5 (`.cbr`, `.rar`), told apart by their
 * first bytes, never by the file name. All are read through their index (the zip central directory, the 7z header,
 * the RAR headers), so entries whose sizes follow their data, Zip64, Deflate64 and names in another encoding than
 * UTF-8 all open. RAR is read only, never written: a translated comic still exports as CBZ. A multi-volume RAR set
 * is refused as unsupported (only the picked file is available), and an encrypted RAR is refused as encrypted; no
 * password is asked for.
 *
 * Entries go to the caller in archive order (it sorts them); `ComicInfo.xml` is parsed; `__MACOSX/`, hidden files and
 * known non-page files are left out silently; every other entry is offered as a page, so the caller decides from its
 * bytes whether it is an image (pages named `001`, `.jfif`, …). An archive inside the archive (`.cbz`, `.zip`, `.cb7`,
 * `.7z`, `.cbr`, `.rar`) is read once more, one level deep, its pages named under the inner archive's name so that
 * each becomes its own chapter folder (`FolderChapters`). Deeper ones are skipped.
 *
 * Entry names are only ever used to order and label pages, never as paths. Every byte unpacked counts against the
 * caps, so a zip bomb stops at the cap instead of filling the disk or spinning on the CPU; entries left out are never
 * unpacked at all. An inner archive is unpacked into [scratch] within what is left of the total cap, and deleted after.
 * The RAR reader pushes an entry's bytes out instead of handing over a stream, so a RAR entry is unpacked into
 * [scratch] under the same caps first and offered from there; the partial file is deleted when unpacking fails, so a
 * corrupt or checksum-failing entry is never offered half-read.
 */
class ArchiveReader(private val limits: ImportLimits, private val scratch: File) {

    enum class Format { ZIP, SEVEN_Z, RAR, UNKNOWN }

    /**
     * [onImage] gets each candidate page with a stream of its bytes; it may read it fully or not at all. [onSkip] gets
     * entries left out for a reason the user should see. [onComicInfo] gets every ComicInfo.xml with the folder its
     * pages are named under (`""` at the top, an inner archive's name for its own), so a pack of several series can
     * tell them apart. The caller owns [channel] and closes it. Returns the first ComicInfo found.
     */
    fun read(
        channel: SeekableByteChannel,
        onImage: (name: String, stream: InputStream) -> Unit,
        onSkip: (name: String, reason: SkipReason) -> Unit = { _, _ -> },
        onComicInfo: (folder: String, info: ComicInfo) -> Unit = { _, _ -> },
    ): ComicInfo? {
        val run = Run(onImage, onSkip, onComicInfo)
        run.archive(channel, prefix = "", depth = 0)
        return run.info
    }

    private inner class Run(
        val onImage: (String, InputStream) -> Unit,
        val onSkip: (String, SkipReason) -> Unit,
        val onComicInfo: (String, ComicInfo) -> Unit,
    ) {
        var info: ComicInfo? = null
        var entries = 0
        var pages = 0
        val total = Counter(limits.maxTotalBytes)

        fun archive(channel: SeekableByteChannel, prefix: String, depth: Int) {
            when (formatOf(channel)) {
                Format.SEVEN_Z -> sevenZ(channel, prefix, depth)
                Format.RAR -> rar(channel, prefix, depth)
                // Unknown first bytes may still be a zip with data in front of it (a self-extractor): its index is at the end.
                Format.ZIP, Format.UNKNOWN -> zip(channel, prefix, depth)
            }
        }

        private fun zip(channel: SeekableByteChannel, prefix: String, depth: Int) {
            val zf = try {
                ZipFile.builder().setSeekableByteChannel(channel).get()
            } catch (e: IOException) {
                throw ImportRefused(ImportRefused.Reason.NOT_AN_ARCHIVE)
            } catch (e: IllegalArgumentException) {
                throw ImportRefused(ImportRefused.Reason.NOT_AN_ARCHIVE)
            }
            // Not closed here: closing the ZipFile closes the channel, which the caller owns.
            val list = zf.entriesInPhysicalOrder.toList()
            if (entries + list.size > limits.maxEntries) throw ImportRefused(ImportRefused.Reason.TOO_MANY_ENTRIES)
            for (e in list) {
                countEntry()
                val name = nameOf(e)
                val kind = kindOf(name, e.isDirectory)
                if (kind == Kind.IGNORED) continue
                if (e.generalPurposeBit.usesEncryption() || e.generalPurposeBit.usesStrongEncryption()) {
                    throw ImportRefused(ImportRefused.Reason.ENCRYPTED_ARCHIVE)
                }
                if (!zf.canReadEntryData(e)) {
                    onSkip(prefix + name, SkipReason.UNSUPPORTED_COMPRESSION)
                    continue
                }
                entry(name, e.size, kind, prefix, depth) {
                    try {
                        zf.getInputStream(e)
                    } catch (x: IOException) {
                        throw ImportRefused(ImportRefused.Reason.NOT_AN_ARCHIVE)
                    }
                }
            }
        }

        private fun sevenZ(channel: SeekableByteChannel, prefix: String, depth: Int) {
            val sz = try {
                SevenZFile.builder()
                    .setSeekableByteChannel(channel)
                    .setMaxMemoryLimitKiB(MAX_7Z_MEMORY_KIB)
                    .setTryToRecoverBrokenArchives(false)
                    .get()
            } catch (e: PasswordRequiredException) {
                throw ImportRefused(ImportRefused.Reason.ENCRYPTED_ARCHIVE) // encrypted headers
            } catch (e: MemoryLimitException) {
                throw ImportRefused(ImportRefused.Reason.UNSUPPORTED_COMPRESSION)
            } catch (e: IOException) {
                throw ImportRefused(ImportRefused.Reason.NOT_AN_ARCHIVE)
            } catch (e: IllegalArgumentException) {
                throw ImportRefused(ImportRefused.Reason.NOT_AN_ARCHIVE)
            }
            // Not closed here: closing the SevenZFile closes the channel, which the caller owns.
            if (entries + sz.entries.count() > limits.maxEntries) throw ImportRefused(ImportRefused.Reason.TOO_MANY_ENTRIES)
            // Read in order, never by jumping to an entry: a solid archive is one compressed stream, and every jump
            // would decompress everything before it. The current entry's bytes come from the reader itself.
            val current = object : InputStream() {
                override fun read(): Int = sz.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = sz.read(b, off, len)
            }
            try {
                while (true) {
                    val e = sz.nextEntry ?: break
                    countEntry()
                    val name = e.name.orEmpty().replace('\\', '/')
                    val kind = kindOf(name, e.isDirectory || !e.hasStream())
                    if (kind == Kind.IGNORED) continue
                    // An unknown method is refused before it is read; AES is the 7z password protection.
                    val methods = runCatching { e.contentMethods.map { it.method } }.getOrNull()
                    when {
                        methods == null || methods.any { it == null } -> throw ImportRefused(ImportRefused.Reason.UNSUPPORTED_COMPRESSION)
                        methods.any { it == SevenZMethod.AES256SHA256 } -> throw ImportRefused(ImportRefused.Reason.ENCRYPTED_ARCHIVE)
                        methods.any { it !in SEVEN_Z_METHODS } -> throw ImportRefused(ImportRefused.Reason.UNSUPPORTED_COMPRESSION)
                    }
                    entry(name, e.size, kind, prefix, depth) { current }
                }
            } catch (e: ImportRefused) {
                throw e
            } catch (e: PasswordRequiredException) {
                throw ImportRefused(ImportRefused.Reason.ENCRYPTED_ARCHIVE)
            } catch (e: MemoryLimitException) {
                throw ImportRefused(ImportRefused.Reason.UNSUPPORTED_COMPRESSION)
            } catch (e: IOException) {
                if (StorageSpace.isFull(e)) throw e
                throw ImportRefused(ImportRefused.Reason.NOT_AN_ARCHIVE)
            }
        }

        private fun rar(channel: SeekableByteChannel, prefix: String, depth: Int) {
            val archive = try {
                RarArchive.open(channel, null)
            } catch (e: IOException) {
                throw ImportRefused(rarOpenReason(e))
            } catch (e: RuntimeException) {
                // A crafted header can trip the parser with more than an IOException; it is still just a bad archive.
                throw ImportRefused(ImportRefused.Reason.NOT_AN_ARCHIVE)
            }
            // Encrypted headers hide even the entry names; there is no password prompt in the import.
            if (archive.areHeadersLocked()) throw ImportRefused(ImportRefused.Reason.ENCRYPTED_ARCHIVE)
            // The RAR5 decoder window is capped before it allocates; an entry needing more is refused, not OOM-killed.
            archive.setMaxDictionarySize(MAX_RAR_DICTIONARY_BYTES)
            val list = archive.entries
            if (entries + list.size > limits.maxEntries) throw ImportRefused(ImportRefused.Reason.TOO_MANY_ENTRIES)
            // A solid entry decodes its predecessors internally, including ones left out here, so their declared
            // sizes have to fit the total cap before anything is unpacked; otherwise a left-out bomb still burns CPU.
            if (list.any { it.isSolid }) {
                var declared = 0L
                for (e in list) {
                    if (e.isDirectory) continue
                    val size = e.unpackedSize.coerceAtLeast(0)
                    if (size > limits.maxTotalBytes - declared) throw ImportRefused(ImportRefused.Reason.TOO_LARGE)
                    declared += size
                }
            }
            // Archive order, never sorted first: solid entries reuse the decoder state of the ones before them.
            for (e in list) {
                countEntry()
                val name = e.name.replace('\\', '/')
                val kind = kindOf(name, e.isDirectory)
                if (kind == Kind.IGNORED) continue
                if (archive.requiresPassword(e)) throw ImportRefused(ImportRefused.Reason.ENCRYPTED_ARCHIVE)
                when (kind) {
                    Kind.IGNORED -> Unit
                    Kind.COMIC_INFO -> {
                        // Oversized metadata is ignored without unpacking it, as an oversized zip ComicInfo is.
                        if (e.unpackedSize in 0..ComicInfo.MAX_BYTES.toLong()) {
                            val tmp = extractRar(archive, e, limits.maxFileBytes, countTotal = true)
                            try {
                                val parsed = tmp.inputStream().use { readComicInfo(it) }
                                if (parsed != null) {
                                    if (info == null) info = parsed
                                    onComicInfo(pageName(prefix, name).substringBeforeLast('/', ""), parsed)
                                }
                            } finally {
                                tmp.delete()
                            }
                        }
                    }
                    Kind.ARCHIVE -> if (depth > 0) {
                        onSkip(prefix + name, SkipReason.NESTED_ARCHIVE)
                    } else {
                        // Within what is left of the total cap; its own entries count again as they are read.
                        val tmp = extractRar(archive, e, limits.maxTotalBytes - total.n, countTotal = false)
                        try {
                            nestedRead(name, tmp)
                        } finally {
                            tmp.delete()
                        }
                    }
                    Kind.PAGE -> {
                        if (e.unpackedSize > limits.maxFileBytes) throw ImportRefused(ImportRefused.Reason.TOO_LARGE)
                        if (++pages > limits.maxPages) throw ImportRefused(ImportRefused.Reason.TOO_MANY_PAGES)
                        val tmp = extractRar(archive, e, limits.maxFileBytes, countTotal = true)
                        try {
                            tmp.inputStream().use { onImage(pageName(prefix, name), it) }
                        } finally {
                            tmp.delete()
                        }
                    }
                }
            }
        }

        /**
         * One RAR entry unpacked into [scratch] under the per-entry cap (and the total cap when [countTotal]), for
         * the caller to offer and delete. The reader verifies the entry as it streams, so a failure deletes the
         * partial file and refuses the import instead of offering half a page.
         */
        private fun extractRar(archive: RarArchive, e: RarArchive.Entry, max: Long, countTotal: Boolean): File {
            scratch.mkdirs()
            val tmp = File.createTempFile("rar-entry", ".bin", scratch)
            try {
                tmp.outputStream().buffered().use { out ->
                    archive.extract(e, CappedOutput(out, max, if (countTotal) total else null))
                }
            } catch (x: ImportRefused) {
                tmp.delete()
                throw x
            } catch (x: IOException) {
                tmp.delete()
                if (StorageSpace.isFull(x)) throw x
                throw ImportRefused(rarExtractReason(x))
            } catch (x: RuntimeException) {
                tmp.delete()
                throw ImportRefused(rarExtractReason(x))
            }
            return tmp
        }

        /** Why opening a RAR archive failed, from the reader's message; anything unrecognised is a damaged archive. */
        private fun rarOpenReason(e: Exception): ImportRefused.Reason {
            val m = e.message.orEmpty()
            return when {
                m.contains("Multi-volume", ignoreCase = true) -> ImportRefused.Reason.UNSUPPORTED_COMPRESSION
                m.contains("password", ignoreCase = true) || m.contains("encrypt", ignoreCase = true) ->
                    ImportRefused.Reason.ENCRYPTED_ARCHIVE
                m.contains("Unsupported", ignoreCase = true) -> ImportRefused.Reason.UNSUPPORTED_COMPRESSION
                else -> ImportRefused.Reason.NOT_AN_ARCHIVE
            }
        }

        /** Why unpacking one RAR entry failed; a corrupt entry makes the archive unreadable, not half-imported. */
        private fun rarExtractReason(e: Exception): ImportRefused.Reason {
            val m = e.message.orEmpty()
            return when {
                m.contains("password", ignoreCase = true) || m.contains("encrypt", ignoreCase = true) ->
                    ImportRefused.Reason.ENCRYPTED_ARCHIVE
                m.contains("Unsupported", ignoreCase = true) || m.contains("Multi-volume", ignoreCase = true) ||
                    m.contains("window", ignoreCase = true) -> ImportRefused.Reason.UNSUPPORTED_COMPRESSION
                else -> ImportRefused.Reason.UNREADABLE
            }
        }

        private fun countEntry() {
            if (++entries > limits.maxEntries) throw ImportRefused(ImportRefused.Reason.TOO_MANY_ENTRIES)
        }

        /** One entry of a known kind; [open] gives its bytes. Entries not read are never unpacked. */
        private fun entry(name: String, size: Long, kind: Kind, prefix: String, depth: Int, open: () -> InputStream) {
            when (kind) {
                Kind.IGNORED -> Unit
                Kind.COMIC_INFO -> open().use {
                    val parsed = readComicInfo(EntryStream(it, limits.maxFileBytes, total)) ?: return@use
                    if (info == null) info = parsed
                    onComicInfo(pageName(prefix, name).substringBeforeLast('/', ""), parsed)
                }
                Kind.ARCHIVE -> if (depth > 0) onSkip(prefix + name, SkipReason.NESTED_ARCHIVE) else nested(name, open)
                Kind.PAGE -> {
                    if (size > limits.maxFileBytes) throw ImportRefused(ImportRefused.Reason.TOO_LARGE)
                    if (++pages > limits.maxPages) throw ImportRefused(ImportRefused.Reason.TOO_MANY_PAGES)
                    open().use { onImage(pageName(prefix, name), EntryStream(it, limits.maxFileBytes, total)) }
                }
            }
        }

        /**
         * An archive inside the archive, unpacked into [scratch] within what is left of the total cap (its own entries
         * count again as they are read), then read with its name, less the extension, as the folder of its pages.
         */
        private fun nested(name: String, open: () -> InputStream) {
            val left = limits.maxTotalBytes - total.n
            scratch.mkdirs()
            val tmp = File.createTempFile("nested", ".bin", scratch)
            try {
                val copied = open().use { PageStager.copyCapped(it, tmp, left) }
                if (copied < 0) throw ImportRefused(ImportRefused.Reason.TOO_LARGE)
                nestedRead(name, tmp)
            } finally {
                tmp.delete()
            }
        }

        /** An inner archive already unpacked into [tmp], read under its name; the caller deletes [tmp]. */
        private fun nestedRead(name: String, tmp: File) {
            RandomAccessFile(tmp, "r").use { raf ->
                try {
                    archive(raf.channel, name.substringBeforeLast('.') + "/", depth = 1)
                } catch (e: ImportRefused) {
                    // A bad inner archive is one skipped chapter, not a failed import; the caps still stop everything.
                    val reason = when (e.reason) {
                        ImportRefused.Reason.TOO_LARGE, ImportRefused.Reason.TOO_MANY_ENTRIES,
                        ImportRefused.Reason.TOO_MANY_PAGES, ImportRefused.Reason.NO_SPACE -> throw e
                        ImportRefused.Reason.UNSUPPORTED_COMPRESSION -> SkipReason.UNSUPPORTED_COMPRESSION
                        else -> SkipReason.UNREADABLE
                    }
                    onSkip(name, reason)
                }
            }
        }

        private fun readComicInfo(body: InputStream): ComicInfo? {
            val bytes = body.readAtMost(ComicInfo.MAX_BYTES + 1)
            if (bytes.size > ComicInfo.MAX_BYTES) return null
            return ComicInfo.parse(String(bytes, Charsets.UTF_8).removePrefix("﻿"))
        }
    }

    private enum class Kind { IGNORED, COMIC_INFO, ARCHIVE, PAGE }

    /** Counts bytes against the archive's total cap. */
    private class Counter(val max: Long) {
        var n = 0L
        fun add(k: Int) {
            n += k
            if (n > max) throw ImportRefused(ImportRefused.Reason.TOO_LARGE)
        }
    }

    /** One entry's bytes; more than the per-entry cap refuses the archive, and every byte counts toward the total. */
    private class EntryStream(input: InputStream, private val max: Long, private val total: Counter) : FilterInputStream(input) {
        private var n = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) count(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val r = super.read(b, off, len)
            if (r > 0) count(r)
            return r
        }

        override fun skip(n: Long): Long {
            // Skipping still unpacks; read so it is counted.
            val buf = ByteArray(minOf(n, 8192L).toInt().coerceAtLeast(1))
            val r = read(buf, 0, buf.size)
            return if (r < 0) 0 else r.toLong()
        }

        /** The reader closes the entry's stream itself. */
        override fun close() = Unit

        private fun count(k: Int) {
            n += k
            if (n > max) throw ImportRefused(ImportRefused.Reason.TOO_LARGE)
            total.add(k)
        }
    }

    /** One RAR entry being unpacked; more than the per-entry cap refuses the archive, and every byte may count toward the total. */
    private class CappedOutput(output: OutputStream, private val max: Long, private val total: Counter?) :
        FilterOutputStream(output) {
        private var n = 0L

        override fun write(b: Int) {
            count(1)
            super.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            count(len)
            super.write(b, off, len)
        }

        private fun count(k: Int) {
            n += k
            if (n > max) throw ImportRefused(ImportRefused.Reason.TOO_LARGE)
            total?.add(k)
        }
    }

    companion object {
        /** 7z decoders allocate their dictionary (LZMA "ultra" presets: 64 MB and more); an archive needing more is refused. */
        const val MAX_7Z_MEMORY_KIB = 192 * 1024

        /** The RAR5 decoder window cap: comic pages need far less, and a crafted dictionary must not allocate gigabytes. */
        const val MAX_RAR_DICTIONARY_BYTES = 128L * 1024 * 1024

        private val ARCHIVE_EXT = setOf("cbz", "zip", "cb7", "7z", "cbr", "rar")

        /**
         * Files archivers, scanners and readers put beside the pages: never offered as pages, never listed as skipped.
         * `tmp` / `part` / `crdownload`: unfinished downloads a reader app (Mihon) leaves in its folders.
         */
        private val NOT_PAGES = setOf(
            "xml", "txt", "nfo", "json", "md", "htm", "html", "url", "ini", "db", "log", "csv", "yml", "yaml",
            "sfv", "md5", "sha1", "sha256", "opf", "ncx", "css", "js", "nomedia", "par2", "torrent",
            "tmp", "part", "crdownload",
        )

        private val SEVEN_Z_METHODS = setOf(
            SevenZMethod.COPY, SevenZMethod.LZMA, SevenZMethod.LZMA2, SevenZMethod.DEFLATE, SevenZMethod.DEFLATE64,
            SevenZMethod.BZIP2, SevenZMethod.BCJ_X86_FILTER, SevenZMethod.BCJ_PPC_FILTER, SevenZMethod.BCJ_IA64_FILTER,
            SevenZMethod.BCJ_ARM_FILTER, SevenZMethod.BCJ_ARM_THUMB_FILTER, SevenZMethod.BCJ_SPARC_FILTER,
            SevenZMethod.DELTA_FILTER,
        )

        private val SEVEN_Z_MAGIC = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
        private val RAR_MAGIC = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)

        /** The archive's format from its first bytes; the channel is left at position 0. */
        fun formatOf(channel: SeekableByteChannel): Format {
            val head = ByteBuffer.allocate(8)
            channel.position(0)
            while (head.hasRemaining() && channel.read(head) > 0) Unit
            channel.position(0)
            val b = head.array()
            val n = head.position()
            fun starts(p: ByteArray) = n >= p.size && p.indices.all { b[it] == p[it] }
            val pk = n >= 4 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte()
            return when {
                // Local file header, empty archive, spanned-archive marker.
                pk && ((b[2].toInt() == 3 && b[3].toInt() == 4) || (b[2].toInt() == 5 && b[3].toInt() == 6) || (b[2].toInt() == 7 && b[3].toInt() == 8)) -> Format.ZIP
                starts(SEVEN_Z_MAGIC) -> Format.SEVEN_Z
                starts(RAR_MAGIC) -> Format.RAR
                else -> Format.UNKNOWN
            }
        }

        private fun kindOf(name: String, directory: Boolean): Kind {
            val leaf = name.substringAfterLast('/')
            val ext = leaf.substringAfterLast('.', "").lowercase()
            return when {
                directory || leaf.isEmpty() || skipped(name) -> Kind.IGNORED
                leaf.equals("ComicInfo.xml", ignoreCase = true) -> Kind.COMIC_INFO
                ext in ARCHIVE_EXT -> Kind.ARCHIVE
                ext in NOT_PAGES || leaf.equals("Thumbs.db", ignoreCase = true) -> Kind.IGNORED
                else -> Kind.PAGE
            }
        }

        /** macOS resource forks and hidden files. */
        fun skipped(name: String): Boolean {
            val parts = name.split('/').filter { it.isNotEmpty() }
            return parts.any { it == "__MACOSX" } || parts.lastOrNull()?.startsWith(".") == true
        }

        /** A page's name: inside an inner archive, its own folders flattened under the inner archive's name. */
        internal fun pageName(prefix: String, name: String): String =
            if (prefix.isEmpty()) name else prefix + name.trimStart('/').replace('/', ' ')

        /**
         * A zip entry's name. The UTF-8 flag or a Unicode path field is trusted; otherwise the raw bytes are read as
         * UTF-8 when they are valid UTF-8 (many tools write it without the flag), then as Shift_JIS (Japanese archives),
         * then GB18030, then Latin-1. Digits and Latin letters come out the same in all of them, so page order holds
         * even when a guess is wrong.
         */
        internal fun nameOf(e: ZipArchiveEntry): String {
            val decoded = if (e.generalPurposeBit.usesUTF8ForNames() || e.getExtraField(UnicodePathExtraField.UPATH_ID) != null) {
                e.name
            } else decodeName(e.rawName ?: e.name.toByteArray(Charsets.UTF_8))
            return decoded.replace('\\', '/')
        }

        internal fun decodeName(raw: ByteArray): String {
            for (cs in NAME_CHARSETS) {
                val c = runCatching { Charset.forName(cs) }.getOrNull() ?: continue
                try {
                    return c.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(raw))
                        .toString()
                } catch (_: CharacterCodingException) {
                }
            }
            return String(raw, Charsets.ISO_8859_1)
        }

        private val NAME_CHARSETS = listOf("UTF-8", "Shift_JIS", "GB18030")
    }
}

/**
 * Up to [n] bytes, fewer only at the end of the stream. `InputStream.readNBytes` would do, but it is API 33 and the
 * app runs from 31: on Android 12 it is a NoSuchMethodError.
 */
internal fun InputStream.readAtMost(n: Int): ByteArray {
    val buf = ByteArray(n)
    var got = 0
    while (got < n) {
        val r = read(buf, got, n - got)
        if (r < 0) break
        got += r
    }
    return if (got == n) buf else buf.copyOf(got)
}
