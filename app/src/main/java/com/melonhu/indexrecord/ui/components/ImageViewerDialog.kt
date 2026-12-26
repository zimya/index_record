package com.melonhu.indexrecord.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.BrokenImage
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import coil.annotation.ExperimentalCoilApi
import coil.compose.SubcomposeAsyncImage
import coil.imageLoader
import com.melonhu.indexrecord.network.PlatformImageInterceptor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ImageViewerDialog(
    urls: List<String>,
    initialIndex: Int,
    onDismiss: () -> Unit
) {
    if (urls.isEmpty()) return

    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val pagerState = rememberPagerState(
        initialPage = initialIndex.coerceIn(0, urls.lastIndex),
        pageCount = { urls.size }
    )

    val overlayAlpha = remember { Animatable(0f) }
    var isDismissing by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }
    var isSaving by remember { mutableStateOf(false) }
    var actionSheetUrl by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        overlayAlpha.animateTo(1f, animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing))
    }

    val triggerDismiss: () -> Unit = {
        if (!isDismissing) {
            isDismissing = true
            scope.launch {
                overlayAlpha.animateTo(0f, animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing))
                onDismiss()
            }
        }
    }

    val triggerSave: (String) -> Unit = { targetUrl ->
        if (!isSaving) {
            isSaving = true
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    saveImageToGallery(context, targetUrl)
                }
                isSaving = false
                result.onSuccess {
                    snackbarHostState.showSnackbar("已保存到相册")
                }.onFailure { err ->
                    snackbarHostState.showSnackbar("保存失败: ${err.message ?: err.javaClass.simpleName}")
                }
            }
        }
    }

    Dialog(
        onDismissRequest = triggerDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val view = LocalView.current
        val window = (view.parent as? DialogWindowProvider)?.window
        SideEffect {
            window?.let { w ->
                w.setDimAmount(0f)
                WindowCompat.setDecorFitsSystemWindows(w, false)
                WindowInsetsControllerCompat(w, view).apply {
                    isAppearanceLightStatusBars = false
                    isAppearanceLightNavigationBars = false
                }
            }
        }

        BackHandler(enabled = !isDismissing) {
            if (actionSheetUrl != null) {
                actionSheetUrl = null
            } else {
                triggerDismiss()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = overlayAlpha.value }
                .background(Color(0xFF0A0C10))
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize()
            ) { page ->
                val imageUrl = urls[page]
                val scaleAnim = remember(page) { Animatable(1f) }
                val offsetXAnim = remember(page) { Animatable(0f) }
                val offsetYAnim = remember(page) { Animatable(0f) }

                val transformState = rememberTransformableState { zoomChange, panChange, _ ->
                    val nextScale = (scaleAnim.value * zoomChange).coerceIn(1f, 5f)
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        scaleAnim.snapTo(nextScale)
                        if (nextScale == 1f) {
                            offsetXAnim.snapTo(0f)
                            offsetYAnim.snapTo(0f)
                        } else {
                            offsetXAnim.snapTo(offsetXAnim.value + panChange.x)
                            offsetYAnim.snapTo(offsetYAnim.value + panChange.y)
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(page) {
                            detectTapGestures(
                                onTap = { showControls = !showControls },
                                onDoubleTap = { tapOffset ->
                                    scope.launch {
                                        val animSpec = tween<Float>(durationMillis = 260, easing = FastOutSlowInEasing)
                                        if (scaleAnim.value > 1.2f) {
                                            launch { scaleAnim.animateTo(1f, animSpec) }
                                            launch { offsetXAnim.animateTo(0f, animSpec) }
                                            launch { offsetYAnim.animateTo(0f, animSpec) }
                                        } else {
                                            val targetScale = 2.5f
                                            val targetX = (size.width / 2f - tapOffset.x) * (targetScale - 1f) * 0.6f
                                            val targetY = (size.height / 2f - tapOffset.y) * (targetScale - 1f) * 0.6f
                                            launch { scaleAnim.animateTo(targetScale, animSpec) }
                                            launch { offsetXAnim.animateTo(targetX, animSpec) }
                                            launch { offsetYAnim.animateTo(targetY, animSpec) }
                                        }
                                    }
                                },
                                onLongPress = {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    actionSheetUrl = imageUrl
                                }
                            )
                        }
                        .transformable(
                            state = transformState,
                            // 原始比例下将单指拖动交给外层 Pager，避免缩放手势抢占翻页。
                            canPan = { scaleAnim.value > 1f }
                        )
                        .graphicsLayer(
                            scaleX = scaleAnim.value,
                            scaleY = scaleAnim.value,
                            translationX = offsetXAnim.value,
                            translationY = offsetYAnim.value
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    SubcomposeAsyncImage(
                        model = imageUrl,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                        loading = {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(
                                    color = Color.White.copy(alpha = 0.85f),
                                    trackColor = Color.White.copy(alpha = 0.2f)
                                )
                            }
                        },
                        error = {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.BrokenImage,
                                        contentDescription = null,
                                        tint = Color.White.copy(alpha = 0.6f),
                                        modifier = Modifier.size(40.dp)
                                    )
                                    Text(
                                        text = "图片加载失败",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color.White.copy(alpha = 0.6f)
                                    )
                                }
                            }
                        }
                    )
                }
            }

            // Top MD3 gradient scrim + controls
            AnimatedVisibility(
                visible = showControls,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(180)),
                modifier = Modifier.align(Alignment.TopCenter)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Black.copy(alpha = 0.56f), Color.Transparent)
                            )
                        )
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilledTonalIconButton(
                            onClick = triggerDismiss,
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = Color.White.copy(alpha = 0.14f),
                                contentColor = Color.White
                            ),
                            modifier = Modifier.size(40.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = "关闭",
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        Spacer(modifier = Modifier.weight(1f))

                        if (urls.size > 1) {
                            Surface(
                                shape = CircleShape,
                                color = Color.White.copy(alpha = 0.14f)
                            ) {
                                Text(
                                    text = "${pagerState.currentPage + 1} / ${urls.size}",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Medium,
                                    color = Color.White,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                                )
                            }
                            Spacer(modifier = Modifier.weight(1f))
                        }

                        FilledTonalIconButton(
                            onClick = { triggerSave(urls[pagerState.currentPage]) },
                            enabled = !isSaving,
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = Color.White.copy(alpha = 0.14f),
                                contentColor = Color.White
                            ),
                            modifier = Modifier.size(40.dp)
                        ) {
                            if (isSaving) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = Color.White
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Outlined.Download,
                                    contentDescription = "保存到相册",
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Bottom page indicator dots (when multiple images)
            AnimatedVisibility(
                visible = showControls && urls.size in 2..9,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(180)),
                modifier = Modifier.align(Alignment.BottomCenter)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.45f))
                            )
                        )
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 18.dp),
                ) {
                    Spacer(modifier = Modifier.weight(1f))
                    repeat(urls.size) { idx ->
                        val selected = idx == pagerState.currentPage
                        Box(
                            modifier = Modifier
                                .size(width = if (selected) 16.dp else 6.dp, height = 6.dp)
                                .clip(CircleShape)
                                .background(
                                    if (selected) Color.White else Color.White.copy(alpha = 0.35f)
                                )
                        )
                    }
                    Spacer(modifier = Modifier.weight(1f))
                }
            }

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 56.dp, start = 16.dp, end = 16.dp)
            )

            actionSheetUrl?.let { targetUrl ->
                val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                ModalBottomSheet(
                    onDismissRequest = { actionSheetUrl = null },
                    sheetState = sheetState,
                    shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(bottom = 12.dp)
                    ) {
                        ListItem(
                            headlineContent = { Text("保存到相册") },
                            leadingContent = {
                                Icon(Icons.Outlined.Download, contentDescription = null)
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    actionSheetUrl = null
                                    triggerSave(targetUrl)
                                }
                        )
                        ListItem(
                            headlineContent = { Text("复制图片链接") },
                            leadingContent = {
                                Icon(Icons.Outlined.ContentCopy, contentDescription = null)
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    actionSheetUrl = null
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("图片链接", targetUrl))
                                    scope.launch {
                                        snackbarHostState.showSnackbar("已复制图片链接")
                                    }
                                }
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                }
            }
        }
    }
}

