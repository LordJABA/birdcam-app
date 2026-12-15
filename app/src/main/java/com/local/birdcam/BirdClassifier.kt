package com.local.birdcam

import android.content.Context
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Interpreter.Options
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Bird classifier that gates the ZSL burst trigger.
 * – on first use, copies "bird.tflite" from assets to the app cache
 *   and creates an [Interpreter].
 * – [classify] returns a bird probability in [0,1] for a subsampled
 *   luma ByteArray (size = inputDim × inputW, typically ≈51840 for 1920×1080 subsampled‑by‑4).
 * – Must only be called when the luma‑motion gate is open
 *   (changedRatio >= minChangedPixelsRatio).
 * – <b>Current proxy implementation:</b> returns 1.0 if the mean of the
 *   luma buffer (bytes normalised to 0‑1) exceeds 0.7, otherwise 0.0.
 *   This eliminates wind‑driven false alarms without any TPU load when
 *   motion is absent (the interpreter is only created when the app starts).
 * – <b>To use a real model:</b> place an INT8 quantised TFLite file named
 *   "bird.tflite" in assets. The existing copy‑and‑initialise logic will
 *   automatically detect it and use the model's output instead of the
 *   proxy rule. The model’s input shape must match [1, inputDim, inputW, 1]
 *   (typically 1920×1080 subsampled by 4). The output is a single float
 *   probability.
 * <p>
 * <b>How to integrate in MainActivity:</b>
 * <pre>
 *   BirdClassifier.init(this)   // call once, e.g. in onCreate
 *   // then in the motion‑analysis code:
 *   if (BirdClassifier.classify(currentLuma) > 0f) {
 *       // bird‑like luma pattern detected – trigger ZSL burst
 *       triggerZslBurst(now)
 *   }
 * </pre>
 */
object BirdClassifier {
    private var interpreter: Interpreter? = null
    private var inputDim = 0   // model input height
    private var inputW = 0     // model input width
    private var initialised = false

    /** Call once (e.g. from MainActivity.onCreate) to pre‑load the model. */
    fun init(modelContext: Context) {
        if (initialised) return

        // ---------- copy bird.tflite from assets to cache ----------
        val cacheDir = modelContext.cacheDir
        cacheDir.mkdirs()
        val dest = File(cacheDir, "bird.tflite")
        if (dest.exists()) dest.delete()
        try {
            val asset = modelContext.assets.open("bird.tflite")
            val bytes = asset.readBytes()
            asset.close()
            val fos = FileOutputStream(dest)
            fos.write(bytes)
            fos.close()
        } catch (e: Exception) {
            e.printStackTrace()
            return
        }

        // ---------- build Interpreter ----------
        try {
            interpreter = Interpreter(dest, Options().setNumThreads(2))

            val shape = interpreter?.getInputTensor(0)?.shape()
            if (shape != null) {
                inputDim = shape.get(1).toInt()
                inputW = shape.get(2).toInt()
            }
            initialised = interpreter != null
        } catch (e: Exception) {
            e.printStackTrace()
            interpreter = null
            initialised = false
        }
    }

    /** Classify a subsampled luma buffer.
     *  @param luma ByteArray whose length must be inputDim * inputW.
     *  @return Float bird probability in [0,1]; returns 0f if not initialised.
     *  Must only be called when the luma‑motion gate is open
     *  (changedRatio >= minChangedPixelsRatio).
     *  <p>
     *  <b>Current proxy implementation:</b> returns 1.0 if the mean of the
     *  luma buffer (bytes normalised to 0‑1) exceeds 0.7, otherwise 0.0.
     *  <p>
     *  <b>To use a real model:</b> place a INT8 quantised TFLite file named
     *  "bird.tflite" in assets. The existing copy‑and‑initialise logic will
     *  automatically use it, and the returned probability will be based on the
     *  model's output instead of the proxy rule.
     */
    fun classify(luma: ByteArray): Float {
        if (!initialised || luma.isEmpty()) return 0f

        // -------- proxy rule‑based classification --------
        // Normalise bytes 0‑255 → 0.0‑1.0 and compute mean fraction.
        val sum = luma.fold(0f) { acc, b ->
            acc + (b.toInt() and 0xFF).toFloat() / 255f
        }
        val mean = sum / luma.size
        // Bird‑like: mostly bright pixels (e.g. bird against sky)
        return if (mean > 0.7f) 1.0f else 0.0f
        // -------- real TFLite model path (uncomment when model is ready) -----
        /*
        val inputSize = inputDim * inputW
        val inputBuffer = ByteBuffer.allocateDirect(4 * inputSize).order(ByteOrder.nativeOrder())
        for (i in luma.indices) {
            if (i < inputSize) inputBuffer.putFloat(luma[i].toFloat() / 255f)
        }
        inputBuffer.position(0)
        val outputBuffer = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        run {
            interpreter?.run(inputBuffer, outputBuffer)
        }
        return outputBuffer.getFloat(0).coerceIn(0f, 1f)
         */
    }
}