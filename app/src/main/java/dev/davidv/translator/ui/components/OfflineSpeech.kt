package dev.davidv.translator.ui.components

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlinePunctuation
import com.k2fsa.sherpa.onnx.OnlinePunctuationConfig
import com.k2fsa.sherpa.onnx.OnlinePunctuationModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineToneCtcModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import dev.davidv.translator.Language
import dev.davidv.translator.TranslatorMessage
import kotlin.math.abs

private const val TAG = "OfflineSpeech"
private const val SAMPLE_RATE = 16000
private const val MAX_RECORD_MS = 30000L
private const val UI_UPDATE_INTERVAL_MS = 700L
private const val RECORD_BUFFER_SECONDS = 10

// Offline recognizer: "ru" = T-one CTC, "en" = streaming zipformer transducer
// (+ English punctuation/case model applied to the final text).
class OfflineRussianRecognizer(
  private val context: Context,
  private val lang: String = "ru",
) {
  private var recognizer: OnlineRecognizer? = null
  private var punct: OnlinePunctuation? = null
  private var worker: Thread? = null

  @Volatile
  var isRecording: Boolean = false
    private set

  fun isLoaded(): Boolean = recognizer != null

  private fun norm(text: String): String = if (lang == "en") text.lowercase() else text

  @Synchronized
  private fun punctuate(text: String): String {
    if (lang != "en" || text.isBlank()) return text
    return try {
      val p =
        punct
          ?: OnlinePunctuation(
            assetManager = context.assets,
            config =
              OnlinePunctuationConfig(
                model =
                  OnlinePunctuationModelConfig(
                    cnnBilstm = "punct_en/model.onnx",
                    bpeVocab = "punct_en/bpe.vocab",
                    numThreads = 1,
                    debug = false,
                    provider = "cpu",
                  ),
              ),
          ).also { punct = it }
      p.addPunctuation(text)
    } catch (e: Throwable) {
      Log.e(TAG, "punctuation failed", e)
      text
    }
  }

  @Synchronized
  private fun ensureLoaded(): OnlineRecognizer {
    recognizer?.let { return it }
    val modelConfig =
      if (lang == "en") {
        OnlineModelConfig(
          transducer =
            OnlineTransducerModelConfig(
              encoder = "asr_en/encoder.onnx",
              decoder = "asr_en/decoder.onnx",
              joiner = "asr_en/joiner.onnx",
            ),
          tokens = "asr_en/tokens.txt",
          numThreads = 2,
          provider = "cpu",
          debug = false,
        )
      } else {
        OnlineModelConfig(
          toneCtc = OnlineToneCtcModelConfig(model = "asr/model.onnx"),
          tokens = "asr/tokens.txt",
          numThreads = 2,
          provider = "cpu",
          debug = false,
        )
      }
    val config =
      OnlineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
        modelConfig = modelConfig,
        enableEndpoint = true,
        decodingMethod = "greedy_search",
      )
    val created = OnlineRecognizer(assetManager = context.assets, config = config)
    recognizer = created
    return created
  }

  fun preload(onDone: (String) -> Unit = {}) {
    Thread {
      try {
        ensureLoaded()
        if (lang == "en") punctuate("warm up")
        if (lang == "ru") onDone(selfTest())
      } catch (e: Throwable) {
        Log.e(TAG, "preload failed", e)
        onDone("ошибка: ${e.message}")
      }
    }.start()
  }

  private fun selfTest(): String {
    val rec = ensureLoaded()
    val bytes = context.assets.open("asr/test.wav").use { it.readBytes() }
    val n = (bytes.size - 44) / 2
    val samples =
      FloatArray(n) {
        val lo = bytes[44 + it * 2].toInt() and 0xff
        val hi = bytes[45 + it * 2].toInt()
        ((hi shl 8) or lo).toShort() / 32768f
      }
    val stream = rec.createStream()
    stream.acceptWaveform(samples, 8000)
    stream.acceptWaveform(FloatArray(8000), 8000)
    stream.inputFinished()
    while (rec.isReady(stream)) {
      rec.decode(stream)
    }
    val text = rec.getResult(stream).text.trim()
    stream.release()
    Log.d(TAG, "selftest: '$text'")
    return if (text.isBlank()) "ПУСТО" else text
  }

  @SuppressLint("MissingPermission")
  fun start(
    onReady: () -> Unit,
    onPartial: (String) -> Unit,
    onFinal: (String) -> Unit,
    onError: (String) -> Unit,
    onStats: (String) -> Unit = {},
  ) {
    if (isRecording) return
    isRecording = true
    worker =
      Thread {
        var audio: AudioRecord? = null
        try {
          val rec = ensureLoaded()
          val stream = rec.createStream()
          // The English model loses the first words without leading silence.
          if (lang == "en") {
            stream.acceptWaveform(FloatArray(SAMPLE_RATE / 2), SAMPLE_RATE)
          }
          val minBuf =
            AudioRecord.getMinBufferSize(
              SAMPLE_RATE,
              AudioFormat.CHANNEL_IN_MONO,
              AudioFormat.ENCODING_PCM_16BIT,
            )
          audio =
            AudioRecord(
              MediaRecorder.AudioSource.MIC,
              SAMPLE_RATE,
              AudioFormat.CHANNEL_IN_MONO,
              AudioFormat.ENCODING_PCM_16BIT,
              maxOf(minBuf, SAMPLE_RATE * 2 * RECORD_BUFFER_SECONDS),
            )
          if (audio.state != AudioRecord.STATE_INITIALIZED) {
            onError("Микрофон недоступен")
            return@Thread
          }
          audio.startRecording()
          onReady()
          val buffer = ShortArray(SAMPLE_RATE / 10)
          var lastText = ""
          var heardSpeech = false
          var totalSamples = 0L
          var maxAmp = 0
          var maxChunkMs = 0L
          var sumChunkMs = 0L
          var chunks = 0L
          val startedAt = System.currentTimeMillis()
          while (isRecording) {
            val n = audio.read(buffer, 0, buffer.size)
            if (n <= 0) continue
            totalSamples += n
            for (i in 0 until n) {
              val a = abs(buffer[i].toInt())
              if (a > maxAmp) maxAmp = a
            }
            val t0 = SystemClock.elapsedRealtime()
            val samples = FloatArray(n) { buffer[it] / 32768f }
            stream.acceptWaveform(samples, SAMPLE_RATE)
            while (rec.isReady(stream)) {
              rec.decode(stream)
            }
            val text = norm(rec.getResult(stream).text)
            val chunkMs = SystemClock.elapsedRealtime() - t0
            chunks++
            sumChunkMs += chunkMs
            if (chunkMs > maxChunkMs) maxChunkMs = chunkMs
            if (text != lastText) {
              lastText = text
              Log.d(TAG, "partial: $text")
              onPartial(text)
            }
            if (text.isNotBlank()) heardSpeech = true
            if (rec.isEndpoint(stream)) {
              if (heardSpeech) break else rec.reset(stream)
            }
            if (System.currentTimeMillis() - startedAt > MAX_RECORD_MS) break
          }
          val endStart = SystemClock.elapsedRealtime()
          stream.acceptWaveform(FloatArray(SAMPLE_RATE / 2), SAMPLE_RATE)
          stream.inputFinished()
          while (rec.isReady(stream)) {
            rec.decode(stream)
          }
          val rawText = norm(rec.getResult(stream).text).trim()
          val finalText = punctuate(rawText)
          val endMs = SystemClock.elapsedRealtime() - endStart
          stream.release()
          val avgMs = if (chunks > 0) sumChunkMs / chunks else 0
          Log.d(TAG, "final($lang): '$finalText' samples=$totalSamples maxAmp=$maxAmp end=$endMs max=$maxChunkMs avg=$avgMs")
          onStats("Конец: $endMs мс. Блок 100 мс: средн. $avgMs, макс. $maxChunkMs мс")
          if (finalText.isBlank()) {
            onError("Нет текста. Пик=$maxAmp из 32768, ${totalSamples / SAMPLE_RATE} с")
          } else {
            onFinal(finalText)
          }
        } catch (e: Throwable) {
          Log.e(TAG, "recognition failed", e)
          onError("Ошибка распознавания: ${e.message}")
        } finally {
          try {
            audio?.stop()
          } catch (_: Throwable) {
          }
          audio?.release()
          isRecording = false
        }
      }.also { it.start() }
  }

  fun stop() {
    isRecording = false
  }

  fun release() {
    isRecording = false
    worker?.join(1000)
    recognizer?.release()
    recognizer = null
    punct?.release()
    punct = null
  }
}

