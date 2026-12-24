package dev.davidv.translator.ui.components

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineToneCtcModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import dev.davidv.translator.Language
import dev.davidv.translator.TranslatorMessage
import kotlin.math.abs

private const val TAG = "OfflineSpeech"
private const val SAMPLE_RATE = 16000
private const val MAX_RECORD_MS = 180000L
private const val UI_UPDATE_INTERVAL_MS = 700L
private const val RECORD_BUFFER_SECONDS = 30
private const val CUE_DELAY_MS = 250L

// Recording stops by itself when nothing is said for this long.
private const val AUTO_STOP_SILENCE_MS = 15000L

// Warn when one phrase is spoken without a pause for this long.
// English: Whisper handles up to about 25 s per piece. Russian: the T-one
// recognizer closes a phrase by itself at about 20 s, so we warn a bit earlier.
private const val LONG_PHRASE_WARN_EN_MS = 20000L
private const val LONG_PHRASE_WARN_RU_MS = 18000L

// What the microphone button shows on screen.
enum class VoicePhase { IDLE, LOADING, LISTENING, RECOGNIZING }

object VoiceInputState {
  var phase by mutableStateOf(VoicePhase.IDLE)
}

private fun joinParts(
  parts: List<String>,
  extra: String = "",
): String = (parts + extra).filter { it.isNotBlank() }.joinToString(" ").trim()

