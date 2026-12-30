package com.example.aigenstudio

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.compose.LocalImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.random.Random

// ---------- global app state ----------
val currentTab = mutableStateOf(0)
val reusePrompt = mutableStateOf("")

const val DEFAULT_BASE = "https://image.pollinations.ai/prompt/"
const val DEFAULT_MODEL = "flux"
const val DEFAULT_EDIT_MODEL = "kontext"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loader = ImageLoader.Builder(this)
            .okHttpClient {
                OkHttpClient.Builder()
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(240, TimeUnit.SECONDS) // generation can be slow
                    .build()
            }
            .build()
        setContent {
            CompositionLocalProvider(LocalImageLoader provides loader) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    Surface(Modifier.fillMaxSize()) { App() }
                }
            }
        }
    }
}

// ---------- storage helpers ----------
fun prefs(ctx: Context) = ctx.getSharedPreferences("ai_studio", Context.MODE_PRIVATE)
fun getSetting(ctx: Context, key: String, def: String) = prefs(ctx).getString(key, def) ?: def
fun setSetting(ctx: Context, key: String, value: String) { prefs(ctx).edit().putString(key, value).apply() }

data class HistoryItem(val type: String, val prompt: String, val url: String, val time: Long)

fun loadHistory(ctx: Context): List<HistoryItem> {
    return try {
        val arr = JSONArray(prefs(ctx).getString("history", "[]") ?: "[]")
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            HistoryItem(o.getString("t"), o.getString("p"), o.getString("u"), o.optLong("d", 0L))
        }
    } catch (e: Exception) { emptyList() }
}

fun addHistory(ctx: Context, item: HistoryItem) {
    val list = loadHistory(ctx).toMutableList()
    list.removeAll { it.url == item.url }
    list.add(0, item)
    while (list.size > 40) list.removeAt(list.size - 1)
    val arr = JSONArray()
    list.forEach { arr.put(JSONObject().put("t", it.type).put("p", it.prompt).put("u", it.url).put("d", it.time)) }
    prefs(ctx).edit().putString("history", arr.toString()).apply()
}

// ---------- shell ----------
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App() {
    val tabs = listOf("🎨" to "Create", "🖼️" to "Edit", "🕘" to "History", "⚙️" to "Settings")
    Scaffold(
        topBar = { TopAppBar(
            title = { Text("AI Image Studio", fontWeight = FontWeight.Bold) },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF171226))
        ) },
        bottomBar = { NavigationBar(containerColor = Color(0xFF171226)) {
            tabs.forEachIndexed { i, (icon, name) ->
                NavigationBarItem(selected = currentTab.value == i, onClick = { currentTab.value = i },
                    icon = { Text(icon, fontSize = 20.sp) }, label = { Text(name) })
            }
        } }
    ) { pad ->
        when (currentTab.value) {
            0 -> CreateScreen(pad)
            1 -> EditScreen(pad)
            2 -> HistoryScreen(pad)
            else -> SettingsScreen(pad)
        }
    }
}

