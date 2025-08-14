package com.example.wifimapper

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.clipToBounds
import androidx.core.content.ContextCompat
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

// ---------------- Navegación ----------------
sealed class Screen(val route: String, val title: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    object Scanner : Screen("scanner", "Escáner", Icons.Default.Scanner)
    object Mapper : Screen("mapper", "Mapeo", Icons.Default.Map)
    object Settings : Screen("settings", "Ajustes", Icons.Default.Settings)
}
val navigationItems = listOf(Screen.Scanner, Screen.Mapper, Screen.Settings)

// ---------------- Datos ----------------
data class MeasurementPoint(
    val uid: Long,       // identificador interno único
    val userId: Int,     // ID numérico ingresado
    val position: Offset,
    // Radio (instantáneo original y derivados del promedio)
    val rssi: Int,           // instantáneo (compatibilidad)
    val snr: Int,            // con rssiAvg - noiseFloor
    val ssid: String,
    val deviceIp: String?,
    val apIp: String?,
    val apMac: String?,
    val band: String?,       // no persistir/exportar
    // --- NUEVO ---
    val timestamp: Long,     // epoch millis
    val rssiAvg: Int,        // promedio
    val rssiMin: Int,
    val rssiMax: Int,
    val sampleCount: Int
)

// ---------------- Constantes ----------------
const val PREFS_NAME = "WiFiMapperPrefs"
const val KEY_NOISE_FLOOR = "noise_floor"
const val KEY_REFRESH_TIME = "refresh_time"
const val KEY_POINT_SIZE = "point_size"
const val DEFAULT_NOISE_FLOOR = -92
const val DEFAULT_REFRESH_TIME = 2000L // 2s
const val DEFAULT_POINT_SIZE = 10f     // radio en píxeles pantalla

// Persistencia (estado de la app)
const val KEY_SAVED_STATE = "saved_state_v3"  // CSV: 1a línea MAP_URI,<uri or EMPTY>, resto puntos

// --- NUEVO: configuración de muestreo
const val KEY_RSSI_SAMPLES = "rssi_samples"
const val KEY_RSSI_INTERVAL = "rssi_interval_ms"
const val DEFAULT_RSSI_SAMPLES = 10
const val DEFAULT_RSSI_INTERVAL = 100L

class MainActivity : ComponentActivity() {
    private lateinit var wifiManager: WifiManager
    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _: Boolean -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        askForPermissions()
        setContent { MaterialTheme { MainApp(wifiManager) } }
    }

    private fun askForPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }
}

@Composable
fun MainApp(wifiManager: WifiManager) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    var imageUri by remember { mutableStateOf<Uri?>(null) }
    var measurementPoints by remember { mutableStateOf<List<MeasurementPoint>>(emptyList()) }

    // --- Cargar estado al iniciar (si existe)
    LaunchedEffect(Unit) {
        val csv = prefs.getString(KEY_SAVED_STATE, null)
        if (!csv.isNullOrEmpty()) {
            val lines = csv.split("\n").filter { it.isNotBlank() }
            if (lines.isNotEmpty() && lines[0].startsWith("MAP_URI,")) {
                val mapVal = lines[0].removePrefix("MAP_URI,")
                imageUri = if (mapVal == "EMPTY") null else Uri.parse(mapVal)
            }
            val points = lines.drop(1).mapNotNull { line ->
                val parts = line.split(',')
                // userId,x,y,rssi,snr,ssid,deviceIp,apIp,apMac,timestamp,rssiAvg,rssiMin,rssiMax,sampleCount
                if (parts.size >= 6) {
                    val hasNew = parts.size >= 15
                    MeasurementPoint(
                        uid = System.currentTimeMillis(),
                        userId = parts.getOrNull(0)?.toIntOrNull() ?: 0,
                        position = Offset(parts.getOrNull(1)?.toFloatOrNull() ?: 0f, parts.getOrNull(2)?.toFloatOrNull() ?: 0f),
                        rssi = parts.getOrNull(3)?.toIntOrNull() ?: 0,
                        snr = parts.getOrNull(4)?.toIntOrNull() ?: 0,
                        ssid = parts.getOrNull(5) ?: "",
                        deviceIp = parts.getOrNull(6),
                        apIp = parts.getOrNull(7),
                        apMac = parts.getOrNull(8),
                        band = null, // no persistimos banda
                        timestamp = if (hasNew) parts.getOrNull(9)?.toLongOrNull() ?: System.currentTimeMillis() else System.currentTimeMillis(),
                        rssiAvg = if (hasNew) parts.getOrNull(10)?.toIntOrNull() ?: (parts.getOrNull(3)?.toIntOrNull() ?: 0) else (parts.getOrNull(3)?.toIntOrNull() ?: 0),
                        rssiMin = if (hasNew) parts.getOrNull(11)?.toIntOrNull() ?: (parts.getOrNull(3)?.toIntOrNull() ?: 0) else (parts.getOrNull(3)?.toIntOrNull() ?: 0),
                        rssiMax = if (hasNew) parts.getOrNull(12)?.toIntOrNull() ?: (parts.getOrNull(3)?.toIntOrNull() ?: 0) else (parts.getOrNull(3)?.toIntOrNull() ?: 0),
                        sampleCount = if (hasNew) parts.getOrNull(13)?.toIntOrNull() ?: 1 else 1
                    )
                } else null
            }
            if (points.isNotEmpty()) measurementPoints = points
        }
    }

    // --- Guardar estado automáticamente ante cambios (sin band)
    fun saveStateToPrefs(points: List<MeasurementPoint>, uri: Uri?) {
        val header = "MAP_URI," + (uri?.toString() ?: "EMPTY")
        val body = points.joinToString("\n") { p ->
            "${p.userId},${p.position.x},${p.position.y},${p.rssi},${p.snr},${p.ssid}," +
            "${p.deviceIp ?: ""},${p.apIp ?: ""},${p.apMac ?: ""}," +
            "${p.timestamp},${p.rssiAvg},${p.rssiMin},${p.rssiMax},${p.sampleCount}"
        }
        val csv = if (body.isEmpty()) header else "$header\n$body"
        prefs.edit().putString(KEY_SAVED_STATE, csv).apply()
    }

    // Observa cambios para persistir
    LaunchedEffect(measurementPoints, imageUri) {
        saveStateToPrefs(measurementPoints, imageUri)
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        imageUri = uri
        saveStateToPrefs(measurementPoints, imageUri)
    }

    val navController = rememberNavController()
    Scaffold(bottomBar = { BottomNavigationBar(navController) }) { paddingValues ->
        AppNavHost(
            navController = navController,
            wifiManager = wifiManager,
            modifier = Modifier.padding(paddingValues),
            imageUri = imageUri,
            measurementPoints = measurementPoints,
            onPointsChange = { measurementPoints = it },
            onLaunchImagePicker = { imagePickerLauncher.launch("image/*") },
            onImageUriChange = { newUri -> imageUri = newUri },
            onResetAll = {
                measurementPoints = emptyList()
                prefs.edit().putString(KEY_SAVED_STATE, "MAP_URI," + (imageUri?.toString() ?: "EMPTY")).apply()
            }
        )
    }
}

