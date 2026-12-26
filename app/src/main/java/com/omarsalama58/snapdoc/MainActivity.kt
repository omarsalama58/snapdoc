package com.omarsalama58.snapdoc

import android.app.Activity
import android.graphics.Bitmap
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.omarsalama58.snapdoc.data.CropAction
import com.omarsalama58.snapdoc.data.DocStore
import com.omarsalama58.snapdoc.data.Prefs
import com.omarsalama58.snapdoc.data.ScanMode
import com.omarsalama58.snapdoc.imaging.EditParams
import com.omarsalama58.snapdoc.imaging.Filter
import com.omarsalama58.snapdoc.imaging.ImageOps
import com.omarsalama58.snapdoc.imaging.Imaging
import com.omarsalama58.snapdoc.imaging.PdfImport
import com.omarsalama58.snapdoc.ocr.Ocr
import com.omarsalama58.snapdoc.scan.MlKitScanner
import com.omarsalama58.snapdoc.ui.BusyOverlay
import com.omarsalama58.snapdoc.ui.TextResultDialog
import com.omarsalama58.snapdoc.ui.camera.CameraScreen
import com.omarsalama58.snapdoc.ui.camera.IdComposeScreen
import com.omarsalama58.snapdoc.ui.crop.CropScreen
import com.omarsalama58.snapdoc.ui.defaultDocName
import com.omarsalama58.snapdoc.ui.docs.DocViewScreen
import com.omarsalama58.snapdoc.ui.docs.DocumentsScreen
import com.omarsalama58.snapdoc.ui.editor.EditorScreen
import com.omarsalama58.snapdoc.ui.home.HomeScreen
import com.omarsalama58.snapdoc.ui.settings.SettingsScreen
import com.omarsalama58.snapdoc.ui.theme.NavyDeep
import com.omarsalama58.snapdoc.ui.theme.SnapDocTheme
import com.omarsalama58.snapdoc.ui.toast
import com.omarsalama58.snapdoc.ui.tools.SignatureScreen
import com.omarsalama58.snapdoc.ui.tools.ToolsScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

sealed interface Screen {
    data object Home : Screen
    data class Camera(val docId: String?, val mode: ScanMode, val batch: Boolean) : Screen
    data class Crop(val path: String, val docId: String?, val replaceIndex: Int?, val action: CropAction) : Screen
    data class IdCompose(val front: String, val back: String?) : Screen
    data class Editor(val docId: String, val index: Int, val rev: Int = 0) : Screen
    data object Documents : Screen
    data class DocView(val docId: String, val startSelect: Boolean = false) : Screen
    data object Tools : Screen
    data object Signature : Screen
    data object Settings : Screen
}

class MainActivity : ComponentActivity() {
    private val shared = mutableStateOf<List<Uri>>(emptyList())

    private fun readShared(i: Intent?) {
        if (i == null) return
        val list = ArrayList<Uri>()
        when (i.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                (i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) ?: i.data)?.let { list.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { list.addAll(it) }
            }
            Intent.ACTION_VIEW -> i.data?.let { list.add(it) }
        }
        if (list.isNotEmpty()) shared.value = list
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) readShared(intent)
        setContent {
            SnapDocTheme {
                AppRoot(shared.value) { shared.value = emptyList() }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readShared(intent)
    }
}

private fun cropActionFor(mode: ScanMode): CropAction = when (mode) {
    ScanMode.BOOK -> CropAction.BOOK
    ScanMode.BOARD -> CropAction.BOARD
    ScanMode.TEXT -> CropAction.OCR
    else -> CropAction.ADD
}

