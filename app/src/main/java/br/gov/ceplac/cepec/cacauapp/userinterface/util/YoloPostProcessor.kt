package br.gov.ceplac.cepec.cacauapp.userinterface.util

import android.graphics.RectF
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * Pós-processamento YOLO (decodificação Raw/End2End, NMS multiclasse, IoU e projeção Letterbox).
 */
internal object YoloPostProcessor {

    data class LetterboxTransform(
        val scale: Float,
        val newW: Int,
        val newH: Int,
        val padX: Float,
        val padY: Float
    )

    fun computeLetterbox(
        imgW: Float,
        imgH: Float,
        inputWidth: Int,
        inputHeight: Int
    ): LetterboxTransform {
        val scale = min(inputWidth.toFloat() / imgW, inputHeight.toFloat() / imgH)
        val newW = round(imgW * scale).toInt().coerceAtLeast(1)
        val newH = round(imgH * scale).toInt().coerceAtLeast(1)
        val padX = (inputWidth - newW) / 2f
        val padY = (inputHeight - newH) / 2f
        return LetterboxTransform(scale = scale, newW = newW, newH = newH, padX = padX, padY = padY)
    }

    fun projectTensorBoxToImage(
        x1Tensor: Float,
        y1Tensor: Float,
        x2Tensor: Float,
        y2Tensor: Float,
        padX: Float,
        padY: Float,
        scale: Float,
        imgW: Float,
        imgH: Float
    ): RectF? {
        val left = ((x1Tensor - padX) / scale).coerceIn(0f, imgW)
        val top = ((y1Tensor - padY) / scale).coerceIn(0f, imgH)
        val right = ((x2Tensor - padX) / scale).coerceIn(0f, imgW)
        val bottom = ((y2Tensor - padY) / scale).coerceIn(0f, imgH)
        return if (right <= left || bottom <= top) null else RectF(left, top, right, bottom)
    }

    fun decodeYoloRawCandidates(
        out: Array<FloatArray>,
        numAnchors: Int,
        numClasses: Int,
        transposed: Boolean,
        inputWidth: Int,
        inputHeight: Int,
        scoreThreshold: Float,
        hasObjectness: Boolean = false,
        minBoxNorm: Float = 0.004f
    ): List<FloatArray> {
        if (numAnchors <= 0 || numClasses <= 0) return emptyList()
        val lastIdx = numAnchors - 1
        val midIdx = numAnchors / 2
        val classOffset = if (hasObjectness) 5 else 4

        fun readVal(coordOrClass: Int, anchor: Int): Float =
            if (transposed) out[coordOrClass][anchor] else out[anchor][coordOrClass]

        val sampleIndices = LinkedHashSet<Int>(68).apply {
            add(0)
            add(midIdx)
            add(lastIdx)
            val step = max(1, numAnchors / 64)
            var idx = 0
            while (idx < numAnchors) {
                add(idx)
                idx += step
            }
        }

        var maxSampleCoord = 0f
        var minSampleScore = Float.MAX_VALUE
        var maxSampleScore = -Float.MAX_VALUE
        for (idx in sampleIndices) {
            for (coord in 0..3) {
                val cv = readVal(coord, idx)
                if (cv > maxSampleCoord) maxSampleCoord = cv
            }
            if (hasObjectness) {
                val ov = readVal(4, idx)
                if (ov < minSampleScore) minSampleScore = ov
                if (ov > maxSampleScore) maxSampleScore = ov
            }
            for (c in 0 until numClasses) {
                val v = readVal(classOffset + c, idx)
                if (v < minSampleScore) minSampleScore = v
                if (v > maxSampleScore) maxSampleScore = v
            }
        }
        val coordsArePixels = maxSampleCoord > 2.0f
        val scaleX = if (coordsArePixels) 1f / inputWidth.coerceAtLeast(1).toFloat() else 1f
        val scaleY = if (coordsArePixels) 1f / inputHeight.coerceAtLeast(1).toFloat() else 1f
        val needsSigmoid = minSampleScore < -0.001f || maxSampleScore > 1.001f

        val candidates = mutableListOf<FloatArray>()
        for (i in 0 until numAnchors) {
            val prob: Float
            var bestClass = 0
            val probClass0: Float

            if (hasObjectness) {
                val rawObj = readVal(4, i)
                val objProb = if (needsSigmoid) sigmoidFn(rawObj) else rawObj.coerceIn(0f, 1f)
                if (objProb < scoreThreshold) continue

                var bestClsRaw = -Float.MAX_VALUE
                for (c in 0 until numClasses) {
                    val s = readVal(5 + c, i)
                    if (s > bestClsRaw) {
                        bestClsRaw = s
                        bestClass = c
                    }
                }
                val clsProb = if (needsSigmoid) sigmoidFn(bestClsRaw) else bestClsRaw.coerceIn(0f, 1f)
                prob = (objProb * clsProb).coerceIn(0f, 1f)
                if (prob < scoreThreshold) continue
                val rawC0 = readVal(5, i)
                val c0Prob = if (needsSigmoid) sigmoidFn(rawC0) else rawC0.coerceIn(0f, 1f)
                probClass0 = (objProb * c0Prob).coerceIn(0f, 1f)
            } else {
                var rawScore = -Float.MAX_VALUE
                val rawClass0 = readVal(4, i)
                for (c in 0 until numClasses) {
                    val s = readVal(4 + c, i)
                    if (s > rawScore) {
                        rawScore = s
                        bestClass = c
                    }
                }
                prob = if (needsSigmoid) sigmoidFn(rawScore) else rawScore.coerceIn(0f, 1f)
                if (prob < scoreThreshold) continue
                probClass0 = if (needsSigmoid) sigmoidFn(rawClass0) else rawClass0.coerceIn(0f, 1f)
            }

            val normCx = readVal(0, i) * scaleX
            val normCy = readVal(1, i) * scaleY
            val normW = readVal(2, i) * scaleX
            val normH = readVal(3, i) * scaleY

            if (normW > minBoxNorm && normH > minBoxNorm &&
                normW < 0.98f && normH < 0.98f &&
                normCx > 0.002f && normCy > 0.002f &&
                normCx < 0.998f && normCy < 0.998f
            ) {
                if (numClasses == 4 && !hasObjectness) {
                    val p0 = if (needsSigmoid) sigmoidFn(readVal(4, i)) else readVal(4, i).coerceIn(0f, 1f)
                    val p1 = if (needsSigmoid) sigmoidFn(readVal(5, i)) else readVal(5, i).coerceIn(0f, 1f)
                    val p2 = if (needsSigmoid) sigmoidFn(readVal(6, i)) else readVal(6, i).coerceIn(0f, 1f)
                    val p3 = if (needsSigmoid) sigmoidFn(readVal(7, i)) else readVal(7, i).coerceIn(0f, 1f)
                    candidates.add(floatArrayOf(normCx, normCy, normW, normH, prob, bestClass.toFloat(), p0, p1, p2, p3))
                } else {
                    candidates.add(floatArrayOf(normCx, normCy, normW, normH, prob, bestClass.toFloat(), probClass0))
                }
            }
        }
        return candidates
    }

