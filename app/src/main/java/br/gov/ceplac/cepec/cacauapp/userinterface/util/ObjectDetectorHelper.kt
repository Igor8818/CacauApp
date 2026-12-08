package br.gov.ceplac.cepec.cacauapp.userinterface.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.label.Category
import org.tensorflow.lite.task.vision.detector.Detection
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Motor de inferência TFLite otimizado para os 2 modelos oficiais de cacau CEPEC:
 * 1. `detector.tflite` (YOLOv8 Contagem geral de frutos — 1 classe, alto recall).
 * 2. `detector_doenca.tflite` (YOLO11n Fitossanidade — 4 classes: PodridaoParda, Moniliase, Sadio, VassouraBruxa).
 *
 * Também suporta modelos YOLO customizados de cacau importados via `.tflite` ou `.zip` (YOLOv5/v8/v11,
 * Raw, End2End NMS ou Seg-caixas), com rotação + Letterbox isomórfico 640x640 em passo único,
 * XNNPACK + threads adaptativas, buffers pré-alocados (zero GC churn) e NMS multiclasse.
 */
class ObjectDetectorHelper(
    val context: Context,
    var detectorListener: DetectorListener?,
    var modelSource: ModelSource = ModelSource.Asset("detector_doenca.tflite"),
    var scoreThreshold: Float = 0.30f,
    var maxResults: Int = 25,
    var customLabels: List<String> = emptyList(),
    var defaultLabel: String = "cacau"
) {
    sealed class ModelSource {
        data class Asset(val fileName: String) : ModelSource()
        data class External(val uri: Uri, val displayName: String) : ModelSource()
        data class InternalFile(val path: String, val displayName: String) : ModelSource()
    }

    private val lock = Any()
    private var isClosed = false
    private var interpreter: Interpreter? = null

    private enum class ModelArchitecture {
        SSD_POST_PROCESS, // 4 saídas pós-processadas (compatibilidade se importado)
        YOLO_RAW,         // YOLO com âncoras brutas ([1, 4+C, A] ou [1, A, 4+C])
        YOLO_END2END_NMS  // YOLO exportado com nms=True ([1, N, 6])
    }

    private var architecture = ModelArchitecture.YOLO_RAW

    // Configuração de entrada
    private var inputWidth = 640
    private var inputHeight = 640
    private var inputDataType = DataType.FLOAT32
    private var isInputChannelFirst = false
    private var quantByteLut: ByteArray? = null

    // Configuração de saída para YOLO
    private var outputDataType = DataType.FLOAT32
    private var outQuantScale = 1f
    private var outQuantZeroPoint = 0

    // Buffers reutilizáveis (zero alocação por frame)
    private var letterboxBitmap: Bitmap? = null
    private var letterboxPixels: IntArray? = null
    private var inputByteBuffer: ByteBuffer? = null
    private var inputFloatView: FloatBuffer? = null
    private var inputFloatArray: FloatArray? = null
    private var inputByteArray: ByteArray? = null
    private var cachedOutDim1 = 0
    private var cachedOutDim2 = 0
    private var cachedOutIsQuant = false
    private var reusableFloatOut: Array<Array<FloatArray>>? = null
    private var reusableByteOut: Array<Array<ByteArray>>? = null
    private var reusableDeqOut: Array<FloatArray>? = null
    private var reusableExtraOutputBuf: ByteBuffer? = null
    private val letterboxMatrix = Matrix()
    private val letterboxPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    // Índices SSD (compatibilidade opcional)
    private var ssdNumDetections = 10
    private var ssdBoxIndex = 0
    private var ssdClassIndex = 1
    private var ssdScoreIndex = 2
    private var ssdCountIndex = 3
    private var ssdAmbiguousShape2Pair: Pair<Int, Int>? = null

    // Configurações YOLO
    private var yoloNumAnchors = 8400
    private var yoloNumClasses = 1
    private var yoloTransposed = true
    private var yoloHasObjectness = false
    private var yoloExtraChannels = 0
    private var modelTask = "detect"

    private val modelLabels = mutableListOf<String>()

    var ultimoErro: String? = null
        private set

    @Volatile
    var lastBitmapWidth: Float = 1f
        private set
    @Volatile
    var lastBitmapHeight: Float = 1f
        private set

    private var loadedPath: String? = null

    private var gpuDelegateAtivo: org.tensorflow.lite.gpu.GpuDelegate? = null

    /** Preferir GPU (com fallback automático para CPU/XNNPACK). */
    var preferirGpu: Boolean = true

    /** Tenta GPU (FP16) com aquecimento; valida e só mantém se rodar sem erro, com saída válida e mais rápido que ~900 ms. */
    private fun criarInterpreterGpuOuCpu(file: File, threads: Int): Interpreter? {
        if (!preferirGpu) return null
        val prefs = context.getSharedPreferences("cacau_gpu_guard", Context.MODE_PRIVATE)
        val chave = "gpu_${file.name}"
        // Se a tentativa anterior morreu (crash nativo) ou foi lenta/inválida, nunca mais tenta neste modelo.
        if (prefs.getString(chave, "") != "") return null
        prefs.edit().putString(chave, "tentando").commit()
        var interpGpu: Interpreter? = null
        var delegate: org.tensorflow.lite.gpu.GpuDelegate? = null
        return try {
            val resultado = naThreadInferencia {
                val compat = org.tensorflow.lite.gpu.CompatibilityList()
                val gOpts = if (compat.isDelegateSupportedOnThisDevice) {
                    compat.bestOptionsForThisDevice
                } else {
                    org.tensorflow.lite.gpu.GpuDelegate.Options()
                }.apply { setPrecisionLossAllowed(true) }
                val d = org.tensorflow.lite.gpu.GpuDelegate(gOpts)
                delegate = d
                val i = Interpreter(file, Interpreter.Options().apply { addDelegate(d) })
                interpGpu = i
                if (i.outputTensorCount != 1 || i.getInputTensor(0).dataType() != DataType.FLOAT32 || i.getOutputTensor(0).dataType() != DataType.FLOAT32) {
                    throw IllegalStateException("Modelo não elegível para GPU")
                }
                val inTensor = i.getInputTensor(0)
                val outTensor = i.getOutputTensor(0)
                val inBuf = ByteBuffer.allocateDirect(inTensor.numBytes()).order(ByteOrder.nativeOrder())
                val outBuf = ByteBuffer.allocateDirect(outTensor.numBytes()).order(ByteOrder.nativeOrder())
                val inFloatView = inBuf.asFloatBuffer()
                val inFloatCount = inTensor.numBytes() / 4
                for (k in 0 until inFloatCount) {
                    inFloatView.put((k % 251) / 255f)
                }
                inBuf.rewind()
                i.run(inBuf, outBuf) // aquecimento (compila shaders)
                inBuf.rewind(); outBuf.rewind()
                val t0 = System.nanoTime()
                i.run(inBuf, outBuf)
                val ms = (System.nanoTime() - t0) / 1_000_000
                val outFloatView = outBuf.asFloatBuffer()
                val totalOutFloats = outTensor.numBytes() / 4
                val outShape = outTensor.shape()
                val rowCount = outShape.getOrNull(1) ?: 0
                val colCount = outShape.getOrNull(2) ?: 0
                var hasNonZeroBox = false
                var hasNonZeroClass = false
                outFloatView.rewind()
                for (idx in 0 until totalOutFloats) {
                    val v = outFloatView.get()
                    if (v.isNaN() || v.isInfinite()) {
                        throw IllegalStateException("Saída GPU inválida (NaN/Inf)")
                    }
                    if (kotlin.math.abs(v) > 1e-4f) {
                        val isClassIdx = if (rowCount in 5..12 && colCount > 100) {
                            (idx / colCount) >= 4
                        } else if (colCount in 5..12 && rowCount > 100) {
                            (idx % colCount) >= 4
                        } else {
                            true
                        }
                        if (isClassIdx) hasNonZeroClass = true else hasNonZeroBox = true
                    }
                }
                Log.d("Detector", "GPU delegate ${file.name}: ${ms}ms/frame box=$hasNonZeroBox cls=$hasNonZeroClass")
                if (ms > 900 || !hasNonZeroBox || !hasNonZeroClass) {
                    throw IllegalStateException("GPU inválida/lenta (${ms}ms box=$hasNonZeroBox cls=$hasNonZeroClass)")
                }
                i
            }
            if (resultado != null) {
                gpuDelegateAtivo = delegate
                prefs.edit().remove(chave).commit()
            }
            resultado
        } catch (t: Throwable) {
            Log.w("Detector", "GPU indisponível, usando CPU (${t.message})")
            prefs.edit().putString(chave, "falhou").commit()
            val i = interpGpu
            val d = delegate
            runCatching { naThreadInferencia { i?.close(); d?.close() } }
            null
        }
    }

    init {
        // Carga do modelo é preguiçosa (1ª inferência, fora da UI thread): evita travar ao trocar de modelo.
    }

    fun setListener(l: DetectorListener?) {
        synchronized(lock) {
            detectorListener = l
        }
    }

    fun reloadModel(source: ModelSource, threshold: Float = scoreThreshold, maxRes: Int = maxResults) {
        synchronized(globalInferenceLock) {
            synchronized(lock) {
                close()
                isClosed = false
                modelSource = source
                scoreThreshold = threshold
                maxResults = maxRes
                ultimoErro = null
                loadedPath = null
                setup()
            }
        }
    }

    fun obterLabelsModelo(): List<String> = synchronized(lock) { modelLabels.toList() }

    fun fechar() {
        // Nunca bloqueia a UI thread esperando inferência em andamento / liberação do delegate GPU.
        Thread({
            synchronized(globalInferenceLock) {
                synchronized(lock) {
                    isClosed = true
                    close()
                }
            }
        }, "cacau-detector-close").apply { isDaemon = true }.start()
    }

    private fun setup() {
        val file = resolveFile() ?: return
        if (file.absolutePath == loadedPath && interpreter != null) return

        close()

        try {
            val idealThreads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
            interpreter = criarInterpreterGpuOuCpu(file, idealThreads)
                ?: try {
                    val opts = Interpreter.Options().apply {
                        setNumThreads(idealThreads)
                        setUseXNNPACK(true)
                    }
                    naThreadInferencia { Interpreter(file, opts) }
                } catch (t: Throwable) {
                    Log.w("Detector", "Fallback sem XNNPACK (${t.message})")
                    val fallbackOpts = Interpreter.Options().apply {
                        setNumThreads(idealThreads)
                    }
                    naThreadInferencia { Interpreter(file, fallbackOpts) }
                }

            val inTensor = interpreter!!.getInputTensor(0)
            val inShape = inTensor.shape()
            inputDataType = inTensor.dataType()
            quantByteLut = buildQuantLutForParams(
                inputDataType,
                inTensor.quantizationParams().scale,
                inTensor.quantizationParams().zeroPoint
            )
            isInputChannelFirst = (inShape.size == 4 && inShape[1] == 3 && inShape[3] > 3)
            if (isInputChannelFirst) {
                inputHeight = if (inShape[2] > 0) inShape[2] else 640
                inputWidth = if (inShape[3] > 0) inShape[3] else 640
            } else {
                inputHeight = if (inShape.size >= 2 && inShape[1] > 0) inShape[1] else 640
                inputWidth = if (inShape.size >= 3 && inShape[2] > 0) inShape[2] else 640
            }

            extractLabelsFromModelFile(file)
            modelTask = extrairTaskDeArquivo(file) ?: "detect"

            val numOutputs = interpreter!!.outputTensorCount
            Log.d("Detector", "Modelo carregado: ${file.name} in=${inShape.toList()} nchw=$isInputChannelFirst type=$inputDataType outputs=$numOutputs threads=$idealThreads")

            if (numOutputs >= 4) {
                architecture = ModelArchitecture.SSD_POST_PROCESS
                identifySsdOutputs()
            } else {
                val outTensor = interpreter!!.getOutputTensor(0)
                val outShape = outTensor.shape()
                outputDataType = outTensor.dataType()
                val outQuant = outTensor.quantizationParams()
                outQuantScale = if (outQuant.scale > 0f) outQuant.scale else 1f
                outQuantZeroPoint = outQuant.zeroPoint

                var maskChannels = 0
                if (numOutputs == 2) {
                    val outShape1 = interpreter!!.getOutputTensor(1).shape()
                    if (outShape1.size == 4) {
                        maskChannels = when {
                            outShape1[3] in 1..128 && outShape1[1] > 8 -> outShape1[3]
                            outShape1[1] in 1..128 && outShape1[3] > 8 -> outShape1[1]
                            else -> 32
                        }
                    }
                }

                if (numOutputs == 1 && outShape.size == 3 && outShape[2] == 6 && outShape[1] in 1..1000) {
                    architecture = ModelArchitecture.YOLO_END2END_NMS
                    yoloTransposed = false
                    yoloHasObjectness = false
                    yoloExtraChannels = 0
                    yoloNumAnchors = outShape[1]
                    yoloNumClasses = max(1, modelLabels.size.coerceAtLeast(customLabels.size))
                } else {
                    architecture = ModelArchitecture.YOLO_RAW
                    val totalChannels: Int
                    when {
                        outShape.size == 3 && outShape[1] in 5..400 && outShape[2] > outShape[1] -> {
                            yoloTransposed = true
                            totalChannels = outShape[1]
                            yoloNumAnchors = outShape[2]
                        }
                        outShape.size == 3 && outShape[2] in 5..400 && outShape[1] > outShape[2] -> {
                            yoloTransposed = false
                            yoloNumAnchors = outShape[1]
                            totalChannels = outShape[2]
                        }
                        else -> {
                            yoloTransposed = true
                            yoloNumAnchors = if (outShape.size >= 3) outShape[2] else 8400
                            totalChannels = if (outShape.size >= 2) outShape[1] else 5
                        }
                    }

                    yoloExtraChannels = when {
                        maskChannels > 0 && totalChannels > 4 + maskChannels -> maskChannels
                        modelTask == "obb" && totalChannels > 5 -> 1
                        else -> 0
                    }
                    yoloHasObjectness = yoloExtraChannels == 0 && modelTask != "obb" && (
                        (modelLabels.isNotEmpty() && totalChannels == 5 + modelLabels.size) ||
                            (yoloNumAnchors in setOf(25200, 6300, 10647, 15120) && modelLabels.isEmpty() && totalChannels == 6)
                        )
                    val headerCols = if (yoloHasObjectness) 5 else 4
                    yoloNumClasses = (totalChannels - headerCols - yoloExtraChannels).coerceAtLeast(1)
                }
                Log.d("Detector", "YOLO cacau ($architecture): anchors=$yoloNumAnchors classes=$yoloNumClasses transposto=$yoloTransposed obj=$yoloHasObjectness")
            }

            loadedPath = file.absolutePath
            ultimoErro = null
        } catch (e: Exception) {
            ultimoErro = "Erro ao carregar modelo: ${e.message?.take(200)}"
            Log.e("Detector", ultimoErro!!, e)
            detectorListener?.onError(ultimoErro!!)
        }
    }

    private fun identifySsdOutputs() {
        val count = interpreter!!.outputTensorCount
        val shape2Indices = mutableListOf<Int>()
        var scoreByName = -1
        var classByName = -1
        var classByInt32 = -1
        ssdAmbiguousShape2Pair = null

        for (i in 0 until count) {
            val t = interpreter!!.getOutputTensor(i)
            val shape = t.shape()
            val name = t.name().lowercase()

            when {
                shape.size == 3 && shape[2] == 4 -> {
                    ssdBoxIndex = i
                    ssdNumDetections = shape[1]
                }
                shape.size == 3 && shape[1] == 4 -> {
                    ssdBoxIndex = i
                    ssdNumDetections = shape[2]
                }
                shape.size == 1 && shape[0] == 1 -> {
                    ssdCountIndex = i
                }
                shape.size == 2 -> {
                    shape2Indices.add(i)
                    if (name.contains("score")) scoreByName = i
                    else if (name.contains("class") || name.contains("category")) classByName = i
                    else if (t.dataType() == DataType.INT32) classByInt32 = i
                }
            }
        }

        when {
            scoreByName >= 0 && classByName >= 0 -> {
                ssdScoreIndex = scoreByName
                ssdClassIndex = classByName
            }
            classByInt32 >= 0 && shape2Indices.size == 2 -> {
                ssdClassIndex = classByInt32
                ssdScoreIndex = shape2Indices.first { it != classByInt32 }
            }
            shape2Indices.size == 2 -> {
                ssdScoreIndex = shape2Indices[0]
                ssdClassIndex = shape2Indices[1]
                ssdAmbiguousShape2Pair = shape2Indices[0] to shape2Indices[1]
            }
        }
    }

    private fun extractLabelsFromModelFile(file: File) {
        modelLabels.clear()
        modelLabels.addAll(extractLabelsFromFile(file))
    }

    fun detect(image: Bitmap, rotationDegrees: Int = 0) {
        val resultado = executarInferencia(image, rotationDegrees) ?: return
        val listener = synchronized(lock) { detectorListener }
        listener?.onResults(resultado)
    }

    /**
     * Executa inferência síncrona sobre um Bitmap (foto estática em alta resolução na Tela de Revisão).
     */
    fun detectarSincrono(image: Bitmap, rotationDegrees: Int = 0): ResultadoDeteccao? {
        return executarInferencia(image, rotationDegrees)
    }

    private fun executarInferencia(image: Bitmap, rotationDegrees: Int = 0): ResultadoDeteccao? = synchronized(globalInferenceLock) {
        synchronized(lock) {
            if (isClosed || image.isRecycled) return null

        val tStart = System.currentTimeMillis()
        val rawW = image.width.toFloat()
        val rawH = image.height.toFloat()
        if (rawW <= 0f || rawH <= 0f) return null

        val normRot = ((rotationDegrees % 360) + 360) % 360
        val imgW = if (normRot == 90 || normRot == 270) rawH else rawW
        val imgH = if (normRot == 90 || normRot == 270) rawW else rawH
        lastBitmapWidth = imgW
        lastBitmapHeight = imgH

        val interp = interpreter ?: run { setup(); interpreter ?: return null }
        val finalDetections = mutableListOf<Detection>()

        try {
            // 1. Rotação + Letterbox Isomórfico em passo único na matriz (zero bitmap intermediário)
            val lb = YoloPostProcessor.computeLetterbox(imgW, imgH, inputWidth, inputHeight)
            val scale = lb.scale
            val newW = lb.newW
            val newH = lb.newH
            val padX = lb.padX
            val padY = lb.padY

            var lbBitmap = letterboxBitmap
            if (lbBitmap == null || lbBitmap.width != inputWidth || lbBitmap.height != inputHeight) {
                lbBitmap?.recycle()
                lbBitmap = Bitmap.createBitmap(inputWidth, inputHeight, Bitmap.Config.ARGB_8888)
                letterboxBitmap = lbBitmap
            }

            val canvas = Canvas(lbBitmap)
            canvas.drawColor(Color.rgb(114, 114, 114))
            if (normRot == 0) {
                val destRect = RectF(padX, padY, padX + newW, padY + newH)
                canvas.drawBitmap(image, null, destRect, letterboxPaint)
            } else {
                letterboxMatrix.reset()
                letterboxMatrix.postTranslate(-rawW / 2f, -rawH / 2f)
                letterboxMatrix.postRotate(normRot.toFloat())
                letterboxMatrix.postTranslate(imgW / 2f, imgH / 2f)
                letterboxMatrix.postScale(scale, scale)
                letterboxMatrix.postTranslate(padX, padY)
                canvas.drawBitmap(image, letterboxMatrix, letterboxPaint)
            }

            var pixels = letterboxPixels
            val totalPixels = inputWidth * inputHeight
            if (pixels == null || pixels.size != totalPixels) {
                pixels = IntArray(totalPixels)
                letterboxPixels = pixels
            }
            lbBitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)

            val lut = quantByteLut
            val bytesPerChannel = if (lut != null) 1 else 4
            val bufferCapacity = totalPixels * 3 * bytesPerChannel
            var buf = inputByteBuffer
            if (buf == null || buf.capacity() != bufferCapacity) {
                buf = ByteBuffer.allocateDirect(bufferCapacity).order(ByteOrder.nativeOrder())
                inputByteBuffer = buf
                inputFloatView = if (lut == null) buf.asFloatBuffer() else null
            } else {
                buf.rewind()
            }

            val neededChannels = totalPixels * 3
            if (lut != null) {
                var bArr = inputByteArray
                if (bArr == null || bArr.size != neededChannels) {
                    bArr = ByteArray(neededChannels)
                    inputByteArray = bArr
                }
                if (isInputChannelFirst) {
                    val planeG = totalPixels
                    val planeB = totalPixels * 2
                    for (idx in pixels.indices) {
                        val px = pixels[idx]
                        bArr[idx]          = lut[(px shr 16) and 0xFF]
                        bArr[planeG + idx] = lut[(px shr 8)  and 0xFF]
                        bArr[planeB + idx] = lut[px          and 0xFF]
                    }
                } else {
                    var outIdx = 0
                    for (px in pixels) {
                        bArr[outIdx++] = lut[(px shr 16) and 0xFF]
                        bArr[outIdx++] = lut[(px shr 8)  and 0xFF]
                        bArr[outIdx++] = lut[px          and 0xFF]
                    }
                }
                buf.put(bArr)
                buf.rewind()
            } else {
                var fArr = inputFloatArray
                if (fArr == null || fArr.size != neededChannels) {
                    fArr = FloatArray(neededChannels)
                    inputFloatArray = fArr
                }
                if (isInputChannelFirst) {
                    val planeG = totalPixels
                    val planeB = totalPixels * 2
                    for (idx in pixels.indices) {
                        val px = pixels[idx]
                        fArr[idx]          = FLOAT_NORM_LUT[(px shr 16) and 0xFF]
                        fArr[planeG + idx] = FLOAT_NORM_LUT[(px shr 8)  and 0xFF]
                        fArr[planeB + idx] = FLOAT_NORM_LUT[px          and 0xFF]
                    }
                } else {
                    var outIdx = 0
                    for (px in pixels) {
                        fArr[outIdx++] = FLOAT_NORM_LUT[(px shr 16) and 0xFF]
                        fArr[outIdx++] = FLOAT_NORM_LUT[(px shr 8)  and 0xFF]
                        fArr[outIdx++] = FLOAT_NORM_LUT[px          and 0xFF]
                    }
                }
                val fView = inputFloatView ?: buf.asFloatBuffer().also { inputFloatView = it }
                fView.rewind()
                fView.put(fArr)
                buf.rewind()
            }

            if (architecture == ModelArchitecture.SSD_POST_PROCESS) {
                val maxDets = ssdNumDetections.coerceAtLeast(1)
                val locations = Array(1) { Array(maxDets) { FloatArray(4) } }
                val classes = Array(1) { FloatArray(maxDets) }
                val scores = Array(1) { FloatArray(maxDets) }
                val count = FloatArray(1)

                val outputMap = HashMap<Int, Any>()
                outputMap[ssdBoxIndex] = locations
                outputMap[ssdClassIndex] = classes
                outputMap[ssdScoreIndex] = scores
                outputMap[ssdCountIndex] = count

                naThreadInferencia { interp.runForMultipleInputsOutputs(arrayOf(buf), outputMap) }

                val numDetected = min(count[0].toInt(), maxDets).coerceAtLeast(0)
                var activeScores = scores[0]
                var activeClasses = classes[0]
                if (ssdAmbiguousShape2Pair != null && numDetected > 0) {
                    val sOverflow = (0 until numDetected).any { activeScores[it] > 1.001f }
                    val cHasFraction = (0 until numDetected).any {
                        val v = activeClasses[it]
                        v > 0.001f && v < 0.999f
                    }
                    if (sOverflow || cHasFraction) {
                        val tmpIdx = ssdScoreIndex
                        ssdScoreIndex = ssdClassIndex
                        ssdClassIndex = tmpIdx
                        activeScores = classes[0]
                        activeClasses = scores[0]
                    }
                    ssdAmbiguousShape2Pair = null
                }

                for (i in 0 until numDetected) {
                    val score = activeScores[i]
                    if (score < scoreThreshold) continue

                    val classIdx = activeClasses[i].toInt()
                    val ymin = locations[0][i][0]
                    val xmin = locations[0][i][1]
                    val ymax = locations[0][i][2]
                    val xmax = locations[0][i][3]

                    val rect = YoloPostProcessor.projectTensorBoxToImage(
                        x1Tensor = xmin * inputWidth,
                        y1Tensor = ymin * inputHeight,
                        x2Tensor = xmax * inputWidth,
                        y2Tensor = ymax * inputHeight,
                        padX = padX,
                        padY = padY,
                        scale = scale,
                        imgW = imgW,
                        imgH = imgH
                    ) ?: continue

                    val label = resolverRotuloClasse(classIdx)
                    finalDetections.add(
                        Detection.create(
                            rect,
                            listOf(Category.create(label, label, score))
                        )
                    )
                    if (finalDetections.size >= maxResults) break
                }
            } else if (architecture == ModelArchitecture.YOLO_END2END_NMS) {
                val matrix = runYoloOutputMatrix(interp, buf, yoloNumAnchors, 6)
                val decoded = decodeYoloEnd2EndNms(
                    out = matrix,
                    numRows = yoloNumAnchors,
                    inputWidth = inputWidth,
                    inputHeight = inputHeight,
                    scoreThreshold = scoreThreshold
                )
                val nmsResult = nmsMultiClasse(decoded).take(maxResults)
                finalDetections.addAll(
                    buildYoloDetections(nmsResult, pixels, padX, padY, scale, imgW, imgH)
                )
            } else {
                val headerCols = if (yoloHasObjectness) 5 else 4
                val totalChannels = headerCols + yoloNumClasses + yoloExtraChannels
                val dim1 = if (yoloTransposed) totalChannels else yoloNumAnchors
                val dim2 = if (yoloTransposed) yoloNumAnchors else totalChannels
                val matrix = runYoloOutputMatrix(interp, buf, dim1, dim2)

                val candidates = decodeYoloRawCandidates(
                    out = matrix,
                    numAnchors = yoloNumAnchors,
                    numClasses = yoloNumClasses,
                    transposed = yoloTransposed,
                    inputWidth = inputWidth,
                    inputHeight = inputHeight,
                    scoreThreshold = scoreThreshold,
                    hasObjectness = yoloHasObjectness
                )
                val nmsResult = nmsMultiClasse(candidates).take(maxResults)
                finalDetections.addAll(
                    buildYoloDetections(nmsResult, pixels, padX, padY, scale, imgW, imgH)
                )
            }

            val elapsed = (System.currentTimeMillis() - tStart).coerceAtLeast(1L)
            Log.d("Detector", "Detecções: ${finalDetections.size} em ${elapsed}ms")
            ResultadoDeteccao(finalDetections, imgW, imgH, elapsed)
        } catch (e: Exception) {
            Log.e("Detector", "Erro na detecção: ${e.message}", e)
            ResultadoDeteccao(emptyList(), imgW, imgH, 0L)
        }
        }
    }

    private fun runYoloOutputMatrix(
        interp: Interpreter,
        inputBuf: ByteBuffer,
        dim1: Int,
        dim2: Int
    ): Array<FloatArray> {
        fun execTarget(target: Any) {
            val count = interp.outputTensorCount
            if (count <= 1) {
                naThreadInferencia { interp.run(inputBuf, target) }
            } else {
                val outMap = HashMap<Int, Any>(count)
                outMap[0] = target
                val nb1 = interp.getOutputTensor(1).numBytes().coerceAtLeast(4)
                var extraBuf = reusableExtraOutputBuf
                if (extraBuf == null || extraBuf.capacity() != nb1) {
                    extraBuf = ByteBuffer.allocateDirect(nb1).order(ByteOrder.nativeOrder())
                    reusableExtraOutputBuf = extraBuf
                } else {
                    extraBuf.rewind()
                }
                outMap[1] = extraBuf
                for (i in 2 until count) {
                    val nb = interp.getOutputTensor(i).numBytes().coerceAtLeast(4)
                    outMap[i] = ByteBuffer.allocateDirect(nb).order(ByteOrder.nativeOrder())
                }
                naThreadInferencia { interp.runForMultipleInputsOutputs(arrayOf(inputBuf), outMap) }
            }
        }

        val isQuant = outputDataType == DataType.UINT8 || outputDataType == DataType.INT8
        if (isQuant) {
            var byteOut = reusableByteOut
            var deqOut = reusableDeqOut
            if (byteOut == null || deqOut == null || !cachedOutIsQuant || cachedOutDim1 != dim1 || cachedOutDim2 != dim2) {
                byteOut = Array(1) { Array(dim1) { ByteArray(dim2) } }
                deqOut = Array(dim1) { FloatArray(dim2) }
                reusableByteOut = byteOut
                reusableDeqOut = deqOut
                reusableFloatOut = null
                cachedOutIsQuant = true
                cachedOutDim1 = dim1
                cachedOutDim2 = dim2
            }
            execTarget(byteOut)
            val isUint8 = outputDataType == DataType.UINT8
            val zp = outQuantZeroPoint
            val scale = outQuantScale
            val src = byteOut[0]
            for (r in 0 until dim1) {
                val srcRow = src[r]
                val dstRow = deqOut[r]
                for (c in 0 until dim2) {
                    val q = if (isUint8) (srcRow[c].toInt() and 0xFF) else srcRow[c].toInt()
                    dstRow[c] = (q - zp) * scale
                }
            }
            return deqOut
        }
        var floatOut = reusableFloatOut
        if (floatOut == null || cachedOutIsQuant || cachedOutDim1 != dim1 || cachedOutDim2 != dim2) {
            floatOut = Array(1) { Array(dim1) { FloatArray(dim2) } }
            reusableFloatOut = floatOut
            reusableByteOut = null
            reusableDeqOut = null
            cachedOutIsQuant = false
            cachedOutDim1 = dim1
            cachedOutDim2 = dim2
        }
        execTarget(floatOut)
        return floatOut[0]
    }

    private fun buildYoloDetections(
        boxes: List<FloatArray>,
        pixels: IntArray,
        padX: Float,
        padY: Float,
        scale: Float,
        imgW: Float,
        imgH: Float
    ): List<Detection> {
        val modelPathAtual = loadedPath ?: ""
        val aplicarHeuristicaCacau = yoloNumClasses == 4 &&
            isModeloDoencaCacau(modelPathAtual, modelLabels, customLabels)
        val detections = mutableListOf<Detection>()

        for (box in boxes) {
            val x1Tensor = (box[0] - box[2] / 2f) * inputWidth
            val y1Tensor = (box[1] - box[3] / 2f) * inputHeight
            val x2Tensor = (box[0] + box[2] / 2f) * inputWidth
            val y2Tensor = (box[1] + box[3] / 2f) * inputHeight

            val rect = YoloPostProcessor.projectTensorBoxToImage(
                x1Tensor = x1Tensor,
                y1Tensor = y1Tensor,
                x2Tensor = x2Tensor,
                y2Tensor = y2Tensor,
                padX = padX,
                padY = padY,
                scale = scale,
                imgW = imgW,
                imgH = imgH
            ) ?: continue

            val rawClassIdx = box[5].toInt()
            val classIdx = if (aplicarHeuristicaCacau) {
                refinarClasseDoencaPorMorfologiaCor(
                    classIdx = rawClassIdx,
                    probBest = box[4],
                    probClass0 = if (box.size > 6) box[6] else 0f,
                    pixels = pixels,
                    width = inputWidth,
                    height = inputHeight,
                    x1Tensor = x1Tensor,
                    y1Tensor = y1Tensor,
                    x2Tensor = x2Tensor,
                    y2Tensor = y2Tensor,
                    probClass1 = if (box.size > 7) box[7] else 0f,
                    probClass3 = if (box.size > 9) box[9] else 0f
                )
            } else {
                rawClassIdx
            }
            val label = resolverRotuloClasse(classIdx)

            detections.add(
                Detection.create(
                    rect,
                    listOf(Category.create(label, label, box[4]))
                )
            )
        }
        return detections
    }

    private fun resolveFile(): File? = when (val s = modelSource) {
        is ModelSource.Asset -> try {
            val targetFile = File(context.cacheDir, s.fileName)
            val assetFd = try { context.assets.openFd(s.fileName) } catch (_: Exception) { null }
            val assetLen = assetFd?.length ?: -1L
            assetFd?.close()

            if (!targetFile.exists() || (assetLen > 0L && targetFile.length() != assetLen)) {
                context.assets.open(s.fileName).use { input ->
                    FileOutputStream(targetFile).use { output -> input.copyTo(output) }
                }
            }
            targetFile
        } catch (e: Exception) {
            ultimoErro = "Modelo '${s.fileName}' não encontrado nos assets."
            detectorListener?.onError(ultimoErro!!)
            null
        }
        is ModelSource.InternalFile -> File(s.path).takeIf { it.exists() } ?: run {
            ultimoErro = "Arquivo do modelo não encontrado. Importe novamente."
            detectorListener?.onError(ultimoErro!!)
            null
        }
        is ModelSource.External -> try {
            File(context.cacheDir, "custom_model_cache.tflite").also { f ->
                context.contentResolver.openInputStream(s.uri)?.use { i ->
                    FileOutputStream(f).use { i.copyTo(it) }
                }
            }
        } catch (e: Exception) {
            ultimoErro = "Não foi possível acessar o arquivo. Selecione novamente."
            detectorListener?.onError(ultimoErro!!)
            null
        }
    }

    private fun close() {
        ssdAmbiguousShape2Pair = null
        val velho = interpreter
        interpreter = null
        val delegadoVelho = gpuDelegateAtivo
        gpuDelegateAtivo = null
        if (velho != null || delegadoVelho != null) {
            naThreadInferencia {
                runCatching { velho?.close() }
                runCatching { delegadoVelho?.close() }
            }
        }
        loadedPath = null
        quantByteLut = null
        letterboxBitmap?.recycle()
        letterboxBitmap = null
        letterboxPixels = null
        inputByteBuffer = null
        inputFloatView = null
        inputFloatArray = null
        inputByteArray = null
        cachedOutDim1 = 0
        cachedOutDim2 = 0
        reusableFloatOut = null
        reusableByteOut = null
        reusableDeqOut = null
        reusableExtraOutputBuf = null
    }

    data class ResultadoDeteccao(
        val deteccoes: List<Detection>,
        val larguraImagem: Float,
        val alturaImagem: Float,
        val inferenciaMs: Long = 0L
    )

    data class ModelInspectionReport(
        val compativel: Boolean,
        val arquiteturaResumo: String,
        val detalhesTecnicos: String,
        val avisoUsuario: String,
        val numClasses: Int,
        val labelsExtraidas: List<String>
    )

    interface DetectorListener {
        fun onResults(resultado: ResultadoDeteccao)
        fun onError(mensagem: String) {}
    }

    private fun resolverRotuloClasse(classIdx: Int): String = resolverRotuloPorIndice(
        classIdx = classIdx,
        modelLabels = modelLabels,
        customLabels = customLabels,
        yoloNumClasses = if (architecture == ModelArchitecture.SSD_POST_PROCESS) modelLabels.size else yoloNumClasses,
        modelPath = loadedPath ?: "",
        fallback = defaultLabel.ifBlank { "cacau" }
    )

    companion object {
        internal val globalInferenceLock = Any()

        /** Delegate GPU exige criar e executar na MESMA thread: tudo do TFLite roda nesta thread única. */
        private val inferenceExecutor: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "cacau-tflite").apply { isDaemon = true }
            }

        internal fun <T> naThreadInferencia(bloco: () -> T): T {
            if (Thread.currentThread().name == "cacau-tflite") return bloco()
            return try {
                inferenceExecutor.submit<T> { bloco() }.get()
            } catch (e: java.util.concurrent.ExecutionException) {
                throw e.cause ?: e
            }
        }
        private val FLOAT_NORM_LUT = FloatArray(256) { it / 255f }
        val DEFAULT_4CLASS_DOENCA_LABELS = TfliteMetadataExtractor.DEFAULT_4CLASS_DOENCA_LABELS

        fun isTfliteFlatBuffer(bytes: ByteArray): Boolean =
            TfliteMetadataExtractor.isTfliteFlatBuffer(bytes)

        internal fun buildQuantLutForParams(
            type: DataType,
            rawScale: Float,
            zp: Int
        ): ByteArray? {
            if (type != DataType.UINT8 && type != DataType.INT8) return null
            val qMin = if (type == DataType.UINT8) 0 else -128
            val qMax = if (type == DataType.UINT8) 255 else 127

            if (rawScale <= 0f || (type == DataType.UINT8 && rawScale in 0.99f..1.01f && zp == 0)) {
                return ByteArray(256) { v ->
                    val q = if (type == DataType.UINT8) v else (v - 128)
                    q.toByte()
                }
            }

            val minFloat = (qMin - zp) * rawScale
            val maxFloat = (qMax - zp) * rawScale
            val isSignedNormalized = minFloat < -0.25f && maxFloat <= 2.5f
            val isRaw255Range = !isSignedNormalized && maxFloat > 10f

            return ByteArray(256) { v ->
                val real = when {
                    isSignedNormalized -> (v / 127.5f) - 1.0f
                    isRaw255Range -> v.toFloat()
                    else -> v / 255f
                }
                (real / rawScale + zp).roundToInt().coerceIn(qMin, qMax).toByte()
            }
        }

        fun extrairLabelsDeAsset(context: Context, assetName: String): List<String> =
            TfliteMetadataExtractor.extrairLabelsDeAsset(context, assetName)

        fun inspecionarModeloArquivo(file: File): ModelInspectionReport {
            if (!file.exists() || file.length() < 16L) {
                return ModelInspectionReport(
                    compativel = false,
                    arquiteturaResumo = "Arquivo inválido",
                    detalhesTecnicos = "Arquivo vazio ou muito pequeno.",
                    avisoUsuario = "Este arquivo não contém um modelo TensorFlow Lite válido.",
                    numClasses = 0,
                    labelsExtraidas = emptyList()
                )
            }
            val header = ByteArray(8)
            try {
                RandomAccessFile(file, "r").use { it.readFully(header) }
            } catch (_: Exception) {
                return ModelInspectionReport(
                    compativel = false,
                    arquiteturaResumo = "Erro de leitura",
                    detalhesTecnicos = "Falha ao ler cabeçalho.",
                    avisoUsuario = "Não foi possível ler o arquivo selecionado.",
                    numClasses = 0,
                    labelsExtraidas = emptyList()
                )
            }
            if (!isTfliteFlatBuffer(header)) {
                return ModelInspectionReport(
                    compativel = false,
                    arquiteturaResumo = "Formato inválido",
                    detalhesTecnicos = "Assinatura TFL3 ausente.",
                    avisoUsuario = "O arquivo não é um modelo TensorFlow Lite (.tflite) válido (assinatura TFL3 ausente).",
                    numClasses = 0,
                    labelsExtraidas = emptyList()
                )
            }

            val labelsExtraidas = extractLabelsFromFile(file)
            val taskExtraida = extrairTaskDeArquivo(file)
            if (taskExtraida == "pose") {
                return ModelInspectionReport(
                    compativel = false,
                    arquiteturaResumo = "Modelo incompatível (Pose)",
                    detalhesTecnicos = "Task pose",
                    avisoUsuario = "Este modelo detecta pontos-chave e não frutos de cacau.",
                    numClasses = 0,
                    labelsExtraidas = labelsExtraidas
                )
            }

            var interp: Interpreter? = null
            return try {
                interp = Interpreter(file, Interpreter.Options().apply { setNumThreads(2) })
                val inTensor = interp.getInputTensor(0)
                val inShape = inTensor.shape()
                val inType = inTensor.dataType()
                val ehNhwc = inShape.size == 4 && inShape[3] == 3
                val ehNchw = inShape.size == 4 && inShape[1] == 3 && inShape[3] > 3
                if ((!ehNhwc && !ehNchw) || (inType != DataType.FLOAT32 && inType != DataType.UINT8 && inType != DataType.INT8)) {
                    return ModelInspectionReport(
                        compativel = false,
                        arquiteturaResumo = "Entrada incompatível",
                        detalhesTecnicos = "Input ${inShape.toList()} $inType",
                        avisoUsuario = "Entrada esperada RGB [1, H, W, 3] ou [1, 3, H, W], encontrado ${inShape.toList()}.",
                        numClasses = 0,
                        labelsExtraidas = labelsExtraidas
                    )
                }

                val numOutputs = interp.outputTensorCount
                val inResumo = if (ehNchw) "${inShape[2]}x${inShape[3]} NCHW $inType" else "${inShape[1]}x${inShape[2]} $inType"
                if (numOutputs >= 4) {
                    return ModelInspectionReport(
                        compativel = true,
                        arquiteturaResumo = "Modelo compatível (SSD)",
                        detalhesTecnicos = "SSD ($inResumo) • ${labelsExtraidas.size} classe(s)",
                        avisoUsuario = "Modelo SSD compatível com o CacauApp.",
                        numClasses = labelsExtraidas.size.coerceAtLeast(1),
                        labelsExtraidas = labelsExtraidas
                    )
                }

                val outShape = interp.getOutputTensor(0).shape()
                val outType = interp.getOutputTensor(0).dataType()
                if (outShape.size == 2) {
                    return ModelInspectionReport(
                        compativel = false,
                        arquiteturaResumo = "Classificador puro",
                        detalhesTecnicos = "Saída ${outShape.toList()}",
                        avisoUsuario = "Este modelo não marca caixas nos frutos individuais. Exporte um modelo YOLO de detecção.",
                        numClasses = outShape[1],
                        labelsExtraidas = labelsExtraidas
                    )
                }

                var segMaskChannels = 0
                if (numOutputs == 2) {
                    val outShape1 = interp.getOutputTensor(1).shape()
                    if (outShape1.size == 4) {
                        segMaskChannels = when {
                            outShape1[3] in 1..128 && outShape1[1] > 8 -> outShape1[3]
                            outShape1[1] in 1..128 && outShape1[3] > 8 -> outShape1[1]
                            else -> 32
                        }
                    }
                }

                val isEnd2End = numOutputs == 1 && outShape.size == 3 && outShape[2] == 6 && outShape[1] in 1..1000
                val isYoloRawTransposed = outShape.size == 3 && outShape[1] in 5..400 && outShape[2] > outShape[1]
                val isYoloRawNormal = outShape.size == 3 && outShape[2] in 5..400 && outShape[1] > outShape[2]

                if (!isEnd2End && !isYoloRawTransposed && !isYoloRawNormal) {
                    return ModelInspectionReport(
                        compativel = false,
                        arquiteturaResumo = "Formato incompatível",
                        detalhesTecnicos = "Saída ${outShape.toList()} ($outType)",
                        avisoUsuario = "Formato de saída não suportado para detecção de caixas.",
                        numClasses = 0,
                        labelsExtraidas = labelsExtraidas
                    )
                }

                val totalChannels = when {
                    isYoloRawTransposed -> outShape[1]
                    isYoloRawNormal -> outShape[2]
                    else -> 0
                }
                val numAnchors = when {
                    isYoloRawTransposed -> outShape[2]
                    isYoloRawNormal -> outShape[1]
                    else -> outShape[1]
                }
                val extraChannels = when {
                    segMaskChannels > 0 && totalChannels > 4 + segMaskChannels -> segMaskChannels
                    taskExtraida == "obb" && totalChannels > 5 -> 1
                    else -> 0
                }
                val hasObj = !isEnd2End && extraChannels == 0 && taskExtraida != "obb" && (
                    (labelsExtraidas.isNotEmpty() && totalChannels == 5 + labelsExtraidas.size) ||
                        (numAnchors in setOf(25200, 6300, 10647, 15120) && labelsExtraidas.isEmpty() && totalChannels == 6)
                    )
                val numClasses = when {
                    isEnd2End -> labelsExtraidas.size.coerceAtLeast(1)
                    else -> (totalChannels - (if (hasObj) 5 else 4) - extraChannels).coerceAtLeast(1)
                }
                val archNome = when {
                    isEnd2End -> "YOLO End2End NMS"
                    segMaskChannels > 0 -> "YOLO Segmentação (Caixas)"
                    hasObj -> "YOLOv5 (Objectness)"
                    else -> "YOLOv8/v11 CEPEC"
                }

                ModelInspectionReport(
                    compativel = true,
                    arquiteturaResumo = "Modelo pronto para uso",
                    detalhesTecnicos = "$archNome • Entrada $inResumo • Saída $outType • $numClasses classe(s)",
                    avisoUsuario = if (labelsExtraidas.isNotEmpty()) {
                        "Modelo CEPEC compatível! ${labelsExtraidas.size} classe(s) detectada(s)."
                    } else {
                        "Modelo YOLO compatível com $numClasses classe(s) pronto para uso em cacau."
                    },
                    numClasses = numClasses,
                    labelsExtraidas = labelsExtraidas
                )
            } catch (e: Exception) {
                ModelInspectionReport(
                    compativel = false,
                    arquiteturaResumo = "Falha ao abrir modelo",
                    detalhesTecnicos = e.message?.take(140) ?: "Erro desconhecido",
                    avisoUsuario = "Não foi possível abrir no TFLite: ${e.message?.take(120) ?: "incompatível"}",
                    numClasses = 0,
                    labelsExtraidas = labelsExtraidas
                )
            } finally {
                interp?.close()
            }
        }

        internal fun isModeloDoencaCacau(
            modelPath: String,
            modelLabels: List<String>,
            customLabels: List<String>
        ): Boolean = CacaoDiseaseHeuristics.isModeloDoencaCacau(modelPath, modelLabels, customLabels)

        internal fun resolverRotuloPorIndice(
            classIdx: Int,
            modelLabels: List<String>,
            customLabels: List<String>,
            yoloNumClasses: Int,
            modelPath: String = "",
            fallback: String = "cacau"
        ): String {
            if (modelLabels.isNotEmpty()) {
                val hasLeadingPlaceholder = modelLabels.firstOrNull() == "???"
                val efetivoIdx = if (hasLeadingPlaceholder) classIdx + 1 else classIdx
                val candidato = modelLabels.getOrNull(efetivoIdx)?.trim()
                if (!candidato.isNullOrEmpty() && candidato != "???") {
                    return candidato
                }
            }

            if (yoloNumClasses == 4 && modelPath.contains("doenca", ignoreCase = true)) {
                DEFAULT_4CLASS_DOENCA_LABELS.getOrNull(classIdx)?.let { return it }
            }

            if (customLabels.isNotEmpty()) {
                val especificos = if (yoloNumClasses == 4) {
                    customLabels.filter { lbl ->
                        val low = lbl.trim().lowercase(Locale.ROOT)
                        low.isNotEmpty() && low != "cacau" && low != "fruto" && low != "objeto"
                    }
                } else {
                    customLabels
                }
                if (yoloNumClasses == 4 && especificos.size >= 4) {
                    especificos.getOrNull(classIdx)?.let { return it }
                } else if (yoloNumClasses > 1) {
                    customLabels.getOrNull(classIdx)?.takeIf { it.isNotBlank() }?.let { return it }
                }
            }

            if (yoloNumClasses == 4) {
                DEFAULT_4CLASS_DOENCA_LABELS.getOrNull(classIdx)?.let { return it }
            }

            if (yoloNumClasses > 1) {
                return "classe_$classIdx"
            }

            // Modelo de classe única (contagem): nunca herdar rótulo de doença da lista de filtros.
            customLabels.firstOrNull { lbl ->
                val low = lbl.trim().lowercase(Locale.ROOT)
                low.isNotEmpty() && !low.contains("podrid") && !low.contains("monili") &&
                    !low.contains("vassoura") && !low.contains("doen")
            }?.let { return it }
            return fallback
        }

        internal fun decodeYoloRawCandidates(
            out: Array<FloatArray>,
            numAnchors: Int,
            numClasses: Int,
            transposed: Boolean,
            inputWidth: Int,
            inputHeight: Int,
            scoreThreshold: Float,
            hasObjectness: Boolean = false,
            minBoxNorm: Float = 0.004f
        ): List<FloatArray> = YoloPostProcessor.decodeYoloRawCandidates(
            out = out,
            numAnchors = numAnchors,
            numClasses = numClasses,
            transposed = transposed,
            inputWidth = inputWidth,
            inputHeight = inputHeight,
            scoreThreshold = scoreThreshold,
            hasObjectness = hasObjectness,
            minBoxNorm = minBoxNorm
        )

        internal fun decodeYoloEnd2EndNms(
            out: Array<FloatArray>,
            numRows: Int,
            inputWidth: Int,
            inputHeight: Int,
            scoreThreshold: Float
        ): List<FloatArray> = YoloPostProcessor.decodeYoloEnd2EndNms(
            out = out,
            numRows = numRows,
            inputWidth = inputWidth,
            inputHeight = inputHeight,
            scoreThreshold = scoreThreshold
        )

        internal fun nmsMultiClasse(
            boxes: List<FloatArray>,
            iouMesmaClasse: Float = 0.45f,
            iouEntreClasses: Float = 0.55f
        ): List<FloatArray> = YoloPostProcessor.nmsMultiClasse(
            boxes = boxes,
            iouMesmaClasse = iouMesmaClasse,
            iouEntreClasses = iouEntreClasses
        )

        internal fun extrairTaskMetadadosUltralytics(textoAscii: String): String? =
            TfliteMetadataExtractor.extrairTaskMetadadosUltralytics(textoAscii)

        internal fun extrairTaskDeArquivo(file: File): String? =
            TfliteMetadataExtractor.extrairTaskDeArquivo(file)

        internal fun parseLabelsDeTextoOuYaml(conteudo: String, nomeArquivo: String = ""): List<String> =
            TfliteMetadataExtractor.parseLabelsDeTextoOuYaml(conteudo, nomeArquivo)

        internal fun extrairLabelsMetadadosUltralytics(textoAscii: String): List<String> =
            TfliteMetadataExtractor.extrairLabelsMetadadosUltralytics(textoAscii)

        internal fun refinarClasseDoencaPorMorfologiaCor(
            classIdx: Int,
            probBest: Float,
            probClass0: Float,
            pixels: IntArray,
            width: Int,
            height: Int,
            x1Tensor: Float,
            y1Tensor: Float,
            x2Tensor: Float,
            y2Tensor: Float,
            probClass1: Float = 0f,
            probClass3: Float = 0f
        ): Int = CacaoDiseaseHeuristics.refinarClasseDoencaPorMorfologiaCor(
            classIdx = classIdx,
            probBest = probBest,
            probClass0 = probClass0,
            pixels = pixels,
            width = width,
            height = height,
            x1Tensor = x1Tensor,
            y1Tensor = y1Tensor,
            x2Tensor = x2Tensor,
            y2Tensor = y2Tensor,
            probClass1 = probClass1,
            probClass3 = probClass3
        )

        fun classificarRecorteDoencaCacau(bmp: Bitmap, rect: RectF): String =
            CacaoDiseaseHeuristics.classificarRecorteDoencaCacau(bmp, rect)

        fun extractLabelsFromFile(file: File): List<String> =
            TfliteMetadataExtractor.extractLabelsFromFile(file)
    }
}