@Composable
private fun AppRoot(sharedUris: List<Uri>, onSharedHandled: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { DocStore(ctx) }
    val prefs = remember { Prefs(ctx) }
    val stack = remember { mutableStateListOf<Screen>(Screen.Home) }
    var storeRev by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf<String?>(null) }
    var importTarget by remember { mutableStateOf<String?>(null) }
    var smartScanTarget by remember { mutableStateOf<String?>(null) }
    var ocrText by remember { mutableStateOf<String?>(null) }

    fun push(s: Screen) { stack.add(s) }
    fun pop() { if (stack.size > 1) stack.removeAt(stack.lastIndex) }
    fun goDoc(id: String) {
        storeRev++
        stack.clear()
        stack.add(Screen.Home)
        stack.add(Screen.DocView(id))
    }

    BackHandler(enabled = stack.size > 1) { pop() }

    fun defaultFilter(): Filter = Filter.values()[prefs.defaultFilter.coerceIn(0, Filter.values().size - 1)]

    // ML Kit Document Scanner result: pages are already cropped, straightened & cleaned (don't re-warp)
    val mlKitLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { res ->
        val target = smartScanTarget
        smartScanTarget = null
        if (res.resultCode == Activity.RESULT_OK) {
            val uris = MlKitScanner.extractImageUris(res.data)
            if (uris.isNotEmpty()) {
                busy = if (uris.size == 1) "Saving page..." else "Saving ${uris.size} pages..."
                scope.launch {
                    val id = withContext(Dispatchers.IO) {
                        val doc = target?.let { store.load(it) } ?: store.create(defaultDocName())
                        for (u in uris) {
                            val f = Imaging.copyUriToCache(ctx, u) ?: continue
                            val bmp = Imaging.decodeFile(f.absolutePath)
                            if (bmp != null) store.addPage(doc, bmp)
                            f.delete()
                        }
                        doc.id
                    }
                    busy = null
                    goDoc(id)
                }
            }
        }
    }

    fun launchSmartScan(targetDocId: String?, batch: Boolean, fallbackOnError: Boolean = true) {
        val act = ctx as? Activity
        if (act == null) {
            if (fallbackOnError) push(Screen.Camera(targetDocId, ScanMode.DOC, batch))
            return
        }
        smartScanTarget = targetDocId
        MlKitScanner.start(
            activity = act,
            pageLimit = 50,
            allowGalleryImport = true,
            onIntentSender = { sender ->
                try {
                    mlKitLauncher.launch(IntentSenderRequest.Builder(sender).build())
                } catch (e: Throwable) {
                    smartScanTarget = null
                    if (fallbackOnError) {
                        toast(ctx, "Using built-in scanner")
                        push(Screen.Camera(targetDocId, ScanMode.DOC, batch))
                    } else {
                        toast(ctx, "Smart scanner unavailable")
                    }
                }
            },
            onUnavailable = { msg ->
                smartScanTarget = null
                toast(ctx, msg)
                if (fallbackOnError) push(Screen.Camera(targetDocId, ScanMode.DOC, batch))
            }
        )
    }

    fun openDocScan(targetDocId: String?, batch: Boolean) {
        if (prefs.useMlKitScanner && MlKitScanner.isPlayServicesAvailable(ctx)) {
            launchSmartScan(targetDocId, batch, fallbackOnError = true)
        } else {
            push(Screen.Camera(targetDocId, ScanMode.DOC, batch))
        }
    }

    // gallery import: one image -> manual crop, several -> automatic crop into one document
    fun handleImages(uris: List<Uri>, target: String?) {
        if (uris.isEmpty()) return
        if (uris.size == 1) {
            busy = "Opening image..."
            scope.launch {
                val f = withContext(Dispatchers.IO) { Imaging.copyUriToCache(ctx, uris[0]) }
                busy = null
                if (f == null) toast(ctx, "Couldn't open the image")
                else push(Screen.Crop(f.absolutePath, target, null, CropAction.ADD))
            }
        } else {
            busy = "Importing ${uris.size} images..."
            scope.launch {
                val id = withContext(Dispatchers.IO) {
                    val doc = target?.let { store.load(it) } ?: store.create(defaultDocName())
                    for (u in uris) {
                        val f = Imaging.copyUriToCache(ctx, u) ?: continue
                        val bmp = Imaging.decodeFile(f.absolutePath) ?: continue
                        val cropped = Imaging.warp(bmp, Imaging.detectCorners(bmp))
                        val out = Imaging.applyParams(cropped, EditParams(filter = defaultFilter()))
                        store.addPage(doc, out)
                        f.delete()
                    }
                    doc.id
                }
                busy = null
                goDoc(id)
            }
        }
    }
    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(30)
    ) { uris: List<Uri> -> handleImages(uris, importTarget) }
    fun pickImages(target: String?) {
        importTarget = target
        galleryLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    // importing an existing PDF: every page becomes an editable page
    fun handlePdf(uri: Uri) {
        busy = "Importing PDF..."
        scope.launch {
            val id = withContext(Dispatchers.IO) {
                val pages = PdfImport.pages(ctx, uri)
                if (pages.isEmpty()) null else {
                    val doc = store.create(defaultDocName())
                    pages.forEach { store.addPage(doc, it) }
                    doc.id
                }
            }
            busy = null
            if (id == null) toast(ctx, "Couldn't read this PDF") else goDoc(id)
        }
    }
    val pdfLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) handlePdf(uri)
    }

    // files shared to SnapDoc from the gallery, files app, other apps
    androidx.compose.runtime.LaunchedEffect(sharedUris) {
        if (sharedUris.isEmpty()) return@LaunchedEffect
        val uris = sharedUris
        onSharedHandled()
        val isPdf = uris.size == 1 && (ctx.contentResolver.getType(uris[0]) == "application/pdf" ||
            uris[0].toString().lowercase().endsWith(".pdf"))
        if (isPdf) handlePdf(uris[0]) else handleImages(uris, null)
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(NavyDeep)
            .systemBarsPadding()
    ) {
        val current = stack.last()
        key(current) {
            when (val s = current) {
                Screen.Home -> HomeScreen(
                    onScanDocument = { openDocScan(null, false) },
                    onImportFromGallery = { pickImages(null) },
                    onMyDocuments = { push(Screen.Documents) },
                    onTools = { push(Screen.Tools) },
                    onRecent = { push(Screen.Documents) },
                    onBatchScan = { openDocScan(null, true) },
                    onSettings = { push(Screen.Settings) }
                )

                is Screen.Camera -> CameraScreen(
                    store = store,
                    prefs = prefs,
                    initialDocId = s.docId,
                    initialMode = s.mode,
                    initialBatch = s.batch,
                    onBack = { pop() },
                    onCaptured = { path, docId, mode ->
                        push(Screen.Crop(path, docId, null, cropActionFor(mode)))
                    },
                    onIdCaptured = { front, back -> push(Screen.IdCompose(front, back)) },
                    onDone = { id -> goDoc(id) },
                    onOpenSmartScan = { docId, batch ->
                        launchSmartScan(docId, batch, fallbackOnError = false)
                    }
                )

                is Screen.IdCompose -> IdComposeScreen(
                    frontPath = s.front,
                    backPath = s.back,
                    onCancel = { pop() },
                    onDone = { page ->
                        scope.launch {
                            val id = withContext(Dispatchers.IO) {
                                val d = store.create("ID " + defaultDocName())
                                store.addPage(d, page)
                                d.id
                            }
                            goDoc(id)
                        }
                    }
                )

                is Screen.Crop -> CropScreen(
                    path = s.path,
                    onCancel = { pop() },
                    onConfirm = { bmp: Bitmap ->
                        scope.launch {
                            val replace = s.replaceIndex
                            if (replace == null && s.action == CropAction.OCR) {
                                busy = "Reading text..."
                                val text = withContext(Dispatchers.IO) {
                                    val f = File(ctx.cacheDir, "ocr_${System.nanoTime()}.jpg")
                                    FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                                    try { Ocr.recognize(ctx, listOf(f)) } catch (e: Throwable) { "" }.also { f.delete() }
                                }
                                busy = null
                                ocrText = text
                                pop()
                                return@launch
                            }
                            val result = withContext(Dispatchers.IO) {
                                if (replace != null && s.docId != null) {
                                    val d = store.load(s.docId)
                                    if (d != null) {
                                        store.replacePage(d, replace, bmp, alsoOrig = true)
                                        Pair(d.id, replace)
                                    } else null
                                } else if (s.action == CropAction.BOOK) {
                                    val d = s.docId?.let { store.load(it) } ?: store.create(defaultDocName())
                                    ImageOps.splitBook(bmp).forEach { half ->
                                        store.addPage(d, Imaging.applyParams(half, EditParams(filter = defaultFilter())))
                                    }
                                    Pair(d.id, -1)
                                } else {
                                    val d = s.docId?.let { store.load(it) } ?: store.create(defaultDocName())
                                    val filter = if (s.action == CropAction.BOARD) Filter.MAGIC else defaultFilter()
                                    store.addPage(d, Imaging.applyParams(bmp, EditParams(filter = filter)))
                                    Pair(d.id, d.pages.lastIndex)
                                }
                            }
                            if (result == null) {
                                pop()
                            } else {
                                storeRev++
                                pop() // remove the crop screen
                                if (result.second < 0) {
                                    goDoc(result.first)
                                } else if (replace != null) {
                                    val top = stack.lastOrNull()
                                    if (top is Screen.Editor) stack[stack.lastIndex] = top.copy(rev = top.rev + 1)
                                    else push(Screen.Editor(result.first, result.second))
                                } else {
                                    push(Screen.Editor(result.first, result.second))
                                }
                            }
                        }
                    }
                )

                is Screen.Editor -> EditorScreen(
                    store = store,
                    prefs = prefs,
                    docId = s.docId,
                    index = s.index,
                    onBack = {
                        val below = stack.getOrNull(stack.lastIndex - 1)
                        if (below is Screen.DocView) pop() else goDoc(s.docId)
                    },
                    onSaved = {
                        val below = stack.getOrNull(stack.lastIndex - 1)
                        if (below is Screen.DocView) { storeRev++; pop() } else goDoc(s.docId)
                    },
                    onCrop = { path -> push(Screen.Crop(path, s.docId, s.index, CropAction.ADD)) },
                    onNewSignature = { push(Screen.Signature) }
                )

                Screen.Documents -> DocumentsScreen(
                    store = store,
                    storeRev = storeRev,
                    onBack = { pop() },
                    onOpen = { id -> push(Screen.DocView(id)) }
                )

                is Screen.DocView -> DocViewScreen(
                    store = store,
                    prefs = prefs,
                    docId = s.docId,
                    storeRev = storeRev,
                    startSelect = s.startSelect,
                    onBack = { pop() },
                    onEditPage = { i -> push(Screen.Editor(s.docId, i)) },
                    onAddCamera = { openDocScan(s.docId, false) },
                    onAddGallery = { pickImages(s.docId) },
                    onChanged = { storeRev++ },
                    onDeleted = { storeRev++; pop() },
                    onOpenDoc = { id -> push(Screen.DocView(id)) }
                )

                Screen.Tools -> ToolsScreen(
                    store = store,
                    prefs = prefs,
                    onBack = { pop() },
                    onScanMode = { m -> push(Screen.Camera(null, m, false)) },
                    onImportImages = { pickImages(null) },
                    onImportPdf = { pdfLauncher.launch(arrayOf("application/pdf")) },
                    onSignature = { push(Screen.Signature) },
                    onOpenDoc = { id -> push(Screen.DocView(id)) },
                    onOpenDocSelect = { id -> push(Screen.DocView(id, startSelect = true)) },
                    onMerged = { id -> goDoc(id) }
                )

                Screen.Signature -> SignatureScreen(onBack = { pop() }, onSaved = { pop() })

                Screen.Settings -> SettingsScreen(prefs = prefs, onBack = { pop() })
            }
        }
        ocrText?.let { TextResultDialog(it) { ocrText = null } }
        busy?.let { BusyOverlay(it) }
    }
}