    fun decodeYoloEnd2EndNms(
        out: Array<FloatArray>,
        numRows: Int,
        inputWidth: Int,
        inputHeight: Int,
        scoreThreshold: Float
    ): List<FloatArray> {
        if (numRows <= 0) return emptyList()
        val mid = numRows / 2
        val last = numRows - 1
        var maxSampleCoord = maxOf(out[0][2], out[0][3], out[mid][2], out[mid][3], out[last][2], out[last][3])
        for (i in 0 until numRows) {
            if (out[i][4] > 0.005f) {
                maxSampleCoord = maxOf(maxSampleCoord, out[i][2], out[i][3])
            }
        }
        val coordsArePixels = maxSampleCoord > 2.0f
        val scaleX = if (coordsArePixels) 1f / inputWidth.coerceAtLeast(1).toFloat() else 1f
        val scaleY = if (coordsArePixels) 1f / inputHeight.coerceAtLeast(1).toFloat() else 1f

        val candidates = mutableListOf<FloatArray>()
        for (i in 0 until numRows) {
            val x1 = (out[i][0] * scaleX).coerceIn(0f, 1f)
            val y1 = (out[i][1] * scaleY).coerceIn(0f, 1f)
            val x2 = (out[i][2] * scaleX).coerceIn(0f, 1f)
            val y2 = (out[i][3] * scaleY).coerceIn(0f, 1f)
            val score = out[i][4]
            val cls = out[i][5].toInt().coerceAtLeast(0)

            val w = x2 - x1
            val h = y2 - y1
            if (score >= scoreThreshold && w > 0.004f && h > 0.004f && w < 0.99f && h < 0.99f) {
                val cx = (x1 + x2) / 2f
                val cy = (y1 + y2) / 2f
                candidates.add(floatArrayOf(cx, cy, w, h, score.coerceIn(0f, 1f), cls.toFloat(), score))
            }
        }
        return candidates
    }

    /**
     * NMS multiclasse calibrado para cacau:
     * - `iouMesmaClasse = 0.45f`: elimina duplicatas da mesma doença/fruto.
     * - `iouEntreClasses = 0.55f`: permite frutos encostados em almofadas florais com classes diferentes,
     *   evitando porém duplicação de dois rótulos sobre exatamente o mesmo fruto.
     */
    fun nmsMultiClasse(
        boxes: List<FloatArray>,
        iouMesmaClasse: Float = 0.45f,
        iouEntreClasses: Float = 0.55f
    ): List<FloatArray> {
        val sorted = boxes.sortedByDescending { it[4] }.toMutableList()
        val result = mutableListOf<FloatArray>()
        while (sorted.isNotEmpty()) {
            val best = sorted.removeAt(0)
            result.add(best)
            val bestCls = best[5].toInt()
            sorted.removeAll { other ->
                val thresh = if (other[5].toInt() == bestCls) iouMesmaClasse else iouEntreClasses
                iouCaixas(best, other) > thresh
            }
        }
        return result
    }

    fun iouCaixas(a: FloatArray, b: FloatArray): Float {
        val ax1 = a[0] - a[2] / 2f; val ay1 = a[1] - a[3] / 2f
        val ax2 = a[0] + a[2] / 2f; val ay2 = a[1] + a[3] / 2f
        val bx1 = b[0] - b[2] / 2f; val by1 = b[1] - b[3] / 2f
        val bx2 = b[0] + b[2] / 2f; val by2 = b[1] + b[3] / 2f
        val inter = max(0f, min(ax2, bx2) - max(ax1, bx1)) * max(0f, min(ay2, by2) - max(ay1, by1))
        val union = (ax2 - ax1) * (ay2 - ay1) + (bx2 - bx1) * (by2 - by1) - inter
        return if (union <= 0f) 0f else inter / union
    }

    private fun sigmoidFn(x: Float) = (1f / (1f + exp(-x.toDouble()))).toFloat()
}