private fun joinText(
  base: String,
  spoken: String,
): String = if (base.isBlank()) spoken else "${base.trimEnd()} $spoken"

// Offline speech input (sherpa-onnx): Russian (T-one) and English (zipformer).
// Other source languages keep using the system recognizer.
@Composable
fun rememberOfflineSpeechInput(
  input: String,
  from: Language,
  onMessage: (TranslatorMessage) -> Unit,
): (() -> Unit)? {
  val context = LocalContext.current
  val googleInput = rememberSpeechInput(input = input, from = from, onMessage = onMessage)
  val currentInput by rememberUpdatedState(input)
  val currentOnMessage by rememberUpdatedState(onMessage)
  val recognizer =
    remember(from.code) { OfflineRussianRecognizer(context.applicationContext, from.code) }
  val main = remember { Handler(Looper.getMainLooper()) }
  val supported = from.code == "ru" || from.code == "en"

  DisposableEffect(recognizer) {
    onDispose { recognizer.release() }
  }

  fun toast(text: String) {
    main.post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
  }

  LaunchedEffect(from.code) {
    if (supported) recognizer.preload { toast("Самотест модели: $it") }
  }

  fun startListening() {
    val base = currentInput
    var lastUiUpdate = 0L
    if (!recognizer.isLoaded()) toast("Загрузка модели, подождите…")
    recognizer.start(
      onReady = { toast("Говорите…") },
      onPartial = { partial ->
        val now = SystemClock.uptimeMillis()
        if (partial.isNotBlank() && now - lastUiUpdate >= UI_UPDATE_INTERVAL_MS) {
          lastUiUpdate = now
          main.post { currentOnMessage(TranslatorMessage.TextInput(joinText(base, partial))) }
        }
      },
      onFinal = { spoken ->
        main.post { currentOnMessage(TranslatorMessage.TextInput(joinText(base, spoken))) }
      },
      onError = { message -> toast(message) },
      onStats = { message -> toast(message) },
    )
  }

  val permissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      if (granted) {
        startListening()
      } else {
        toast("Нужен доступ к микрофону")
      }
    }

  if (!supported) {
    return googleInput
  }

  return {
    if (recognizer.isRecording) {
      recognizer.stop()
    } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
      PackageManager.PERMISSION_GRANTED
    ) {
      startListening()
    } else {
      permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }
  }
}
