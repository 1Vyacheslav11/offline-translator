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
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineToneCtcModelConfig
import dev.davidv.translator.Language
import dev.davidv.translator.TranslatorMessage

private const val SAMPLE_RATE = 16000
private const val MAX_RECORD_MS = 30000L

class OfflineRussianRecognizer(
  private val context: Context,
) {
  private var recognizer: OnlineRecognizer? = null
  private var worker: Thread? = null

  @Volatile
  var isRecording: Boolean = false
    private set

  private fun ensureLoaded(): OnlineRecognizer {
    recognizer?.let { return it }
    val config =
      OnlineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
        modelConfig =
          OnlineModelConfig(
            toneCtc = OnlineToneCtcModelConfig(model = "asr/model.onnx"),
            tokens = "asr/tokens.txt",
            numThreads = 2,
            provider = "cpu",
            debug = false,
          ),
        enableEndpoint = true,
        decodingMethod = "greedy_search",
      )
    val created = OnlineRecognizer(assetManager = context.assets, config = config)
    recognizer = created
    return created
  }

  @SuppressLint("MissingPermission")
  fun start(
    onPartial: (String) -> Unit,
    onFinal: (String) -> Unit,
    onError: (String) -> Unit,
  ) {
    if (isRecording) return
    isRecording = true
    worker =
      Thread {
        var audio: AudioRecord? = null
        try {
          val rec = ensureLoaded()
          val stream = rec.createStream()
          val minBuf =
            AudioRecord.getMinBufferSize(
              SAMPLE_RATE,
              AudioFormat.CHANNEL_IN_MONO,
              AudioFormat.ENCODING_PCM_16BIT,
            )
          audio =
            AudioRecord(
              MediaRecorder.AudioSource.VOICE_RECOGNITION,
              SAMPLE_RATE,
              AudioFormat.CHANNEL_IN_MONO,
              AudioFormat.ENCODING_PCM_16BIT,
              maxOf(minBuf, SAMPLE_RATE),
            )
          if (audio.state != AudioRecord.STATE_INITIALIZED) {
            onError("Микрофон недоступен")
            return@Thread
          }
          audio.startRecording()
          val buffer = ShortArray(SAMPLE_RATE / 10)
          var lastText = ""
          var heardSpeech = false
          val startedAt = System.currentTimeMillis()
          while (isRecording) {
            val n = audio.read(buffer, 0, buffer.size)
            if (n <= 0) continue
            val samples = FloatArray(n) { buffer[it] / 32768f }
            stream.acceptWaveform(samples, SAMPLE_RATE)
            while (rec.isReady(stream)) {
              rec.decode(stream)
            }
            val text = rec.getResult(stream).text
            if (text != lastText) {
              lastText = text
              onPartial(text)
            }
            if (text.isNotBlank()) heardSpeech = true
            if (rec.isEndpoint(stream)) {
              if (heardSpeech) break else rec.reset(stream)
            }
            if (System.currentTimeMillis() - startedAt > MAX_RECORD_MS) break
          }
          stream.inputFinished()
          while (rec.isReady(stream)) {
            rec.decode(stream)
          }
          val finalText = rec.getResult(stream).text.trim()
          stream.release()
          onFinal(finalText)
        } catch (e: Throwable) {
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
  }
}

private fun joinText(
  base: String,
  spoken: String,
): String = if (base.isBlank()) spoken else "${base.trimEnd()} $spoken"

// Offline Russian speech input (sherpa-onnx, T-one). Other source languages
// keep using the system recognizer.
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
  val recognizer = remember { OfflineRussianRecognizer(context.applicationContext) }
  val main = remember { Handler(Looper.getMainLooper()) }

  DisposableEffect(Unit) {
    onDispose { recognizer.release() }
  }

  fun toast(text: String) {
    main.post { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }
  }

  fun startListening() {
    val base = currentInput
    toast("Говорите…")
    recognizer.start(
      onPartial = { partial ->
        if (partial.isNotBlank()) {
          main.post { currentOnMessage(TranslatorMessage.TextInput(joinText(base, partial))) }
        }
      },
      onFinal = { spoken ->
        if (spoken.isBlank()) {
          toast("Речь не распознана")
        } else {
          main.post { currentOnMessage(TranslatorMessage.TextInput(joinText(base, spoken))) }
        }
      },
      onError = { message -> toast(message) },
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

  if (from.code != "ru") {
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