// Offline recognizer: "ru" = T-one CTC (streaming),
// "en" = Whisper base.en (non-streaming) + Silero VAD to split phrases.
// Recording is started and stopped with the microphone button.
class OfflineRussianRecognizer(
  private val context: Context,
  private val lang: String = "ru",
) {
  private var recognizer: OnlineRecognizer? = null
  private var whisper: OfflineRecognizer? = null
  private var worker: Thread? = null

  @Volatile
  var isRecording: Boolean = false
    private set

  fun isLoaded(): Boolean = recognizer != null || whisper != null

  @Synchronized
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

  @Synchronized
  private fun ensureWhisper(): OfflineRecognizer {
    whisper?.let { return it }
    val config =
      OfflineRecognizerConfig(
        featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
        modelConfig =
          OfflineModelConfig(
            whisper =
              OfflineWhisperModelConfig(
                encoder = "asr_whisper/encoder.onnx",
                decoder = "asr_whisper/decoder.onnx",
                language = "en",
                task = "transcribe",
              ),
            tokens = "asr_whisper/tokens.txt",
            numThreads = 2,
            provider = "cpu",
            debug = false,
          ),
      )
    val created = OfflineRecognizer(assetManager = context.assets, config = config)
    whisper = created
    return created
  }

  private fun newVad(): Vad {
    val config =
      VadModelConfig(
        sileroVadModelConfig =
          SileroVadModelConfig(
            model = "vad/silero_vad.onnx",
            threshold = 0.5f,
            minSilenceDuration = 0.8f,
            minSpeechDuration = 0.25f,
            windowSize = 512,
            maxSpeechDuration = 25f,
          ),
        sampleRate = SAMPLE_RATE,
        numThreads = 1,
        provider = "cpu",
        debug = false,
      )
    return Vad(assetManager = context.assets, config = config)
  }

  fun preload(onDone: (String) -> Unit = {}) {
    Thread {
      try {
        if (lang == "en") {
          ensureWhisper()
        } else {
          ensureLoaded()
          onDone(selfTest())
        }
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

  fun start(
    onReady: () -> Unit,
    onPartial: (String) -> Unit,
    onFinal: (String) -> Unit,
    onError: (String) -> Unit,
    onStats: (String) -> Unit = {},
    onDecoding: () -> Unit = {},
    onBeforeRecord: () -> Unit = {},
    onRecordingEnded: () -> Unit = {},
    onLongPhrase: () -> Unit = {},
    onAutoStop: () -> Unit = {},
  ) {
    if (isRecording) return
    isRecording = true
    worker =
      Thread {
        if (lang == "en") {
          runWhisper(
            onReady, onPartial, onFinal, onError, onStats, onDecoding,
            onBeforeRecord, onRecordingEnded, onLongPhrase, onAutoStop,
          )
        } else {
          runStreaming(
            onReady, onPartial, onFinal, onError, onStats,
            onBeforeRecord, onRecordingEnded, onLongPhrase, onAutoStop,
          )
        }
      }.also { it.start() }
  }

  @SuppressLint("MissingPermission")
  private fun runWhisper(
    onReady: () -> Unit,
    onPartial: (String) -> Unit,
    onFinal: (String) -> Unit,
    onError: (String) -> Unit,
    onStats: (String) -> Unit,
    onDecoding: () -> Unit,
    onBeforeRecord: () -> Unit,
    onRecordingEnded: () -> Unit,
    onLongPhrase: () -> Unit,
    onAutoStop: () -> Unit,
  ) {
    var audio: AudioRecord? = null
    var vad: Vad? = null
    try {
      val rec = ensureWhisper()
      val v = newVad()
      vad = v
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
        return
      }
      // Play the "start" cue first, so it is not picked up by the microphone.
      onBeforeRecord()
      Thread.sleep(CUE_DELAY_MS)
      audio.startRecording()
      onReady()

      val texts = ArrayList<String>()
      var decodeMs = 0L
      var speechSamples = 0

      fun drain() {
        while (!v.empty()) {
          val seg = v.front()
          v.pop()
          onDecoding()
          val t0 = SystemClock.elapsedRealtime()
          val stream = rec.createStream()
          stream.acceptWaveform(seg.samples, SAMPLE_RATE)
          rec.decode(stream)
          val t = rec.getResult(stream).text.trim()
          stream.release()
          decodeMs += SystemClock.elapsedRealtime() - t0
          speechSamples += seg.samples.size
          Log.d(TAG, "whisper segment: '$t'")
          if (t.isNotBlank()) texts.add(t)
        }
      }

      val buffer = ShortArray(SAMPLE_RATE / 10)
      var totalSamples = 0L
      var maxAmp = 0
      var lastActivityAt = SystemClock.elapsedRealtime()
      var speechStartAt = 0L
      var longWarned = false
      var autoStopped = false
      val startedAt = System.currentTimeMillis()
      while (isRecording) {
        val n = audio.read(buffer, 0, buffer.size)
        if (n <= 0) continue
        totalSamples += n
        for (i in 0 until n) {
          val a = abs(buffer[i].toInt())
          if (a > maxAmp) maxAmp = a
        }
        v.acceptWaveform(FloatArray(n) { buffer[it] / 32768f })

        var now = SystemClock.elapsedRealtime()
        if (v.isSpeechDetected()) {
          lastActivityAt = now
          if (speechStartAt == 0L) {
            speechStartAt = now
            longWarned = false
          } else if (!longWarned && now - speechStartAt > LONG_PHRASE_WARN_EN_MS) {
            longWarned = true
            onLongPhrase()
          }
        } else {
          speechStartAt = 0L
        }

        if (!v.empty()) {
          // Finished phrases are decoded right away while the microphone keeps recording.
          drain()
          if (texts.isNotEmpty()) onPartial(joinParts(texts))
          now = SystemClock.elapsedRealtime()
          lastActivityAt = now
        }

        if (now - lastActivityAt > AUTO_STOP_SILENCE_MS) {
          autoStopped = true
          break
        }
        if (System.currentTimeMillis() - startedAt > MAX_RECORD_MS) break
      }
      try {
        audio.stop()
      } catch (_: Throwable) {
      }
      onRecordingEnded()
      v.flush()
      drain()

      val finalText = joinParts(texts)
      Log.d(TAG, "whisper final: '$finalText' samples=$totalSamples maxAmp=$maxAmp decodeMs=$decodeMs")
      onStats("Whisper: $decodeMs мс на ${(speechSamples / 1600) / 10.0} с речи")
      if (finalText.isBlank()) {
        if (autoStopped) onAutoStop() else onError("Нет текста. Пик=$maxAmp из 32768, ${totalSamples / SAMPLE_RATE} с")
      } else {
        if (autoStopped) onAutoStop()
        onFinal(finalText)
      }
    } catch (e: Throwable) {
      Log.e(TAG, "whisper recognition failed", e)
      onError("Ошибка распознавания: ${e.message}")
    } finally {
      try {
        audio?.stop()
      } catch (_: Throwable) {
      }
      audio?.release()
      try {
        vad?.release()
      } catch (_: Throwable) {
      }
      isRecording = false
    }
  }

  @SuppressLint("MissingPermission")
  private fun runStreaming(
    onReady: () -> Unit,
    onPartial: (String) -> Unit,
    onFinal: (String) -> Unit,
    onError: (String) -> Unit,
    onStats: (String) -> Unit,
    onBeforeRecord: () -> Unit,
    onRecordingEnded: () -> Unit,
    onLongPhrase: () -> Unit,
    onAutoStop: () -> Unit,
  ) {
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
          MediaRecorder.AudioSource.MIC,
          SAMPLE_RATE,
          AudioFormat.CHANNEL_IN_MONO,
          AudioFormat.ENCODING_PCM_16BIT,
          maxOf(minBuf, SAMPLE_RATE * 2 * RECORD_BUFFER_SECONDS),
        )
      if (audio.state != AudioRecord.STATE_INITIALIZED) {
        onError("Микрофон недоступен")
        return
      }
      // Play the "start" cue first, so it is not picked up by the microphone.
      onBeforeRecord()
      Thread.sleep(CUE_DELAY_MS)
      audio.startRecording()
      onReady()
      val buffer = ShortArray(SAMPLE_RATE / 10)
      val texts = ArrayList<String>()
      var lastShown = ""
      var segmentStartAt = 0L
      var longWarned = false
      var lastActivityAt = SystemClock.elapsedRealtime()
      var autoStopped = false
      var lastRaw = ""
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
        val cur = rec.getResult(stream).text
        val now = SystemClock.elapsedRealtime()
        val chunkMs = now - t0
        chunks++
        sumChunkMs += chunkMs
        if (chunkMs > maxChunkMs) maxChunkMs = chunkMs

        if (cur.isNotBlank()) {
          if (segmentStartAt == 0L) {
            segmentStartAt = now
            longWarned = false
          }
          if (cur != lastRaw) lastActivityAt = now
        }
        lastRaw = cur

        val shown = joinParts(texts, cur)
        if (shown != lastShown) {
          lastShown = shown
          Log.d(TAG, "partial: $shown")
          onPartial(shown)
        }

        if (segmentStartAt != 0L && !longWarned && now - segmentStartAt > LONG_PHRASE_WARN_RU_MS) {
          longWarned = true
          onLongPhrase()
        }

        if (rec.isEndpoint(stream)) {
          // A pause closes this piece of text, recording goes on until the button is pressed again.
          if (cur.isNotBlank()) texts.add(cur.trim())
          rec.reset(stream)
          lastRaw = ""
          segmentStartAt = 0L
          lastActivityAt = now
        }

        if (now - lastActivityAt > AUTO_STOP_SILENCE_MS) {
          autoStopped = true
          break
        }
        if (System.currentTimeMillis() - startedAt > MAX_RECORD_MS) break
      }
      onRecordingEnded()
      val endStart = SystemClock.elapsedRealtime()
      stream.acceptWaveform(FloatArray(SAMPLE_RATE / 2), SAMPLE_RATE)
      stream.inputFinished()
      while (rec.isReady(stream)) {
        rec.decode(stream)
      }
      val last = rec.getResult(stream).text.trim()
      if (last.isNotBlank()) texts.add(last)
      val finalText = joinParts(texts)
      val endMs = SystemClock.elapsedRealtime() - endStart
      stream.release()
      val avgMs = if (chunks > 0) sumChunkMs / chunks else 0
      Log.d(TAG, "final: '$finalText' samples=$totalSamples maxAmp=$maxAmp end=$endMs max=$maxChunkMs avg=$avgMs")
      onStats("Конец: $endMs мс. Блок 100 мс: средн. $avgMs, макс. $maxChunkMs мс")
      if (finalText.isBlank()) {
        if (autoStopped) onAutoStop() else onError("Нет текста. Пик=$maxAmp из 32768, ${totalSamples / SAMPLE_RATE} с")
      } else {
        if (autoStopped) onAutoStop()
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
  }

  fun stop() {
    isRecording = false
  }

  fun release() {
    isRecording = false
    worker?.join(1000)
    recognizer?.release()
    recognizer = null
    whisper?.release()
    whisper = null
  }
}

private fun joinText(
  base: String,
  spoken: String,
): String = if (base.isBlank()) spoken else "${base.trimEnd()} $spoken"

// Offline speech input (sherpa-onnx): Russian (T-one) and English (Whisper).
// Other source languages keep using the system recognizer.
@Composable
fun rememberOfflineSpeechInput(
  input: String,
  from: Language,
  onMessage: (TranslatorMessage) -> Unit,
): (() -> Unit)? {
  val context = LocalContext.current
  val view = LocalView.current
  val googleInput = rememberSpeechInput(input = input, from = from, onMessage = onMessage)
  val currentInput by rememberUpdatedState(input)
  val currentOnMessage by rememberUpdatedState(onMessage)
  val recognizer =
    remember(from.code) { OfflineRussianRecognizer(context.applicationContext, from.code) }
  val main = remember { Handler(Looper.getMainLooper()) }
  val supported = from.code == "ru" || from.code == "en"

  DisposableEffect(recognizer) {
    onDispose {
      recognizer.release()
      VoiceInputState.phase = VoicePhase.IDLE
    }
  }

  fun toast(
    text: String,
    long: Boolean = true,
  ) {
    main.post {
      Toast.makeText(context, text, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }
  }

  // Short sound + vibration. Tones follow the notification volume.
  // Both can be switched off in the app settings.
  fun cue(
    tone: Int,
    haptic: Boolean,
  ) {
    main.post {
      val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
      if (prefs.getBoolean("voice_sound_cues", true)) {
        try {
          val generator = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70)
          generator.startTone(tone, 150)
          main.postDelayed({
            try {
              generator.release()
            } catch (_: Throwable) {
            }
          }, 500)
        } catch (_: Throwable) {
        }
      }
      if (haptic && prefs.getBoolean("voice_vibration", true)) {
        try {
          view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        } catch (_: Throwable) {
        }
      }
    }
  }

  LaunchedEffect(from.code) {
    if (supported) {
      recognizer.preload { result ->
        // Only report problems; a healthy self-test stays silent.
        if (result.startsWith("ошибка") || result == "ПУСТО") {
          toast("Модель не загрузилась: $result")
        }
      }
    }
  }

  fun setPhase(phase: VoicePhase) {
    main.post { VoiceInputState.phase = phase }
  }

  fun startListening() {
    val base = currentInput
    setPhase(VoicePhase.LOADING)
    var lastUiUpdate = 0L
    if (!recognizer.isLoaded()) toast("Загрузка модели, подождите…")
    recognizer.start(
      onReady = {
        toast("Говорите. Нажмите на микрофон ещё раз, чтобы закончить")
        setPhase(VoicePhase.LISTENING)
      },
      onPartial = { partial ->
        val now = SystemClock.uptimeMillis()
        if (partial.isNotBlank() && now - lastUiUpdate >= UI_UPDATE_INTERVAL_MS) {
          lastUiUpdate = now
          main.post { currentOnMessage(TranslatorMessage.TextInput(joinText(base, partial))) }
        }
      },
      onFinal = { spoken ->
        main.post { currentOnMessage(TranslatorMessage.TextInput(joinText(base, spoken))) }
        setPhase(VoicePhase.IDLE)
      },
      onError = { message ->
        toast(message)
        cue(ToneGenerator.TONE_PROP_NACK, false)
        setPhase(VoicePhase.IDLE)
      },
      onDecoding = { toast("Распознаю…", long = false) },
      onBeforeRecord = { cue(ToneGenerator.TONE_PROP_BEEP, true) },
      onRecordingEnded = {
        cue(ToneGenerator.TONE_PROP_ACK, true)
        setPhase(VoicePhase.RECOGNIZING)
      },
      onLongPhrase = {
        toast("Длинная фраза: сделайте паузу, так перевод будет точнее")
        cue(ToneGenerator.TONE_PROP_BEEP2, true)
      },
      onAutoStop = {
        toast("Запись остановлена: давно нет речи")
        setPhase(VoicePhase.IDLE)
      },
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