// ---------- CREATE (text -> image) ----------
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateScreen(pad: PaddingValues) {
    val ctx = LocalContext.current
    var prompt by remember { mutableStateOf("") }
    var style by remember { mutableStateOf("") }
    var size by remember { mutableStateOf(1024 to 1024) }
    var count by remember { mutableStateOf(1) }
    var results by remember { mutableStateOf(listOf<Pair<String, String>>()) }

    LaunchedEffect(reusePrompt.value) {
        if (reusePrompt.value.isNotBlank()) { prompt = reusePrompt.value; reusePrompt.value = "" }
    }

    val styles = listOf(
        "None" to "", "Photo" to "photorealistic, ultra detailed, 8k",
        "Anime" to "anime style, vibrant colors", "3D" to "3d render, pixar style",
        "Cyberpunk" to "cyberpunk, neon lights, futuristic",
        "Fantasy" to "epic fantasy, magical, ethereal",
        "Oil Paint" to "oil painting, textured brushstrokes",
        "Cinematic" to "cinematic, dramatic lighting, film still"
    )
    val ratios = listOf("1:1" to (1024 to 1024), "2:3" to (768 to 1152), "3:2" to (1152 to 768), "16:9" to (1280 to 720))
    val ideas = listOf(
        "A floating island with waterfalls into the sky", "A cozy cabin in a glowing mushroom forest",
        "A cyberpunk samurai in neon Tokyo", "A cute robot drinking coffee in Paris",
        "An astronaut riding a horse on Mars"
    )

    fun buildUrl(p: String): String {
        val base = getSetting(ctx, "baseUrl", DEFAULT_BASE)
        val model = getSetting(ctx, "model", DEFAULT_MODEL)
        val extra = getSetting(ctx, "extraParams", "")
        val full = if (style.isBlank()) p.trim() else "${p.trim()}, $style"
        var url = "${base}${URLEncoder.encode(full, "UTF-8")}?width=${size.first}&height=${size.second}" +
                "&seed=${Random.nextInt(1_000_000)}&model=$model&nologo=true"
        if (extra.isNotBlank()) url = "$url&$extra"
        return url
    }

    LazyColumn(Modifier.padding(pad).imePadding().fillMaxSize().background(Color(0xFF0D0B16)),
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            OutlinedTextField(value = prompt, onValueChange = { prompt = it },
                label = { Text("Describe your image") },
                placeholder = { Text("A golden castle floating in the clouds...") },
                modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 6)
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { prompt = ideas.random() }, Modifier.weight(1f)) { Text("🎲 Surprise") }
                OutlinedButton(onClick = { if (prompt.isNotBlank()) prompt = "${prompt.trim()}, ultra detailed, sharp focus, dramatic lighting" },
                    Modifier.weight(1f)) { Text("🪄 Enhance") }
            }
        }
        item {
            Text("Art style", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(styles) { (name, value) -> FilterChip(selected = style == value, onClick = { style = value }, label = { Text(name) }) }
            }
        }
        item {
            Text("Aspect ratio", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(ratios) { (name, wh) -> FilterChip(selected = size == wh, onClick = { size = wh }, label = { Text(name) }) }
            }
        }
        item {
            Text("How many images", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1, 2, 4).forEach { c -> FilterChip(selected = count == c, onClick = { count = c }, label = { Text("$c") }) }
            }
        }
        item {
            Button(onClick = {
                if (prompt.isBlank()) { Toast.makeText(ctx, "Enter a prompt first", Toast.LENGTH_SHORT).show(); return@Button }
                val full = if (style.isBlank()) prompt.trim() else "${prompt.trim()}, $style"
                results = (1..count).map { buildUrl(prompt) to full }
            }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(if (results.isEmpty()) "✨ Generate" else "🔄 Generate again", fontWeight = FontWeight.Bold)
            }
        }
        items(results) { (url, fullPrompt) ->
            val recorded = remember(url) { mutableStateOf(false) }
            ResultCard(url, fullPrompt, "create", recorded, tall = true)
        }
    }
}

// ---------- EDIT (image -> image) ----------
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditScreen(pad: PaddingValues) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var imageUri by remember { mutableStateOf<Uri?>(null) }
    var editPrompt by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<Pair<String, String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) { imageUri = uri; result = null; status = "" }
    }

    val presets = listOf(
        "🌸 Anime" to "convert to high quality anime style, keep the same person and pose",
        "🧊 Pixar 3D" to "convert to 3D Pixar style render, keep the same person",
        "🌆 Cyberpunk" to "make it cyberpunk with neon lights, keep the same composition",
        "❄️ Snow" to "change the season to winter with snow everywhere, keep the same scene",
        "🌅 Sunset" to "change lighting to golden hour sunset, cinematic, keep the same scene",
        "🖌️ Oil paint" to "convert to a classical oil painting with textured brushstrokes"
    )

    LazyColumn(Modifier.padding(pad).imePadding().fillMaxSize().background(Color(0xFF0D0B16)),
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Button(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                modifier = Modifier.fillMaxWidth()) {
                Text(if (imageUri == null) "📂 Pick a photo" else "📂 Change photo")
            }
        }
        imageUri?.let { uri ->
            item {
                Text("Original", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                AsyncImage(model = uri, contentDescription = null,
                    modifier = Modifier.fillMaxWidth().height(260.dp), contentScale = ContentScale.Crop)
            }
        }
        item {
            Text("Quick edits", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(presets) { (name, value) -> FilterChip(selected = editPrompt == value, onClick = { editPrompt = value }, label = { Text(name) }) }
            }
        }
        item {
            OutlinedTextField(value = editPrompt, onValueChange = { editPrompt = it },
                label = { Text("Describe the edit") },
                placeholder = { Text("e.g. add sunglasses and a beach background, keep my face") },
                modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 6)
        }
        item {
            Button(onClick = {
                val uri = imageUri
                if (uri == null) { Toast.makeText(ctx, "Pick a photo first", Toast.LENGTH_SHORT).show(); return@Button }
                if (editPrompt.isBlank()) { Toast.makeText(ctx, "Describe the edit", Toast.LENGTH_SHORT).show(); return@Button }
                busy = true; status = "Uploading photo…"
                scope.launch {
                    val hosted = uploadImage(ctx, uri)
                    if (hosted == null) { busy = false; status = "❌ Upload failed — check your internet"; return@launch }
                    status = "🪄 AI is editing… this can take up to a minute"
                    val base = getSetting(ctx, "baseUrl", DEFAULT_BASE)
                    val model = getSetting(ctx, "editModel", DEFAULT_EDIT_MODEL)
                    val extra = getSetting(ctx, "extraParams", "")
                    var url = "${base}${URLEncoder.encode(editPrompt.trim(), "UTF-8")}?width=1024&height=1024" +
                            "&model=$model&image=${URLEncoder.encode(hosted, "UTF-8")}&nologo=true"
                    if (extra.isNotBlank()) url = "$url&$extra"
                    result = url to editPrompt.trim()
                }
            }, enabled = !busy, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(if (busy) "⏳ Working…" else "🪄 Edit with AI", fontWeight = FontWeight.Bold)
            }
        }
        if (status.isNotBlank()) item { Text(status, color = Color(0xFFB8B3C7)) }
        if (busy) item { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
        result?.let { (url, p) ->
            item {
                val recorded = remember(url) { mutableStateOf(false) }
                ResultCard(url, p, "edit", recorded, tall = true)
            }
        }
    }
}