@Composable
fun BottomNavigationBar(navController: NavController) {
    NavigationBar {
        val navBackStackEntry by navController.currentBackStackEntryAsState()
        val currentRoute = navBackStackEntry?.destination?.route
        navigationItems.forEach { screen ->
            NavigationBarItem(
                icon = { Icon(screen.icon, contentDescription = screen.title) },
                label = { Text(screen.title) },
                selected = currentRoute == screen.route,
                onClick = {
                    navController.navigate(screen.route) {
                        popUpTo(navController.graph.startDestinationId) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                }
            )
        }
    }
}

@Composable
fun AppNavHost(
    navController: NavHostController,
    wifiManager: WifiManager,
    modifier: Modifier = Modifier,
    imageUri: Uri?,
    measurementPoints: List<MeasurementPoint>,
    onPointsChange: (List<MeasurementPoint>) -> Unit,
    onLaunchImagePicker: () -> Unit,
    onImageUriChange: (Uri?) -> Unit,
    onResetAll: () -> Unit
) {
    NavHost(navController, startDestination = Screen.Scanner.route, modifier = modifier) {
        composable(Screen.Scanner.route) { WifiScannerScreen(wifiManager) }
        composable(Screen.Mapper.route) {
            WifiMapperScreen(
                wifiManager,
                imageUri,
                measurementPoints,
                onPointsChange,
                onResetAll = onResetAll
            )
        }
        composable(Screen.Settings.route) { SettingsScreen(measurementPoints, onPointsChange, onLaunchImagePicker, onImageUriChange) }
    }
}

// ---------------- Escáner ----------------
@Composable
fun WifiScannerScreen(wifiManager: WifiManager) {
    val context = LocalContext.current
    var scanResults by remember { mutableStateOf<List<ScanResult>>(emptyList()) }
    var isScanning by remember { mutableStateOf(false) }

    val wifiScanReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val success = intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)
            if (success) {
                try { scanResults = wifiManager.scanResults.sortedByDescending { it.level } } catch (_: SecurityException) {}
            }
            isScanning = false
        }
    }

    DisposableEffect(Unit) {
        val intentFilter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
        context.registerReceiver(wifiScanReceiver, intentFilter)
        if (wifiManager.startScan()) isScanning = true
        onDispose { context.unregisterReceiver(wifiScanReceiver) }
    }

    Scaffold(
        floatingActionButton = {
            FloatingActionButton(onClick = { if (!isScanning) if (wifiManager.startScan()) isScanning = true }) {
                Icon(Icons.Default.Refresh, contentDescription = "Refrescar")
            }
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier.fillMaxSize().padding(paddingValues).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("Escáner de Redes WiFi", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(bottom = 16.dp))
            if (isScanning && scanResults.isEmpty()) {
                CircularProgressIndicator()
                Text("Escaneando...", modifier = Modifier.padding(top = 8.dp))
            } else if (scanResults.isEmpty()) {
                Text("No se encontraron redes. Intenta refrescar.")
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(scanResults) { result -> ScanResultCard(result) }
                }
            }
        }
    }
}

