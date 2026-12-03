package com.example.mp3cutter

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.*
import androidx.media3.transformer.Composition
import java.io.File
import kotlin.math.log10

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { CutterScreen() }
            }
        }
    }
}

private fun clippedItem(uri: Uri, startMs: Long, endMs: Long): MediaItem =
    MediaItem.Builder()
        .setUri(uri)
        .setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(startMs)
                .setEndPositionMs(endMs)
                .build()
        ).build()

private fun readDuration(context: Context, uri: Uri): Long {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(context, uri)
        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
    } finally {
        r.release()
    }
}

private fun fmt(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

/** يحفظ الملف الناتج في مجلد Music/MP3Cutter (يتطلب minSdk 29). */
private fun saveToMusic(context: Context, file: File): Boolean {
    val values = ContentValues().apply {
        put(MediaStore.Audio.Media.DISPLAY_NAME, file.name)
        put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
        put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/MP3Cutter")
    }
    val uri = context.contentResolver
        .insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return false
    context.contentResolver.openOutputStream(uri)?.use { out ->
        file.inputStream().use { it.copyTo(out) }
    }
    return true
}

@OptIn(ExperimentalMaterial3Api::class, UnstableApi::class)
@Composable
fun CutterScreen() {
    val context = LocalContext.current

    var uri by remember { mutableStateOf<Uri?>(null) }
    var durationMs by remember { mutableStateOf(0L) }
    var range by remember { mutableStateOf(0f..1f) }
    var volume by remember { mutableStateOf(1f) } // 1.0 = الأصلي، 2.0 = الضعف
    var exporting by remember { mutableStateOf(false) }

    // ---- المشغّل + مكبّر الصوت (لمعاينة قيم أعلى من 100%) ----
    var enhancer by remember { mutableStateOf<LoudnessEnhancer?>(null) }
    val player = remember { ExoPlayer.Builder(context).build() }

    DisposableEffect(Unit) {
        val listener = object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                enhancer?.release()
                enhancer = try {
                    LoudnessEnhancer(audioSessionId)
                } catch (e: Exception) {
                    null
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            enhancer?.release()
            player.release()
        }
    }

    // تطبيق مستوى الصوت على المعاينة
    LaunchedEffect(volume, enhancer) {
        player.volume = volume.coerceAtMost(1f)
        enhancer?.let {
            val gainMb = if (volume > 1f) (2000 * log10(volume.toDouble())).toInt() else 0
            it.setTargetGain(gainMb)
            it.setEnabled(volume > 1f)
        }
    }

    // ---- اختيار الملف ----
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) {
            player.stop()
            uri = picked
            durationMs = readDuration(context, picked)
            range = 0f..durationMs.toFloat()
        }
    }

    // ---- التصدير ----
    fun export() {
        val src = uri ?: return
        val start = range.start.toLong()
        val end = range.endInclusive.toLong()
        exporting = true

        val gain = ChannelMixingAudioProcessor().apply {
            for (ch in 1..2) {
                putChannelMixingMatrix(ChannelMixingMatrix.create(ch, ch).scaleBy(volume))
            }
        }
        val edited = EditedMediaItem.Builder(clippedItem(src, start, end))
            .setEffects(Effects(listOf(gain), emptyList()))
            .build()

        val out = File(context.cacheDir, "cut_${System.currentTimeMillis()}.m4a")

        Transformer.Builder(context)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    Thread {
                        val ok = try { saveToMusic(context, out) } catch (e: Exception) { false }
                        out.delete()
                        android.os.Handler(context.mainLooper).post {
                            exporting = false
                            Toast.makeText(
                                context,
                                if (ok) "تم الحفظ في Music/MP3Cutter" else "فشل الحفظ",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }.start()
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    exporting = false
                    Toast.makeText(context, "خطأ: ${exportException.message}", Toast.LENGTH_LONG).show()
                }
            })
            .build()
            .start(edited, out.absolutePath)
    }

    // ---- الواجهة ----
    Column(
        Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("قص المقاطع الصوتية", style = MaterialTheme.typography.headlineSmall)

        Button(onClick = { picker.launch(arrayOf("audio/*")) }) {
            Text(if (uri == null) "اختيار ملف MP3" else "تغيير الملف")
        }

        if (uri != null && durationMs > 0) {
            Text("القص: ${fmt(range.start.toLong())}  ←  ${fmt(range.endInclusive.toLong())}")
            RangeSlider(
                value = range,
                onValueChange = { range = it },
                valueRange = 0f..durationMs.toFloat()
            )

            Text("مستوى الصوت: ${(volume * 100).toInt()}%")
            Slider(
                value = volume,
                onValueChange = { volume = it },
                valueRange = 0f..2f
            )

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = {
                    player.setMediaItem(
                        clippedItem(uri!!, range.start.toLong(), range.endInclusive.toLong())
                    )
                    player.prepare()
                    player.play()
                }) { Text("معاينة") }

                OutlinedButton(onClick = { player.pause() }) { Text("إيقاف") }

                Button(onClick = { export() }, enabled = !exporting) {
                    Text(if (exporting) "جاري الحفظ..." else "حفظ")
                }
            }

            if (exporting) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}