// ---------- HISTORY ----------
@Composable
fun HistoryScreen(pad: PaddingValues) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf(loadHistory(ctx)) }
    LazyColumn(Modifier.padding(pad).fillMaxSize().background(Color(0xFF0D0B16)),
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("History (${entries.size})", fontWeight = FontWeight.Bold)
                TextButton(onClick = { clearHistory(ctx); entries = emptyList() }) { Text("Clear all", color = Color(0xFFEF8D8D)) }
            }
        }
        if (entries.isEmpty()) item { Text("Nothing yet. Generated and edited images appear here automatically.", color = Color(0xFF8E88A0)) }
        items(entries) { h ->
            Card(shape = RoundedCornerShape(14.dp)) {
                Column(Modifier.padding(8.dp)) {
                    Text(if (h.type == "edit") "🖼️ Edit" else "✨ Create", fontSize = 12.sp, color = Color(0xFFB8B3C7))
                    Spacer(Modifier.height(6.dp))
                    ResultImage(h.url, 200.dp, {}, {})
                    Spacer(Modifier.height(6.dp))
                    Text(h.prompt, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { scope.launch { saveImage(ctx, h.url) } }, Modifier.weight(1f)) { Text("⬇ Save") }
                        OutlinedButton(onClick = { scope.launch { shareImage(ctx, h.url) } }, Modifier.weight(1f)) { Text("📤 Share") }
                        OutlinedButton(onClick = { reusePrompt.value = h.prompt; currentTab.value = 0 }, Modifier.weight(1f)) { Text("♻️ Reuse") }
                    }
                }
            }
        }
    }
}