// ---------------- Mapper ----------------
@Composable
fun WifiMapperScreen(
    wifiManager: WifiManager,
    imageUri: Uri?,
    measurementPoints: List<MeasurementPoint>,
    onPointsChange: (List<MeasurementPoint>) -> Unit,
    onResetAll: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    val noiseFloor by remember { mutableStateOf(prefs.getInt(KEY_NOISE_FLOOR, DEFAULT_NOISE_FLOOR)) }
    val refreshTime by remember { mutableStateOf(prefs.getLong(KEY_REFRESH_TIME, DEFAULT_REFRESH_TIME)) }
    val pointSize by remember { mutableStateOf(prefs.getFloat(KEY_POINT_SIZE, DEFAULT_POINT_SIZE)) }
    val rssiSamples by remember { mutableStateOf(prefs.getInt(KEY_RSSI_SAMPLES, DEFAULT_RSSI_SAMPLES)) }
    val rssiInterval by remember { mutableStateOf(prefs.getLong(KEY_RSSI_INTERVAL, DEFAULT_RSSI_INTERVAL)) }

    var currentSsid by remember { mutableStateOf("No conectado") }
    var currentRssi by remember { mutableStateOf(0) }
    var currentSnr by remember { mutableStateOf(0) }
    var currentApMac by remember { mutableStateOf<String?>(null) }
    var currentDeviceIp by remember { mutableStateOf<String?>(null) }
    var currentGatewayIp by remember { mutableStateOf<String?>(null) }
    var currentBand by remember { mutableStateOf<String?>(null) }
    var currentFrequency by remember { mutableStateOf(0) }

    // Undo/Redo
    var undoStack by remember { mutableStateOf<List<List<MeasurementPoint>>>(emptyList()) }
    var redoStack by remember { mutableStateOf<List<List<MeasurementPoint>>>(emptyList()) }
    fun pushHistory(before: List<MeasurementPoint>) {
        undoStack = undoStack + listOf(before)
        redoStack = emptyList()
    }

    // Pan & Zoom + centrado
    var scale by remember { mutableStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var canvasSize by remember { mutableStateOf(IntSize(0, 0)) }
    var initialCentered by remember { mutableStateOf(false) }

    // Imagen
    val defaultImageBitmap: ImageBitmap? = remember {
        try { BitmapFactory.decodeResource(context.resources, R.drawable.default_plan).asImageBitmap() } catch (_: Exception) { null }
    }
    val userImageBitmap by remember(imageUri) {
        derivedStateOf {
            imageUri?.let {
                try {
                    if (Build.VERSION.SDK_INT < 28) {
                        @Suppress("DEPRECATION")
                        android.provider.MediaStore.Images.Media.getBitmap(context.contentResolver, it)
                    } else {
                        val src = ImageDecoder.createSource(context.contentResolver, it)
                        ImageDecoder.decodeBitmap(src)
                    }.asImageBitmap()
                } catch (_: Exception) { null }
            }
        }
    }
    val finalImageBitmap = userImageBitmap ?: defaultImageBitmap

    // Snapshot-safe states para gestos/creación
    val pointsState by rememberUpdatedState(measurementPoints)
    val pointSizeState by rememberUpdatedState(pointSize)
    val ssidState by rememberUpdatedState(currentSsid)
    val rssiState by rememberUpdatedState(currentRssi)
    val devIpState by rememberUpdatedState(currentDeviceIp)
    val gwIpState by rememberUpdatedState(currentGatewayIp)
    val apMacState by rememberUpdatedState(currentApMac)
    val bandState by rememberUpdatedState(currentBand)
    val samplesState by rememberUpdatedState(rssiSamples)
    val intervalState by rememberUpdatedState(rssiInterval)
    val noiseState by rememberUpdatedState(noiseFloor)

    // Datos WiFi periódicos + banda
    LaunchedEffect(refreshTime) {
        while (true) {
            try {
                val info: WifiInfo = wifiManager.connectionInfo
                currentSsid = if (info.ssid == WifiManager.UNKNOWN_SSID) "No conectado" else info.ssid.removeSurrounding("\"")
                currentRssi = info.rssi
                currentSnr = currentRssi - noiseFloor
                currentApMac = info.bssid
                currentDeviceIp = ipIntToString(info.ipAddress)
                currentGatewayIp = ipIntToString(wifiManager.dhcpInfo?.gateway ?: 0)
                currentFrequency = info.frequency
                currentBand = frequencyToBand(info.frequency)
            } catch (_: SecurityException) {
                currentSsid = "Permiso denegado"
                currentApMac = null
                currentDeviceIp = null
                currentGatewayIp = null
                currentBand = null
                currentFrequency = 0
            }
            delay(refreshTime)
        }
    }

    // Helpers de transformación
    fun fitScaleForImage(bmp: ImageBitmap, canvas: IntSize): Float {
        if (canvas.width <= 0 || canvas.height <= 0) return 1f
        val sx = canvas.width.toFloat() / bmp.width.toFloat()
        val sy = canvas.height.toFloat() / bmp.height.toFloat()
        return min(sx, sy).coerceIn(0.3f, 6f) // exacto a pantalla (sin márgenes)
    }
    fun clampedOffset(bmp: ImageBitmap, scaleVal: Float, canvas: IntSize, desired: Offset): Offset {
        val imgW = bmp.width * scaleVal
        val imgH = bmp.height * scaleVal
        val cw = canvas.width.toFloat()
        val ch = canvas.height.toFloat()

        val minX = if (imgW > cw) cw - imgW else (cw - imgW) / 2f
        val maxX = if (imgW > cw) 0f else (cw - imgW) / 2f

        val minY = if (imgH > ch) ch - imgH else (ch - imgH) / 2f
        val maxY = if (imgH > ch) 0f else (ch - imgH) / 2f

        return Offset(
            x = desired.x.coerceIn(minX, maxX),
            y = desired.y.coerceIn(minY, maxY)
        )
    }
    fun centerFit(setScale: Boolean = true) {
        val bmp = finalImageBitmap ?: return
        if (canvasSize.width == 0 || canvasSize.height == 0) return
        val targetScale = if (setScale) fitScaleForImage(bmp, canvasSize) else scale
        val cw = canvasSize.width.toFloat()
        val ch = canvasSize.height.toFloat()
        val imgW = bmp.width * targetScale
        val imgH = bmp.height * targetScale
        val centered = Offset((cw - imgW) / 2f, (ch - imgH) / 2f)
        if (setScale) scale = targetScale
        offset = clampedOffset(bmp, if (setScale) targetScale else scale, canvasSize, centered)
    }

    // Centrado inicial
    LaunchedEffect(finalImageBitmap, canvasSize) {
        if (!initialCentered && finalImageBitmap != null && canvasSize.width > 0 && canvasSize.height > 0) {
            centerFit(setScale = true)
            initialCentered = true
        }
    }

    // ---- Estado para pedir el ID del punto ----
    var showIdDialog by remember { mutableStateOf(false) }
    var pendingWorldTap by remember { mutableStateOf<Offset?>(null) }
    var idInput by remember { mutableStateOf("") }
    val nextSequentialId = (pointsState.maxOfOrNull { it.userId } ?: 0) + 1
    val idAsInt = idInput.toIntOrNull()
    val idExists = idAsInt != null && pointsState.any { it.userId == idAsInt }
    val idValid = idAsInt != null && !idExists

    // Dialogo de detalles
    var showDetails by remember { mutableStateOf(false) }
    var selectedPoint by remember { mutableStateOf<MeasurementPoint?>(null) }

    // Confirm reset
    var showResetConfirm by remember { mutableStateOf(false) }

    // Coroutine scope para muestrear RSSI al crear punto
    val scope = rememberCoroutineScope()
    var measuring by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Header + Undo/Redo + Reset (título corto: WiFi Scan)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("WiFi Scan", style = MaterialTheme.typography.headlineSmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = {
                        if (undoStack.isNotEmpty()) {
                            val prev = undoStack.last()
                            undoStack = undoStack.dropLast(1)
                            redoStack = redoStack + listOf(pointsState)
                            onPointsChange(prev)
                        }
                    },
                    enabled = undoStack.isNotEmpty()
                ) { Icon(Icons.Default.Undo, contentDescription = "Deshacer") }

                IconButton(
                    onClick = {
                        if (redoStack.isNotEmpty()) {
                            val next = redoStack.last()
                            redoStack = redoStack.dropLast(1)
                            undoStack = undoStack + listOf(pointsState)
                            onPointsChange(next)
                        }
                    },
                    enabled = redoStack.isNotEmpty()
                ) { Icon(Icons.Default.Redo, contentDescription = "Rehacer") }

                IconButton(onClick = { showResetConfirm = true }) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = "Reiniciar medición")
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // Panel superior — formato solicitado con colores de radio
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Text("Red: $currentSsid - Band: ${currentBand ?: "-"}", fontWeight = FontWeight.Bold)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("RSSI: $currentRssi dBm", color = getSignalColor(currentRssi))
                Text("SNR: $currentSnr dB", color = getSnrColor(currentSnr))
            }
            Text("IP: ${currentDeviceIp ?: "-"}")
            Text("GW: ${currentGatewayIp ?: "-"}")
            Text("AP-MAC: ${currentApMac ?: "-"}")
        }

        Spacer(Modifier.height(12.dp))

        // --- Área gris original ---
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color.LightGray.copy(alpha = 0.2f))
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .onSizeChanged { canvasSize = it }
                    .pointerInput(Unit) {
                        // Zoom + Pan con foco bajo el dedo y clamping al área gris
                        detectTransformGestures { centroid, pan, zoom, _ ->
                            val bmp = finalImageBitmap ?: return@detectTransformGestures
                            val oldScale = scale
                            val newScale = (scale * zoom).coerceIn(0.3f, 6f)

                            val focusBefore = (centroid - offset) / oldScale
                            val desiredOffset = centroid - focusBefore * newScale + pan

                            scale = newScale
                            offset = clampedOffset(bmp, newScale, canvasSize, desiredOffset)
                        }
                    }
                    .pointerInput(pointsState, scale, offset) {
                        // Tap: si toca un punto -> detalles; si no -> crear (con ID sugerido)
                        // Long-press: borrar
                        detectTapGestures(
                            onTap = { tap ->
                                val worldTap = (tap - offset) / scale
                                val hit = pointsState.findLast {
                                    (it.position - worldTap).getDistance() <= (pointSizeState + 20f) / scale
                                }
                                if (hit != null) {
                                    selectedPoint = hit
                                    showDetails = true
                                } else {
                                    pendingWorldTap = worldTap
                                    idInput = nextSequentialId.toString()
                                    showIdDialog = true
                                }
                            },
                            onLongPress = { press ->
                                val worldPress = (press - offset) / scale
                                val hit = pointsState.findLast {
                                    (it.position - worldPress).getDistance() <= (pointSizeState + 20f) / scale
                                }
                                if (hit != null) {
                                    pushHistory(pointsState)
                                    onPointsChange(pointsState.filter { p -> p.uid != hit.uid })
                                }
                            }
                        )
                    }
            ) {
                // Dibujo del plano y puntos dentro del área gris
                clipRect {
                    finalImageBitmap?.let { bmp ->
                        val dstSize = IntSize((bmp.width * scale).roundToInt(), (bmp.height * scale).roundToInt())
                        drawImage(
                            image = bmp,
                            dstOffset = IntOffset(offset.x.roundToInt(), offset.y.roundToInt()),
                            dstSize = dstSize
                        )
                    }
                    pointsState.forEach { p ->
                        val cx = p.position.x * scale + offset.x
                        val cy = p.position.y * scale + offset.y
                        drawCircle(color = getSignalColor(p.rssiAvg), radius = pointSize, center = Offset(cx, cy))
                    }
                }
            }

            // Botón centrar (fit-to-screen exacto)
            FloatingActionButton(
                onClick = { centerFit(setScale = true) },
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)
            ) { Icon(Icons.Default.FilterCenterFocus, contentDescription = "Ajustar a pantalla") }
        }
    }

    // ---- Confirmación reset ----
    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text("Reiniciar medición") },
            text = { Text("Esto borrará todos los puntos actuales. ¿Continuar?") },
            confirmButton = {
                TextButton(onClick = {
                    showResetConfirm = false
                    onResetAll()
                }) { Text("Sí, borrar") }
            },
            dismissButton = { TextButton(onClick = { showResetConfirm = false }) { Text("Cancelar") } }
        )
    }

    // ---- Diálogo Detalles (formato solicitado) ----
    if (showDetails && selectedPoint != null) {
        val p = selectedPoint!!
        AlertDialog(
            onDismissRequest = { showDetails = false },
            title = { Text("Detalle del punto #${p.userId}") },
            text = {
                Column {
                    Text("Tomado: ${formatTs(p.timestamp)}")
                    Text("Red: ${p.ssid} - Band: ${p.band ?: "-"}", fontWeight = FontWeight.Bold)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("RSSI: ${p.rssiAvg} dBm", color = getSignalColor(p.rssiAvg))
                        Text("SNR: ${p.snr} dB", color = getSnrColor(p.snr))
                    }
                    Text("Muestras: ${p.sampleCount}  (min ${p.rssiMin}, max ${p.rssiMax})")
                    Text("IP: ${p.deviceIp ?: "-"}")
                    Text("GW: ${p.apIp ?: "-"}")
                    Text("AP-MAC: ${p.apMac ?: "-"}")
                    Spacer(Modifier.height(8.dp))
                    Text("Posición: (%.1f, %.1f)".format(p.position.x, p.position.y))
                }
            },
            confirmButton = { TextButton(onClick = { showDetails = false }) { Text("Cerrar") } }
        )
    }

    // ---- Diálogo para ingresar ID del punto (mide antes de crear) ----
    if (showIdDialog) {
        AlertDialog(
            onDismissRequest = { if (!measuring) showIdDialog = false },
            title = { Text("Nuevo Punto") },
            text = {
                Column {
                    Text("Ingrese el ID numérico del punto")
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = idInput,
                        onValueChange = { idInput = it.filter { ch -> ch.isDigit() }.take(9) },
                        label = { Text("ID (número)") },
                        isError = idExists,
                        supportingText = {
                            if (idExists) Text("El ID ya existe. Ingrese otro.", color = MaterialTheme.colorScheme.error)
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !measuring
                    )
                    if (measuring) {
                        Spacer(Modifier.height(12.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("Midiendo RSSI...")
                        }
                    }
                }
            },
            confirmButton = {
                val scope = rememberCoroutineScope()
                TextButton(
                    enabled = idValid && pendingWorldTap != null && !measuring,
                    onClick = {
                        val worldTap = pendingWorldTap ?: return@TextButton
                        val userId = idInput.toIntOrNull() ?: return@TextButton

                        measuring = true
                        scope.launch {
                            val (avg, minmax, n) = sampleRssi(wifiManager, samplesState, intervalState)
                            val (minRssi, maxRssi) = minmax
                            val ts = System.currentTimeMillis()
                            val snrAvg = avg - noiseState

                            val newPoint = MeasurementPoint(
                                uid = ts,
                                userId = userId,
                                position = worldTap,
                                rssi = rssiState,           // instantáneo
                                snr = snrAvg,               // con promedio
                                ssid = ssidState,
                                deviceIp = devIpState,
                                apIp = gwIpState,
                                apMac = apMacState,
                                band = bandState,
                                timestamp = ts,
                                rssiAvg = avg,
                                rssiMin = minRssi,
                                rssiMax = maxRssi,
                                sampleCount = n
                            )
                            pushHistory(pointsState)
                            onPointsChange(pointsState + newPoint)

                            measuring = false
                            showIdDialog = false
                            pendingWorldTap = null
                            idInput = ""
                        }
                    }
                ) { Text(if (measuring) "Midiendo..." else "Añadir") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        if (!measuring) {
                            showIdDialog = false
                            pendingWorldTap = null
                            idInput = ""
                        }
                    }
                ) { Text("Cancelar") }
            }
        )
    }
}

