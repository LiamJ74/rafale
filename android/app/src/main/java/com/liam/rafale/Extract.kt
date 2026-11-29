package com.liam.rafale

import androidx.annotation.StringRes
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** Échec d'extraction, message localisé côté Android ([res] + [arg]). */
class ExtractException(@StringRes val res: Int, val arg: String? = null) : IOException("extract $res ${arg ?: ""}")

/**
 * Extraction automatique (.zip, .7z, .rar 4) dans un dossier du même nom à côté de l'archive.
 * Chemins « ../ » ou absolus refusés (zip-slip), espace libre vérifié avant et pendant l'écriture.
 */
object Extract {
    private const val MARGIN = 64L shl 20    // on laisse toujours 64 Mo libres

    fun isArchive(name: String) = name.substringAfterLast('.', "").lowercase() in setOf("zip", "7z", "rar")

    /** Archive en plusieurs parties (.part2.rar, .z01, .r00 à côté…) : ignorée. */
    fun multipart(f: File): Boolean {
        val n = f.name.lowercase()
        val base = f.name.substringBeforeLast('.')
        return Regex("\\.part\\d+\\.rar$").containsMatchIn(n) ||
            listOf("z01", "r00", "Z01", "R00").any { File(f.parentFile, "$base.$it").exists() }
    }

    /** Extrait [f] ; renvoie le dossier créé (effacé en cas d'échec). */
    fun run(f: File): File {
        val out = unique(File(f.parentFile, f.name.substringBeforeLast('.')))
        val budget = f.absoluteFile.parentFile!!.usableSpace - MARGIN
        try {
            when (f.extension.lowercase()) {
                "zip" -> zip(f, out, budget)
                "7z" -> sevenZ(f, out, budget)
                "rar" -> rar(f, out, budget)
                else -> throw ExtractException(R.string.extract_err_format)
            }
        } catch (e: Throwable) {
            out.deleteRecursively(); throw e
        }
        return out
    }

    /** Fichier de destination d'une entrée ; refuse ce qui sortirait de [out]. */
    fun target(out: File, name: String): File {
        val n = name.replace('\\', '/')
        if (n.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(n) || n.split('/').any { it == ".." })
            throw ExtractException(R.string.extract_err_unsafe, name)
        val f = File(out, n)
        if (!f.canonicalPath.startsWith(out.canonicalPath + File.separator)) throw ExtractException(R.string.extract_err_unsafe, name)
        return f
    }

    private fun unique(d: File): File {
        if (!d.exists()) return d
        var i = 1
        while (true) { val c = File(d.parentFile, "${d.name} ($i)"); if (!c.exists()) return c; i++ }
    }

    private fun need(declared: Long, budget: Long) {
        if (declared > budget) throw ExtractException(R.string.extract_err_space, "${declared shr 20} Mo")
    }

    /** Écriture d'une entrée avec le compteur global (une archive peut mentir sur ses tailles). */
    private class Writer(val out: File, val budget: Long) {
        var written = 0L
        fun dir(name: String) { target(out, name).mkdirs() }
        fun file(name: String, copy: (OutputStream) -> Unit) {
            val f = target(out, name)
            f.parentFile?.mkdirs()
            f.outputStream().use { os -> copy(object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    written += len
                    if (written > budget) throw ExtractException(R.string.extract_err_space, "${written shr 20} Mo")
                    os.write(b, off, len)
                }
            }) }
        }
    }

    private fun zip(f: File, out: File, budget: Long) {
        java.util.zip.ZipFile(f).use { z ->
            need(z.entries().asSequence().sumOf { it.size.coerceAtLeast(0) }, budget)
            val w = Writer(out.apply { mkdirs() }, budget)
            for (e in z.entries()) {
                if (e.isDirectory) w.dir(e.name) else w.file(e.name) { os -> z.getInputStream(e).use { it.copyTo(os, 1 shl 16) } }
            }
        }
    }

    private fun sevenZ(f: File, out: File, budget: Long) {
        try {
            org.apache.commons.compress.archivers.sevenz.SevenZFile.builder().setFile(f).get().use { z ->
                need(z.entries.sumOf { it.size }, budget)
                val w = Writer(out.apply { mkdirs() }, budget)
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.isDirectory) { w.dir(e.name); continue }
                    w.file(e.name) { os -> while (true) { val n = z.read(buf); if (n < 0) break; os.write(buf, 0, n) } }
                }
            }
        } catch (e: org.apache.commons.compress.PasswordRequiredException) {
            throw ExtractException(R.string.extract_err_password)
        }
    }

    private fun rar(f: File, out: File, budget: Long) {
        val a = try { com.github.junrar.Archive(f) }
            catch (e: com.github.junrar.exception.UnsupportedRarV5Exception) { throw ExtractException(R.string.extract_err_rar5) }
        a.use {
            if (a.isEncrypted || a.fileHeaders.any { it.isEncrypted }) throw ExtractException(R.string.extract_err_password)
            need(a.fileHeaders.sumOf { it.fullUnpackSize.coerceAtLeast(0) }, budget)
            val w = Writer(out.apply { mkdirs() }, budget)
            for (h in a.fileHeaders) {
                if (h.isDirectory) w.dir(h.fileName) else w.file(h.fileName) { os -> a.extractFile(h, os) }
            }
        }
    }
}