// ---------- SETTINGS ----------
@Composable
fun SettingsScreen(pad: PaddingValues) {
    val ctx = LocalContext.current
    var baseUrl by remember { mutableStateOf(getSetting(ctx, "baseUrl", DEFAULT_BASE)) }
    var model by remember { mutableStateOf(getSetting(ctx, "model", DEFAULT_MODEL)) }
    var editModel by remember { mutableStateOf(getSetting(ctx, "editModel", DEFAULT_EDIT_MODEL)) }
    var extra by remember { mutableStateOf(getSetting(ctx, "extraParams", "")) }
    Column(Modifier.padding(pad).fillMaxSize().background(Color(0xFF0D0B16)).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Server settings", fontWeight = FontWeight.Bold)
        OutlinedTextField(baseUrl, { baseUrl = it }, label = { Text("Base URL") }, modifier = Modifier.fillMaxWidth())
        Text("Default: $DEFAULT_BASE", fontSize = 11.sp, color = Color(0xFF8E88A0))
        OutlinedTextField(model, { model = it }, label = { Text("Create model") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(editModel, { editModel = it }, label = { Text("Edit model") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(extra, { extra = it }, label = { Text("Extra URL parameters (optional)") },
            placeholder = { Text("key=value&key2=value2") }, modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            setSetting(ctx, "baseUrl", baseUrl.trim().ifBlank { DEFAULT_BASE })
            setSetting(ctx, "model", model.trim().ifBlank { DEFAULT_MODEL })
            setSetting(ctx, "editModel", editModel.trim().ifBlank { DEFAULT_EDIT_MODEL })
            setSetting(ctx, "extraParams", extra.trim())
            Toast.makeText(ctx, "Saved ✅", Toast.LENGTH_SHORT).show()
        }, modifier = Modifier.fillMaxWidth()) { Text("💾 Save settings") }
        Text("The app adds no prompt filters of its own — what the server allows is up to the server/model you connect to.",
            fontSize = 12.sp, color = Color(0xFF8E88A0))
    }
}

// ---------- shared UI ----------
@Composable
fun ResultImage(url: String, height: Dp, onSuccess: () -> Unit, onError: () -> Unit) {
    var state by remember(url) { mutableStateOf(0) } // 0=loading 1=ok 2=failed
    Box(Modifier.fillMaxWidth().height(height), contentAlignment = Alignment.Center) {
        if (state == 0) CircularProgressIndicator()
        if (state == 2) Text("❌ Failed — try again")
        AsyncImage(model = url, contentDescription = null,
            modifier = Modifier.fillMaxSize().alpha(if (state == 1) 1f else 0f),
            contentScale = ContentScale.Crop,
            onSuccess = { state = 1; onSuccess() },
            onError = { state = 2; onError() })
    }
}

@Composable
fun ResultCard(url: String, fullPrompt: String, type: String, recorded: MutableState<Boolean>, tall: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    Column {
        ResultImage(url, if (tall) 400.dp else 200.dp,
            onSuccess = {
                if (!recorded.value) {
                    recorded.value = true
                    addHistory(ctx, HistoryItem(type, fullPrompt, url, System.currentTimeMillis()))
                }
            },
            onError = {})
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { scope.launch { saveImage(ctx, url) } }, Modifier.weight(1f)) { Text("⬇ Save") }
            OutlinedButton(onClick = { scope.launch { shareImage(ctx, url) } }, Modifier.weight(1f)) { Text("📤 Share") }
            OutlinedButton(onClick = { reusePrompt.value = fullPrompt; currentTab.value = 0 }, Modifier.weight(1f)) { Text("♻️ Reuse") }
        }
    }
}

// ---------- network helpers ----------
suspend fun uploadImage(ctx: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
    try {
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext null
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("reqtype", "fileupload")
            .addFormDataPart("fileToUpload", "photo.jpg", bytes.toRequestBody("image/jpeg".toMediaTypeOrNull()))
            .build()
        val client = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()
        client.newCall(Request.Builder().url("https://catbox.moe/user/api.php").post(body).execute()).use { res ->
            val text = res.body?.string()?.trim()
            if (text != null && text.startsWith("http")) text else null
        }
    } catch (e: Exception) { null }
}

suspend fun saveImage(ctx: Context, url: String) = withContext(Dispatchers.IO) {
    try {
        val client = OkHttpClient.Builder().readTimeout(180, TimeUnit.SECONDS).build()
        val bytes = client.newCall(Request.Builder().url(url).build()).execute().use { it.body?.bytes() }
        if (bytes == null) { withContext(Dispatchers.Main) { Toast.makeText(ctx, "Download failed", Toast.LENGTH_SHORT).show() }; return@withContext }
        val name = "AI_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AI Image Studio")
            }
            val out = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            out?.let { ctx.contentResolver.openOutputStream(it)?.use { s -> s.write(bytes) } }
            withContext(Dispatchers.Main) { Toast.makeText(ctx, "Saved to Gallery → Pictures/AI Image Studio ✅", Toast.LENGTH_LONG).show() }
        } else {
            val dir = File(ctx.getExternalFilesDir(null), "AI Images").apply { mkdirs() }
            File(dir, "$name.jpg").writeBytes(bytes)
            withContext(Dispatchers.Main) { Toast.makeText(ctx, "Saved to app folder (Android 9)", Toast.LENGTH_LONG).show() }
        }
    } catch (e: Exception) {
        withContext(Dispatchers.Main) { Toast.makeText(ctx, "Save failed", Toast.LENGTH_SHORT).show() }
    }
}

suspend fun shareImage(ctx: Context, url: String) = withContext(Dispatchers.IO) {
    try {
        val client = OkHttpClient.Builder().readTimeout(180, TimeUnit.SECONDS).build()
        val bytes = client.newCall(Request.Builder().url(url).build()).execute().use { it.body?.bytes() } ?: return@withContext
        val dir = File(ctx.cacheDir, "shared").apply { mkdirs() }
        val f = File(dir, "share_${System.currentTimeMillis()}.jpg")
        f.writeBytes(bytes)
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        withContext(Dispatchers.Main) { ctx.startActivity(Intent.createChooser(intent, "Share image")) }
    } catch (e: Exception) {
        withContext(Dispatchers.Main) { Toast.makeText(ctx, "Share failed", Toast.LENGTH_SHORT).show() }
    }
}