// ---------------- Ajustes (ahora con scroll) ----------------
@Composable
fun SettingsScreen(
    measurementPoints: List<MeasurementPoint>,
    onPointsChange: (List<MeasurementPoint>) -> Unit,
    onLaunchImagePicker: () -> Unit,
    onImageUriChange: (Uri?) -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    var noiseFloorInput by remember { mutableStateOf(prefs.getInt(KEY_NOISE_FLOOR, DEFAULT_NOISE_FLOOR).toString()) }
    var refreshTimeInput by remember { mutableStateOf(prefs.getLong(KEY_REFRESH_TIME, DEFAULT_REFRESH_TIME).toString()) }
    var pointSizeInput by remember { mutableStateOf(prefs.getFloat(KEY_POINT_SIZE, DEFAULT_POINT_SIZE).toString()) }
    // NUEVO: muestreo
    var rssiSamplesInput by remember { mutableStateOf(prefs.getInt(KEY_RSSI_SAMPLES, DEFAULT_RSSI_SAMPLES).toString()) }
    var rssiIntervalInput by remember { mutableStateOf(prefs.getLong(KEY_RSSI_INTERVAL, DEFAULT_RSSI_INTERVAL).toString()) }

    val saveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        uri?.let {
            try {
                context.contentResolver.openOutputStream(it)?.use { stream ->
                    // Primera línea: MAP_URI (desde prefs)
                    val saved = prefs.getString(KEY_SAVED_STATE, null)
                    val mapLine = saved?.lineSequence()?.firstOrNull()
                    val header = if (mapLine != null && mapLine.startsWith("MAP_URI,")) mapLine else "MAP_URI,EMPTY"
                    stream.write((header + "\n").toByteArray())
                    // Puntos (con columnas nuevas)
                    measurementPoints.forEach { p ->
                        val line = "${p.userId},${p.position.x},${p.position.y},${p.rssi},${p.snr},${p.ssid}," +
                                   "${p.deviceIp ?: ""},${p.apIp ?: ""},${p.apMac ?: ""}," +
                                   "${p.timestamp},${p.rssiAvg},${p.rssiMin},${p.rssiMax},${p.sampleCount}\n"
                        stream.write(line.toByteArray())
                    }
                }
            } catch (_: Exception) {}
        }
    }

    val loadLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let {
            try {
                context.contentResolver.openInputStream(it)?.use { stream ->
                    val reader = BufferedReader(InputStreamReader(stream))
                    val lines = reader.readLines().filter { line -> line.isNotBlank() }
                    var loadedUri: Uri? = null
                    val points = mutableListOf<MeasurementPoint>()
                    lines.forEachIndexed { idx, line ->
                        if (idx == 0 && line.startsWith("MAP_URI,")) {
                            val s = line.removePrefix("MAP_URI,")
                            loadedUri = if (s == "EMPTY") null else Uri.parse(s)
                        } else {
                            val parts = line.split(',')
                            // userId,x,y,rssi,snr,ssid,deviceIp,apIp,apMac,timestamp,rssiAvg,rssiMin,rssiMax,sampleCount
                            if (parts.size >= 6) {
                                val hasNew = parts.size >= 15
                                points.add(
                                    MeasurementPoint(
                                        uid = System.currentTimeMillis(),
                                        userId = parts.getOrNull(0)?.toIntOrNull() ?: 0,
                                        position = Offset(parts.getOrNull(1)?.toFloatOrNull() ?: 0f, parts.getOrNull(2)?.toFloatOrNull() ?: 0f),
                                        rssi = parts.getOrNull(3)?.toIntOrNull() ?: 0,
                                        snr = parts.getOrNull(4)?.toIntOrNull() ?: 0,
                                        ssid = parts.getOrNull(5) ?: "",
                                        deviceIp = parts.getOrNull(6),
                                        apIp = parts.getOrNull(7),
                                        apMac = parts.getOrNull(8),
                                        band = null,
                                        timestamp = if (hasNew) parts.getOrNull(9)?.toLongOrNull() ?: System.currentTimeMillis() else System.currentTimeMillis(),
                                        rssiAvg = if (hasNew) parts.getOrNull(10)?.toIntOrNull() ?: (parts.getOrNull(3)?.toIntOrNull() ?: 0) else (parts.getOrNull(3)?.toIntOrNull() ?: 0),
                                        rssiMin = if (hasNew) parts.getOrNull(11)?.toIntOrNull() ?: (parts.getOrNull(3)?.toIntOrNull() ?: 0) else (parts.getOrNull(3)?.toIntOrNull() ?: 0),
                                        rssiMax = if (hasNew) parts.getOrNull(12)?.toIntOrNull() ?: (parts.getOrNull(3)?.toIntOrNull() ?: 0) else (parts.getOrNull(3)?.toIntOrNull() ?: 0),
                                        sampleCount = if (hasNew) parts.getOrNull(13)?.toIntOrNull() ?: 1 else 1
                                    )
                                )
                            }
                        }
                    }
                    onImageUriChange(loadedUri)
                    onPointsChange(points)
                }
            } catch (_: Exception) {}
        }
    }

    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Ajustes", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(bottom = 24.dp))

        OutlinedTextField(
            value = noiseFloorInput,
            onValueChange = { noiseFloorInput = it },
            label = { Text("Piso de Ruido (dBm)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Text("Valor por defecto: $DEFAULT_NOISE_FLOOR dBm.", style = MaterialTheme.typography.bodySmall)

        Spacer(Modifier.height(16.dp))

        OutlinedTextField(
            value = refreshTimeInput,
            onValueChange = { refreshTimeInput = it },
            label = { Text("Tiempo de Refresco (ms)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Text("Valor por defecto: $DEFAULT_REFRESH_TIME ms.", style = MaterialTheme.typography.bodySmall)

        Spacer(Modifier.height(16.dp))

        OutlinedTextField(
            value = pointSizeInput,
            onValueChange = { pointSizeInput = it },
            label = { Text("Tamaño del Punto (radio px)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Text("Valor por defecto: ${DEFAULT_POINT_SIZE}f.", style = MaterialTheme.typography.bodySmall)

        Spacer(Modifier.height(16.dp))

        // --- NUEVO: parámetros de muestreo de RSSI ---
        OutlinedTextField(
            value = rssiSamplesInput,
            onValueChange = { rssiSamplesInput = it.filter { ch -> ch.isDigit() }.take(3) },
            label = { Text("Cantidad de muestras RSSI") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Text("Por defecto: $DEFAULT_RSSI_SAMPLES.", style = MaterialTheme.typography.bodySmall)

        Spacer(Modifier.height(8.dp))

        OutlinedTextField(
            value = rssiIntervalInput,
            onValueChange = { rssiIntervalInput = it.filter { ch -> ch.isDigit() }.take(4) },
            label = { Text("Intervalo entre muestras (ms)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Text("Por defecto: ${DEFAULT_RSSI_INTERVAL} ms.", style = MaterialTheme.typography.bodySmall)

        Spacer(Modifier.height(24.dp))

        Button(onClick = {
            val noiseValue = noiseFloorInput.toIntOrNull() ?: DEFAULT_NOISE_FLOOR
            val refreshValue = refreshTimeInput.toLongOrNull() ?: DEFAULT_REFRESH_TIME
            val pointSizeValue = pointSizeInput.toFloatOrNull() ?: DEFAULT_POINT_SIZE
            val samplesValue = rssiSamplesInput.toIntOrNull()?.coerceIn(1, 500) ?: DEFAULT_RSSI_SAMPLES
            val intervalValue = rssiIntervalInput.toLongOrNull()?.coerceIn(20L, 5000L) ?: DEFAULT_RSSI_INTERVAL
            prefs.edit()
                .putInt(KEY_NOISE_FLOOR, noiseValue)
                .putLong(KEY_REFRESH_TIME, refreshValue)
                .putFloat(KEY_POINT_SIZE, pointSizeValue)
                .putInt(KEY_RSSI_SAMPLES, samplesValue)
                .putLong(KEY_RSSI_INTERVAL, intervalValue)
                .apply()
        }) { Text("Guardar Ajustes") }

        Spacer(Modifier.height(16.dp))
        Divider()
        Spacer(Modifier.height(16.dp))

        Button(onClick = onLaunchImagePicker) { Text("Cargar/Cambiar Plano") }
        Spacer(Modifier.height(8.dp))
        Button(onClick = { saveLauncher.launch("wifi_map_state.txt") }) { Text("Guardar Medidas + Mapa") }
        Spacer(Modifier.height(8.dp))
        Button(onClick = { loadLauncher.launch("text/plain") }) { Text("Cargar Medidas + Mapa") }

        Spacer(Modifier.height(8.dp))
    }
}

// ---------------- UI helpers ----------------
@Composable
fun ScanResultCard(result: ScanResult) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        colors = CardDefaults.cardColors(containerColor = getSignalColor(result.level).copy(alpha = 0.1f))
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = if (result.SSID.isNullOrEmpty()) "(Red Oculta)" else result.SSID,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
                color = getSignalColor(result.level)
            )
            Spacer(modifier = Modifier.height(8.dp))
            InfoRow("Potencia:", "${result.level} dBm")
            InfoRow("BSSID:", result.BSSID)
            InfoRow("Frecuencia:", "${result.frequency} MHz (Canal: ${getChannelFromFrequency(result.frequency)})")
            InfoRow("Seguridad:", result.capabilities)
        }
    }
}

@Composable
fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
    ) {
        Text(text = label, fontWeight = FontWeight.Bold, modifier = Modifier.width(120.dp))
        Text(text = value)
    }
}

fun getSignalColor(level: Int): Color = when {
    level >= -55 -> Color(0xFF00B050) // Verde
    level >= -70 -> Color(0xFFE9A200) // Amarillo
    level >= -80 -> Color(0xFFE67E22) // Naranja
    else -> Color(0xFFC00000)       // Rojo
}

fun getSnrColor(snr: Int): Color = when {
    snr >= 25 -> Color(0xFF00B050)
    snr >= 20 -> Color(0xFFE9A200)
    snr >= 15 -> Color(0xFFE67E22)
    else -> Color(0xFFC00000)
}

fun getChannelFromFrequency(frequency: Int): Int {
    return when (frequency) {
        in 2412..2484 -> (frequency - 2412) / 5 + 1
        in 5170..5825 -> (frequency - 5170) / 5 + 34
        else -> -1
    }
}

// Distancia entre Offsets
fun Offset.getDistance(other: Offset): Float {
    val dx = this.x - other.x
    val dy = this.y - other.y
    return sqrt(dx * dx + dy * dy)
}

// --- Utilidades de red/banda/tiempo ---
fun ipIntToString(ip: Int): String? {
    if (ip == 0) return null
    val b1 = ip and 0xFF
    val b2 = (ip shr 8) and 0xFF
    val b3 = (ip shr 16) and 0xFF
    val b4 = (ip shr 24) and 0xFF
    return "${b1}.${b2}.${b3}.${b4}"
}

fun frequencyToBand(freqMHz: Int): String? {
    if (freqMHz <= 0) return null
    return if (freqMHz < 3000) "2.4GHz" else "5GHz"
}

fun formatTs(ts: Long): String {
    val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    return sdf.format(Date(ts))
}

// --- Muestreo de RSSI ---
suspend fun sampleRssi(
    wifiManager: WifiManager,
    samples: Int = DEFAULT_RSSI_SAMPLES,
    intervalMs: Long = DEFAULT_RSSI_INTERVAL
): Triple<Int, Pair<Int, Int>, Int> {
    val values = mutableListOf<Int>()
    val n = samples.coerceIn(1, 500)
    val wait = intervalMs.coerceIn(20L, 5000L)
    repeat(n) {
        val rssi = try { wifiManager.connectionInfo.rssi } catch (_: SecurityException) { null }
        if (rssi != null && rssi != 0 && rssi != -127) {
            values += rssi
        }
        delay(wait)
    }
    if (values.isEmpty()) return Triple(0, 0 to 0, 0)
    val avg = values.sum() / values.size
    val min = values.min()
    val max = values.max()
    return Triple(avg, min to max, values.size)
}
