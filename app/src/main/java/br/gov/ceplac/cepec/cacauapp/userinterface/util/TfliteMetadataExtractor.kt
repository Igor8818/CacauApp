package br.gov.ceplac.cepec.cacauapp.userinterface.util

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.min

/**
 * Extração de metadados TFLite (FlatBuffer `TFL3`, ZIP embutido e blocos Ultralytics `names`/`task`).
 */
object TfliteMetadataExtractor {

    val DEFAULT_4CLASS_DOENCA_LABELS = listOf("PodridaoParda", "Moniliase", "Sadio", "VassouraBruxa")

    fun isTfliteFlatBuffer(bytes: ByteArray): Boolean {
        return bytes.size >= 8 && String(bytes, 4, 4, Charsets.US_ASCII) == "TFL3"
    }

    fun extrairLabelsDeAsset(context: Context, assetName: String): List<String> {
        return try {
            val targetFile = File(context.cacheDir, assetName)
            val assetFd = try { context.assets.openFd(assetName) } catch (_: Exception) { null }
            val assetLen = assetFd?.length ?: -1L
            assetFd?.close()
            if (!targetFile.exists() || (assetLen > 0L && targetFile.length() != assetLen)) {
                context.assets.open(assetName).use { input ->
                    FileOutputStream(targetFile).use { output -> input.copyTo(output) }
                }
            }
            extractLabelsFromFile(targetFile)
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal fun extrairTaskMetadadosUltralytics(textoAscii: String): String? {
        val match = Regex("""(?im)\btask\s*:\s*['"]?(detect|segment|obb|classify|pose)['"]?""").find(textoAscii)
        return match?.groupValues?.get(1)?.lowercase(Locale.ROOT)
    }

    internal fun extrairTaskDeArquivo(file: File): String? {
        return try {
            val tamanho = file.length()
            val bytesLer = min(tamanho, 262_144L).toInt()
            if (bytesLer <= 16) return null
            val tail = ByteArray(bytesLer)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(tamanho - bytesLer)
                raf.readFully(tail)
            }
            extrairTaskMetadadosUltralytics(String(tail, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseLabelsDeTextoOuYaml(conteudo: String, nomeArquivo: String = ""): List<String> {
        val texto = conteudo.trim()
        if (texto.isEmpty()) return emptyList()

        val ehYaml = nomeArquivo.endsWith(".yaml", ignoreCase = true) ||
            nomeArquivo.endsWith(".yml", ignoreCase = true) ||
            Regex("""(?m)^\s*names\s*:""").containsMatchIn(texto)

        if (ehYaml) {
            val dictLabels = extrairLabelsMetadadosUltralytics(texto)
            if (dictLabels.isNotEmpty()) return dictLabels

            val inlineListMatch = Regex("""(?m)^\s*names\s*:\s*\[([^\]]+)\]""").find(texto)
            if (inlineListMatch != null) {
                val itens = inlineListMatch.groupValues[1]
                    .split(",")
                    .map { it.trim().trim('\'', '"').trim() }
                    .filter { it.isNotEmpty() }
                if (itens.isNotEmpty()) return itens
            }

            val linhas = texto.lines()
            val idxNames = linhas.indexOfFirst { Regex("""^\s*names\s*:\s*(#.*)?$""").matches(it) }
            if (idxNames >= 0) {
                val pares = linkedMapOf<Int, String>()
                val listaSeq = mutableListOf<String>()
                for (i in (idxNames + 1) until linhas.size) {
                    val raw = linhas[i]
                    val trim = raw.trim()
                    if (trim.isEmpty() || trim.startsWith("#")) continue
                    if (!raw.startsWith(" ") && !raw.startsWith("\t") && !trim.startsWith("-")) break

                    val mMap = Regex("""^\s*(\d{1,3})\s*:\s*['"]?([^'"#\r\n]+?)['"]?\s*(?:#.*)?$""").find(raw)
                    if (mMap != null) {
                        val idx = mMap.groupValues[1].toIntOrNull()
                        val nome = mMap.groupValues[2].trim()
                        if (idx != null && nome.isNotEmpty()) pares[idx] = nome
                        continue
                    }
                    val mItem = Regex("""^\s*-\s*['"]?([^'"#\r\n]+?)['"]?\s*(?:#.*)?$""").find(raw)
                    if (mItem != null) {
                        val nome = mItem.groupValues[1].trim()
                        if (nome.isNotEmpty()) listaSeq.add(nome)
                    }
                }
                if (pares.isNotEmpty()) {
                    val maxIdx = pares.keys.maxOrNull() ?: 0
                    return (0..maxIdx).mapNotNull { pares[it] }
                }
                if (listaSeq.isNotEmpty()) return listaSeq
            }
        }

        return texto.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
    }

    internal fun extrairLabelsMetadadosUltralytics(textoAscii: String): List<String> {
        val idxNames = textoAscii.indexOf("names")
        val janela = if (idxNames >= 0) {
            textoAscii.substring(idxNames, min(textoAscii.length, idxNames + 8192))
        } else {
            textoAscii
        }
        val regexBloco = Regex("""\{([^{}]{3,4096})\}""")
        val parRegex = Regex("""['"]?(\d{1,3})['"]?\s*:\s*['"]([^'"]{1,80})['"]""")

        for (match in regexBloco.findAll(janela)) {
            val pares = mutableMapOf<Int, String>()
            parRegex.findAll(match.groupValues[1]).forEach { m ->
                val idx = m.groupValues[1].toIntOrNull()
                val nome = m.groupValues[2].trim()
                if (idx != null && idx in 0..200 && nome.isNotEmpty() && nome.none { it.isISOControl() }) {
                    pares[idx] = nome
                }
            }
            if (pares.isNotEmpty()) {
                val maxIdx = pares.keys.maxOrNull() ?: continue
                if (pares.size == maxIdx + 1 && pares.containsKey(0)) {
                    return (0..maxIdx).map { pares[it]!! }
                }
            }
        }
        return emptyList()
    }

    fun extractLabelsFromFile(file: File): List<String> {
        val labels = mutableListOf<String>()
        try {
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory &&
                        ImportadorPlanilhaUniversal.isSafeZipEntryName(entry.name) &&
                        entry.name.contains("label", ignoreCase = true)
                    ) {
                        zip.getInputStream(entry).use { entryStream ->
                            val bytes = ImportadorPlanilhaUniversal.readZipEntryBounded(entryStream, 512 * 1024)
                            if (bytes != null) {
                                String(bytes, Charsets.UTF_8).lineSequence().forEach { line ->
                                    val trimmed = line.trim()
                                    if (trimmed.isNotEmpty()) labels.add(trimmed)
                                }
                            }
                        }
                        if (labels.isNotEmpty()) break
                    }
                }
            }
        } catch (_: Exception) {
            // Metadados ZIP opcionais
        }
        if (labels.isEmpty()) {
            try {
                val tamanho = file.length()
                val bytesLer = min(tamanho, 262_144L).toInt()
                if (bytesLer > 32) {
                    val tail = ByteArray(bytesLer)
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(tamanho - bytesLer)
                        raf.readFully(tail)
                    }
                    val tailText = String(tail, Charsets.UTF_8)
                    labels.addAll(extrairLabelsMetadadosUltralytics(tailText))
                }
            } catch (_: Exception) {
                // Metadados opcionais
            }
        }
        if (labels.isEmpty() && file.name.equals("detector_doenca.tflite", ignoreCase = true)) {
            labels.addAll(DEFAULT_4CLASS_DOENCA_LABELS)
        }
        return labels
    }
}