private val imageDownloadClient by lazy {
    OkHttpClient.Builder()
        .addInterceptor(PlatformImageInterceptor)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
}

@OptIn(ExperimentalCoilApi::class)
private fun saveImageToGallery(context: Context, url: String): Result<Unit> = runCatching {
    val snapshot = runCatching { context.imageLoader.diskCache?.openSnapshot(url) }.getOrNull()
    if (snapshot != null) {
        snapshot.use { it.data.toFile().inputStream().buffered().use { input -> writeImage(context, input, null) } }
    } else {
        val req = Request.Builder().url(url).build()
        imageDownloadClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("图片数据为空")
            body.byteStream().buffered().use { writeImage(context, it, response.header("Content-Type")?.substringBefore(';')) }
        }
    }
}

private fun writeImage(context: Context, input: java.io.BufferedInputStream, mimeType: String?) {
    val header = ByteArray(12)
    input.mark(header.size)
    var count = 0
    while (count < header.size) {
        val n = input.read(header, count, header.size - count)
        if (n < 0) break
        count += n
    }
    if (count == 0) throw IOException("图片数据为空")
    input.reset()
    val resolvedMime = detectImageMime(header.copyOf(count), mimeType)
    val ext = when (resolvedMime) {
        "image/png" -> "png"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        else -> "jpg"
    }
    val fileName = "IndexRecord_${System.currentTimeMillis()}.$ext"
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
        put(MediaStore.Images.Media.MIME_TYPE, resolvedMime)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/IndexRecord")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
    }
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        ?: throw IOException("无法创建相册文件")

    try {
        resolver.openOutputStream(uri)?.use { out ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > 128L * 1024 * 1024) throw IOException("图片过大")
                out.write(buffer, 0, n)
            }
            out.flush()
        } ?: throw IOException("无法写入相册文件")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        }
    } catch (e: Throwable) {
        runCatching { resolver.delete(uri, null, null) }
        throw e
    }
}

private fun detectImageMime(bytes: ByteArray, headerMime: String?): String {
    if (bytes.size >= 4 &&
        bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
    ) {
        return "image/png"
    }
    if (bytes.size >= 6 &&
        bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()
    ) {
        return "image/gif"
    }
    if (bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
        bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
    ) {
        return "image/webp"
    }
    val normalized = headerMime?.lowercase().orEmpty()
    return when {
        normalized == "image/png" || normalized == "image/gif" || normalized == "image/webp" -> normalized
        else -> "image/jpeg"
    }
}
