package com.sunnysangip.burmesetts

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) { TtsScreen() }
            }
        }
    }
}

private val VOICES = listOf(
    "နီလာ (မိန်းကလေးအသံ)" to "my-MM-NilarNeural",
    "သီဟ (ယောကျ်ားအသံ)" to "my-MM-ThihaNeural"
)

@Composable
fun TtsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var text by remember { mutableStateOf("") }
    var voiceIdx by remember { mutableIntStateOf(0) }
    var rate by remember { mutableFloatStateOf(0f) }      // -50..+100 %
    var pitch by remember { mutableFloatStateOf(0f) }     // -50..+50 Hz
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var lastFile by remember { mutableStateOf<File?>(null) }

    var recording by remember { mutableStateOf(false) }
    var recorder by remember { mutableStateOf<MediaRecorder?>(null) }
    val cloneSample = remember { File(context.filesDir, "clone-sample.m4a") }
    var hasSample by remember { mutableStateOf(cloneSample.exists()) }
    var sampleTranscript by remember { mutableStateOf("") }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            try {
                val rec = MediaRecorder(context)
                rec.setAudioSource(MediaRecorder.AudioSource.MIC)
                rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioSamplingRate(24000)
                rec.setOutputFile(cloneSample.absolutePath)
                rec.prepare(); rec.start()
                recorder = rec; recording = true
                status = "အသံသွင်းနေပါတယ်… ၁၀–၃၀ စက္ကန့် ပြောပါ"
            } catch (e: Exception) {
                status = "အသံသွင်း မရပါ: ${e.message}"
            }
        } else status = "မိုက်ခရိုဖုန်း ခွင့်ပြုချက် လိုပါတယ်"
    }

    fun playFile(file: File) {
        try {
            val mp = MediaPlayer()
            mp.setDataSource(file.absolutePath)
            mp.prepare(); mp.start()
            mp.setOnCompletionListener { it.release() }
        } catch (e: Exception) {
            status = "ဖွင့်မရပါ: ${e.message}"
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("မြန်မာ Text to Voice", style = MaterialTheme.typography.headlineSmall)

        OutlinedTextField(
            value = text, onValueChange = { text = it },
            label = { Text("စာသား ရိုက်ထည့်ပါ") },
            modifier = Modifier.fillMaxWidth().height(160.dp)
        )
        Text("စာလုံး ${text.length} လုံး", style = MaterialTheme.typography.bodySmall)

        Text("အသံ ရွေးပါ", style = MaterialTheme.typography.titleMedium)
        VOICES.forEachIndexed { i, (label, _) ->
            Row {
                RadioButton(selected = voiceIdx == i, onClick = { voiceIdx = i })
                Text(label, modifier = Modifier.padding(top = 12.dp))
            }
        }

        Text("အရှိန်: ${rate.toInt()}%")
        Slider(value = rate, onValueChange = { rate = it }, valueRange = -50f..100f)
        Text("အသံအနိမ့်အမြင့်: ${pitch.toInt()} Hz")
        Slider(value = pitch, onValueChange = { pitch = it }, valueRange = -50f..50f)

        Button(
            enabled = !busy && text.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                busy = true; status = "အသံ ထုတ်နေပါတယ်…"
                scope.launch {
                    try {
                        val bytes = withContext(Dispatchers.IO) {
                            EdgeTts.synthesize(text.trim(), VOICES[voiceIdx].second, rate.toInt(), pitch.toInt())
                        }
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                        val out = File(context.getExternalFilesDir(null), "tts-$stamp.mp3")
                        out.writeBytes(bytes)
                        lastFile = out
                        status = "ပြီးပါပြီ ✓ ${out.name}"
                        playFile(out)
                    } catch (e: Exception) {
                        status = "မရပါ: ${e.message}"
                    } finally { busy = false }
                }
            }
        ) { Text(if (busy) "လုပ်နေပါတယ်…" else "▶ အသံထုတ်ပြီး ဖွင့်မယ်") }

        lastFile?.let { f ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { playFile(f) }) { Text("ပြန်ဖွင့်မယ်") }
                Text(f.name, modifier = Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodySmall)
            }
        }

        HorizontalDivider()
        Text("ကိုယ့်အသံ Clone (စမ်းသပ်ဆဲ)", style = MaterialTheme.typography.titleMedium)
        Text(
            "ကိုယ့်အသံကို ၁၀–၃၀ စက္ကန့် သွင်းထားပါ။ Clone အင်ဂျင် ချိတ်ပြီးရင် ဒီအသံနဲ့ စာဖတ်ပြနိုင်ပါမယ်။",
            style = MaterialTheme.typography.bodySmall
        )
        if (!recording) {
            OutlinedButton(onClick = {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }) { Text(if (hasSample) "🎙 အသံအသစ် ပြန်သွင်းမယ်" else "🎙 အသံသွင်းမယ်") }
        } else {
            Button(onClick = {
                try { recorder?.stop(); recorder?.release() } catch (_: Exception) {}
                recorder = null; recording = false; hasSample = cloneSample.exists()
                status = "အသံသွင်းပြီးပါပြီ ✓"
            }) { Text("⏹ ရပ်မယ်") }
        }
        if (hasSample) {
            OutlinedButton(onClick = { playFile(cloneSample) }) { Text("သွင်းထားတဲ့အသံ ဖွင့်ကြည့်မယ်") }
            OutlinedTextField(
                value = sampleTranscript, onValueChange = { sampleTranscript = it },
                label = { Text("သွင်းထားတဲ့အသံမှာ ပြောထားတဲ့ စာသား") },
                modifier = Modifier.fillMaxWidth()
            )
        }

        if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodyMedium)
    }
}
