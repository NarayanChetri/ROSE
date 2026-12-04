package dev.narayan.rose.document

import android.content.Context
import android.graphics.Typeface
import android.text.Editable
import android.text.Spannable
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewResponder
import androidx.compose.foundation.relocation.bringIntoViewResponder
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.narayan.rose.ArchiveManager
import dev.narayan.rose.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocumentScreen(
    source: DocumentSource,
    isMarkdownFile: Boolean,
    initialMode: DocumentMode = DocumentMode.VIEW,
    onBack: () -> Unit,
    onOpenExternal: () -> Unit,
    onShare: () -> Unit,
    onOpenLocalFile: (File) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val searchFocusRequester = remember { FocusRequester() }
    val settings = remember { dev.narayan.rose.SettingsManager(context) }
    var allowRemoteImages by remember { mutableStateOf(settings.loadRemoteMarkdownImages) }

    var isLoading by remember { mutableStateOf(true) }
    var loadProgressText by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var documentData by remember { mutableStateOf<DocumentData?>(null) }

    var currentMode by rememberSaveable { mutableStateOf(initialMode) }
    var wordWrap by rememberSaveable { mutableStateOf(true) }
    var showLineNumbers by rememberSaveable { mutableStateOf(true) }
    var useMonospace by rememberSaveable { mutableStateOf(true) }

    var isSearching by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var currentMatchIndex by rememberSaveable { mutableStateOf(0) }

    var showInfoDialog by remember { mutableStateOf(false) }
    var showUnsavedDialog by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var isSaving by remember { mutableStateOf(false) }
    var isDirty by remember { mutableStateOf(false) }

    // Callback to extract edited text from the active editor
    var getActiveEditorText by remember { mutableStateOf<(() -> String)?>(null) }

    val isEffectiveReadOnly = source.isReadOnly || (documentData?.isTruncated == true)

    LaunchedEffect(isEffectiveReadOnly) {
        if (isEffectiveReadOnly && currentMode == DocumentMode.EDIT) {
            keyboardController?.hide()
            currentMode = DocumentMode.VIEW
        }
    }

    // Fast search match calculation
    val currentContent = documentData?.content ?: ""
    val searchMatches = remember(currentContent, searchQuery, isSearching) {
        if (!isSearching || searchQuery.isBlank() || currentContent.isEmpty()) emptyList()
        else {
            val matches = ArrayList<Int>(64)
            var idx = 0
            val len = currentContent.length
            val qLen = searchQuery.length.coerceAtLeast(1)
            while (idx < len && matches.size < 500) {
                val found = currentContent.indexOf(searchQuery, idx, ignoreCase = true)
                if (found == -1) break
                matches.add(found)
                idx = found + qLen
            }
            matches
        }
    }

    // Auto-focus search text field and show keyboard when search opens
    LaunchedEffect(isSearching) {
        if (isSearching) {
            delay(120)
            try {
                searchFocusRequester.requestFocus()
                keyboardController?.show()
            } catch (_: Exception) {}
        } else {
            keyboardController?.hide()
        }
    }

    // Load file content on background thread (safe, non-blocking, and cancellable)
    LaunchedEffect(source) {
        isLoading = true
        errorMessage = null
        documentData = null
        isDirty = false
        loadProgressText = context.getString(R.string.doc_loading)

        try {
            // Give the enter transition animation time to complete cleanly at 60fps
            delay(200)

            loadProgressText = "Reading document…"
            val loaded = withContext(Dispatchers.IO) {
                when (source) {
                    is DocumentSource.FileSource -> {
                        source.file.inputStream().use { stream ->
                            TextEncodingHelper.readText(stream)
                        }
                    }
                    is DocumentSource.UriSource -> {
                        val stream = context.contentResolver.openInputStream(source.uri)
                            ?: throw Exception("Cannot open stream for ${source.displayName}")
                        stream.use {
                            TextEncodingHelper.readText(it)
                        }
                    }
                    is DocumentSource.VirtualZipSource -> {
                        val baos = ByteArrayOutputStream()
                        ArchiveManager.extractEntry(source.archiveFile, source.entryPath, baos, null)
                        baos.toByteArray().inputStream().use { stream ->
                            TextEncodingHelper.readText(stream)
                        }
                    }
                }
            }

            loadProgressText = "Preparing lines…"
            val doc = withContext(Dispatchers.Default) {
                DocumentData.create(
                    content = loaded.content,
                    charsetName = loaded.charsetName,
                    lineEnding = loaded.lineEnding,
                    byteSize = loaded.byteSize,
                    isTruncated = loaded.isTruncated
                )
            }

            documentData = doc
            isLoading = false
        } catch (e: CancellationException) {
            // Cancelled cleanly when user clicked Back or Cancel
            throw e
        } catch (e: Exception) {
            errorMessage = e.message ?: "Failed to open document"
            isLoading = false
        }
    }

    fun handleBack() {
        when {
            isLoading -> {
                // Instantly cancel loading and return
                onBack()
            }
            isSearching -> {
                isSearching = false
                searchQuery = ""
                keyboardController?.hide()
            }
            currentMode == DocumentMode.EDIT -> {
                if (isDirty && !isEffectiveReadOnly) {
                    showUnsavedDialog = true
                } else {
                    keyboardController?.hide()
                    currentMode = DocumentMode.VIEW
                }
            }
            else -> {
                onBack()
            }
        }
    }

    // Protect unsaved changes on back / return to view mode first / cancel loading
    BackHandler {
        handleBack()
    }

    fun saveDocument(onComplete: () -> Unit = {}) {
        if (isEffectiveReadOnly) {
            Toast.makeText(context, R.string.doc_read_only_warning, Toast.LENGTH_SHORT).show()
            return
        }

        val doc = documentData ?: return
        val textToSave = getActiveEditorText?.invoke() ?: doc.content

        isSaving = true
        scope.launch(Dispatchers.IO) {
            val result = when (source) {
                is DocumentSource.FileSource -> {
                    TextEncodingHelper.saveFile(
                        context = context,
                        targetFile = source.file,
                        content = textToSave,
                        charsetName = doc.charsetName,
                        lineEnding = doc.lineEnding
                    )
                }
                is DocumentSource.UriSource -> {
                    TextEncodingHelper.saveUri(
                        context = context,
                        targetUri = source.uri,
                        content = textToSave,
                        charsetName = doc.charsetName,
                        lineEnding = doc.lineEnding
                    )
                }
                is DocumentSource.VirtualZipSource -> {
                    Result.failure(Exception("Cannot save directly inside archive"))
                }
            }

            if (result.isSuccess) {
                val newDoc = withContext(Dispatchers.Default) {
                    DocumentData.create(
                        content = textToSave,
                        charsetName = doc.charsetName,
                        lineEnding = doc.lineEnding,
                        byteSize = textToSave.toByteArray().size.toLong(),
                        isTruncated = false
                    )
                }
                withContext(Dispatchers.Main) {
                    documentData = newDoc
                    isDirty = false
                    isSaving = false
                    Toast.makeText(context, R.string.doc_saved_success, Toast.LENGTH_SHORT).show()
                    onComplete()
                }
            } else {
                withContext(Dispatchers.Main) {
                    isSaving = false
                    val error = result.exceptionOrNull()
                    Toast.makeText(
                        context,
                        context.getString(R.string.doc_save_failed, error?.message ?: ""),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    // Modern Unsaved Changes Confirmation Dialog
    if (showUnsavedDialog) {
        Dialog(
            onDismissRequest = { showUnsavedDialog = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth(0.92f)
                    .widthIn(max = 380.dp),
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 6.dp,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Header Icon Badge
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .background(
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                shape = RoundedCornerShape(18.dp)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Save,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(28.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = stringResource(R.string.doc_unsaved_title),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.5f),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Description,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = source.title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .background(MaterialTheme.colorScheme.primary, CircleShape)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Text(
                        text = stringResource(R.string.doc_unsaved_message, source.title),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        lineHeight = 20.sp
                    )

                    Spacer(modifier = Modifier.height(24.dp))

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                showUnsavedDialog = false
                                saveDocument(onComplete = {
                                    keyboardController?.hide()
                                    currentMode = DocumentMode.VIEW
                                })
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Default.Save,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.doc_save),
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.labelLarge
                            )
                        }

                        OutlinedButton(
                            onClick = {
                                showUnsavedDialog = false
                                isDirty = false
                                keyboardController?.hide()
                                currentMode = DocumentMode.VIEW
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            ),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f))
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.doc_discard),
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.labelLarge
                            )
                        }

                        TextButton(
                            onClick = { showUnsavedDialog = false },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.textButtonColors(
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        ) {
                            Text(
                                text = stringResource(R.string.doc_keep_editing),
                                fontWeight = FontWeight.Medium,
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }
            }
        }
    }

    // Document Details / Stats Dialog
    if (showInfoDialog && documentData != null) {
        val doc = documentData!!
        val stats = remember(doc) {
            DocumentStats.compute(
                text = doc.content,
                byteSize = doc.byteSize,
                encoding = doc.charsetName,
                lineEnding = doc.lineEnding,
                lineCount = doc.lineCount
            )
        }

        AlertDialog(
            onDismissRequest = { showInfoDialog = false },
            shape = RoundedCornerShape(28.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            icon = { Icon(Icons.Default.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
            title = { Text(stringResource(R.string.doc_info), fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatRow(stringResource(R.string.content_desc_file_name), source.title)
                    StatRow(stringResource(R.string.doc_stat_lines), stats.lineCount.toString())
                    StatRow(stringResource(R.string.doc_stat_words), stats.wordCount.toString())
                    StatRow(stringResource(R.string.doc_stat_chars), stats.charCount.toString())
                    StatRow(stringResource(R.string.doc_stat_encoding), stats.encoding)
                    StatRow(stringResource(R.string.doc_stat_line_ending), stats.lineEnding.label)
                    if (isEffectiveReadOnly) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                stringResource(R.string.doc_read_only_warning),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showInfoDialog = false }) {
                    Text(stringResource(R.string.action_done))
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = source.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (isDirty) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .background(MaterialTheme.colorScheme.primary, CircleShape)
                                )
                            }
                            if (isEffectiveReadOnly) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(4.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.doc_read_only),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                        Text(
                            text = when {
                                isLoading -> loadProgressText ?: stringResource(R.string.doc_loading)
                                isMarkdownFile && currentMode == DocumentMode.VIEW -> stringResource(R.string.doc_markdown_reader)
                                currentMode == DocumentMode.VIEW -> "Text Viewer"
                                else -> stringResource(R.string.doc_text_editor)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { handleBack() }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.content_desc_back)
                        )
                    }
                },
                actions = {
                    if (!isLoading && errorMessage == null) {
                        // Search toggle
                        IconButton(onClick = {
                            isSearching = !isSearching
                            if (!isSearching) {
                                searchQuery = ""
                                keyboardController?.hide()
                            }
                        }) {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = stringResource(R.string.action_search),
                                tint = if (isSearching) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                            )
                        }

                        // Edit button (only visible in VIEW mode for editable, non-truncated documents)
                        if (!isEffectiveReadOnly && documentData != null && currentMode == DocumentMode.VIEW) {
                            IconButton(onClick = {
                                currentMode = DocumentMode.EDIT
                            }) {
                                Icon(
                                    imageVector = Icons.Default.Edit,
                                    contentDescription = stringResource(R.string.doc_edit),
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }

                        // Save button (only in EDIT mode for editable, non-truncated documents)
                        if (!isEffectiveReadOnly && currentMode == DocumentMode.EDIT) {
                            IconButton(
                                onClick = { saveDocument() },
                                enabled = isDirty && !isSaving
                            ) {
                                if (isSaving) {
                                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.Save,
                                        contentDescription = stringResource(R.string.doc_save),
                                        tint = if (isDirty) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                    )
                                }
                            }
                        }

                        // Overflow Menu
                        Box {
                            IconButton(onClick = { showOverflowMenu = true }) {
                                Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.content_desc_more_options))
                            }
                            DropdownMenu(
                                expanded = showOverflowMenu,
                                onDismissRequest = { showOverflowMenu = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.doc_info)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        showInfoDialog = true
                                    },
                                    leadingIcon = { Icon(Icons.Default.Info, contentDescription = null) }
                                )
                                if ((!isEffectiveReadOnly && currentMode == DocumentMode.EDIT) || documentData?.isLargeFile == true) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(if (wordWrap) "${stringResource(R.string.doc_word_wrap)}: ON" else "${stringResource(R.string.doc_word_wrap)}: OFF")
                                        },
                                        onClick = {
                                            wordWrap = !wordWrap
                                            showOverflowMenu = false
                                        },
                                        leadingIcon = { Icon(Icons.Default.WrapText, contentDescription = null) }
                                    )
                                    DropdownMenuItem(
                                        text = {
                                            Text(if (showLineNumbers) "${stringResource(R.string.doc_line_numbers)}: ON" else "${stringResource(R.string.doc_line_numbers)}: OFF")
                                        },
                                        onClick = {
                                            showLineNumbers = !showLineNumbers
                                            showOverflowMenu = false
                                        },
                                        leadingIcon = { Icon(Icons.Default.FormatListNumbered, contentDescription = null) }
                                    )
                                    DropdownMenuItem(
                                        text = {
                                            Text(if (useMonospace) "${stringResource(R.string.doc_monospace)}: ON" else "${stringResource(R.string.doc_monospace)}: OFF")
                                        },
                                        onClick = {
                                            useMonospace = !useMonospace
                                            showOverflowMenu = false
                                        },
                                        leadingIcon = { Icon(Icons.Default.Code, contentDescription = null) }
                                    )
                                }
                                if (isMarkdownFile && currentMode == DocumentMode.VIEW) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                if (allowRemoteImages) "${stringResource(R.string.doc_load_remote_images)}: ON"
                                                else "${stringResource(R.string.doc_load_remote_images)}: OFF"
                                            )
                                        },
                                        onClick = {
                                            val updated = !allowRemoteImages
                                            allowRemoteImages = updated
                                            settings.loadRemoteMarkdownImages = updated
                                            showOverflowMenu = false
                                        },
                                        leadingIcon = { Icon(Icons.Default.Image, contentDescription = null) }
                                    )
                                }
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.action_share)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onShare()
                                    },
                                    leadingIcon = { Icon(Icons.Default.Share, contentDescription = null) }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.doc_open_external)) },
                                    onClick = {
                                        showOverflowMenu = false
                                        onOpenExternal()
                                    },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null) }
                                )
                            }
                        }
                    }
                }
            )
        },
        bottomBar = {
            if (!isLoading && errorMessage == null && documentData != null) {
                val doc = documentData!!
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${doc.lineCount} lines  •  ${doc.content.length} chars",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "${doc.charsetName}  •  ${doc.lineEnding.label}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            // In-Document Search Bar
            AnimatedVisibility(visible = isSearching) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextField(
                            value = searchQuery,
                            onValueChange = {
                                searchQuery = it
                                currentMatchIndex = 0
                            },
                            placeholder = { Text(stringResource(R.string.doc_search_hint), style = MaterialTheme.typography.bodySmall) },
                            singleLine = true,
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent
                            ),
                            textStyle = MaterialTheme.typography.bodyMedium,
                            keyboardOptions = KeyboardOptions(
                                imeAction = ImeAction.Search
                            ),
                            keyboardActions = KeyboardActions(
                                onSearch = {
                                    if (searchMatches.isNotEmpty()) {
                                        currentMatchIndex = (currentMatchIndex + 1) % searchMatches.size
                                    }
                                }
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .focusRequester(searchFocusRequester)
                        )

                        if (searchQuery.isNotBlank()) {
                            Text(
                                text = if (searchMatches.isEmpty()) {
                                    stringResource(R.string.doc_no_matches)
                                } else {
                                    stringResource(R.string.doc_matches_count, currentMatchIndex + 1, searchMatches.size)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 6.dp)
                            )

                            IconButton(
                                onClick = {
                                    if (searchMatches.isNotEmpty()) {
                                        currentMatchIndex = if (currentMatchIndex > 0) currentMatchIndex - 1 else searchMatches.size - 1
                                    }
                                },
                                enabled = searchMatches.isNotEmpty(),
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Previous match")
                            }

                            IconButton(
                                onClick = {
                                    if (searchMatches.isNotEmpty()) {
                                        currentMatchIndex = (currentMatchIndex + 1) % searchMatches.size
                                    }
                                },
                                enabled = searchMatches.isNotEmpty(),
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Next match")
                            }
                        }

                        IconButton(
                            onClick = {
                                isSearching = false
                                searchQuery = ""
                                keyboardController?.hide()
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(Icons.Default.Close, contentDescription = stringResource(R.string.action_close))
                        }
                    }
                }
            }

            // Truncation Warning Banner
            if (documentData?.isTruncated == true) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(
                                R.string.doc_large_file_warning,
                                "${(documentData?.byteSize ?: 0) / (1024 * 1024)} MB",
                                50000
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }

            // Content Area
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    isLoading -> {
                        // User-cancellable loading state with smooth animation
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(72.dp)
                                    .background(
                                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                                        shape = RoundedCornerShape(22.dp)
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(36.dp),
                                    color = MaterialTheme.colorScheme.primary,
                                    strokeWidth = 3.dp
                                )
                            }
                            Spacer(modifier = Modifier.height(20.dp))
                            Text(
                                text = source.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = loadProgressText ?: stringResource(R.string.doc_loading),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(28.dp))
                            OutlinedButton(
                                onClick = { handleBack() },
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.action_cancel),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }
                    errorMessage != null -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                Icons.Default.ErrorOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(48.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                stringResource(R.string.doc_failed_to_load, errorMessage ?: ""),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(20.dp))
                            OutlinedButton(onClick = { onBack() }) {
                                Text(stringResource(R.string.action_done))
                            }
                        }
                    }
                    documentData != null -> {
                        val doc = documentData!!
                        if (isMarkdownFile && currentMode == DocumentMode.VIEW) {
                            // Virtualized Markdown Reader Mode
                            val baseDir = (source as? DocumentSource.FileSource)?.file?.parentFile
                            val markdownListState = rememberLazyListState()

                            val activeMatchCharOffset = if (isSearching) searchMatches.getOrNull(currentMatchIndex) else null
                            LaunchedEffect(activeMatchCharOffset) {
                                if (activeMatchCharOffset != null && doc.lineCount > 0) {
                                    val lineIdx = doc.findLineForOffset(activeMatchCharOffset)
                                    val approxBlock = (lineIdx / 3).coerceAtLeast(0)
                                    markdownListState.animateScrollToItem(approxBlock)
                                }
                            }

                            Box(modifier = Modifier.fillMaxSize()) {
                                MarkdownDocument(
                                    markdown = doc.content,
                                    baseDir = baseDir,
                                    lazyListState = markdownListState,
                                    allowRemoteImages = allowRemoteImages,
                                    onRequestLoadRemoteImages = {
                                        allowRemoteImages = true
                                        settings.loadRemoteMarkdownImages = true
                                    },
                                    onLinkClick = { target ->
                                        val lower = target.lowercase()
                                        if (lower.startsWith("http://") ||
                                            lower.startsWith("https://") ||
                                            lower.startsWith("mailto:") ||
                                            lower.startsWith("tel:")
                                        ) {
                                            try {
                                                uriHandler.openUri(target)
                                            } catch (_: Exception) {}
                                        } else {
                                            val linkedFile = File(target)
                                            if (linkedFile.exists() && linkedFile.isFile) {
                                                onOpenLocalFile(linkedFile)
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxSize()
                                )
                                LazyColumnFastScrollbar(
                                    listState = markdownListState,
                                    totalItems = doc.lineCount / 3 + 1,
                                    modifier = Modifier.align(Alignment.CenterEnd)
                                )
                            }
                        } else if (doc.isLargeFile) {
                            // Large File Mode (≥ 50,000 chars / ~800KB+)
                            if (isEffectiveReadOnly || currentMode == DocumentMode.VIEW) {
                                VirtualizedTextViewer(
                                    doc = doc,
                                    wordWrap = wordWrap,
                                    showLineNumbers = showLineNumbers,
                                    useMonospace = useMonospace,
                                    searchQuery = if (isSearching) searchQuery else "",
                                    searchMatches = if (isSearching) searchMatches else emptyList(),
                                    currentMatchIndex = currentMatchIndex
                                )
                            } else {
                                NativeTextEditor(
                                    initialContent = doc.content,
                                    onTextChanged = { isDirty = true },
                                    wordWrap = wordWrap,
                                    useMonospace = useMonospace,
                                    onRegisterEditor = { getter ->
                                        getActiveEditorText = getter
                                    }
                                )
                            }
                        } else {
                            // Small File Mode (< 50,000 chars)
                            SmallFileTextEditorContent(
                                content = doc.content,
                                onContentChange = { newText ->
                                    if (!isEffectiveReadOnly) isDirty = true
                                },
                                isReadOnly = isEffectiveReadOnly || currentMode == DocumentMode.VIEW,
                                wordWrap = wordWrap,
                                showLineNumbers = showLineNumbers,
                                useMonospace = useMonospace,
                                searchQuery = if (isSearching) searchQuery else "",
                                searchMatches = if (isSearching) searchMatches else emptyList(),
                                currentMatchIndex = currentMatchIndex,
                                onRegisterEditor = { getter ->
                                    getActiveEditorText = getter
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════
// 1. VIRTUALIZED TEXT VIEWER
//    Uses LazyColumn with pre-computed line offsets (IntArray).
//    Zero full-string splitting, zero GC pressure, 60fps scrolling.
// ═══════════════════════════════════════════════════════════════════════

@Composable
private fun VirtualizedTextViewer(
    doc: DocumentData,
    wordWrap: Boolean,
    showLineNumbers: Boolean,
    useMonospace: Boolean,
    searchQuery: String,
    searchMatches: List<Int>,
    currentMatchIndex: Int
) {
    val listState = rememberLazyListState()
    val horizontalScrollState = rememberScrollState()

    val fontFamily = if (useMonospace) FontFamily.Monospace else FontFamily.Default
    val textColor = MaterialTheme.colorScheme.onSurface
    val lineNumColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    val gutterBg = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.5f)
    val gutterDivider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)

    // Calculate fixed gutter width in O(1) based on maxLineDigits
    val gutterWidth = (doc.maxLineDigits * 8 + 18).dp

    // Scroll to active match line
    val activeMatchOffset = searchMatches.getOrNull(currentMatchIndex)
    LaunchedEffect(activeMatchOffset) {
        if (activeMatchOffset != null && doc.lineCount > 0) {
            val targetLine = doc.findLineForOffset(activeMatchOffset)
            val scrollIndex = (targetLine - 5).coerceAtLeast(0)
            listState.animateScrollToItem(scrollIndex)
        }
    }

    val highlightColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.85f)
    val activeHighlightColor = MaterialTheme.colorScheme.primary
    val onHighlightTextColor = MaterialTheme.colorScheme.onTertiaryContainer
    val onActiveHighlightTextColor = MaterialTheme.colorScheme.onPrimary

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .then(if (!wordWrap) Modifier.horizontalScroll(horizontalScrollState) else Modifier)
        ) {
            items(
                count = doc.lineCount,
                key = { it }
            ) { index ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top
                ) {
                    // Line number gutter (fixed width, zero intrinsic measurements)
                    if (showLineNumbers) {
                        Box(
                            modifier = Modifier
                                .width(gutterWidth)
                                .background(gutterBg)
                                .padding(horizontal = 8.dp),
                            contentAlignment = Alignment.CenterEnd
                        ) {
                            Text(
                                text = "${index + 1}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 22.sp,
                                textAlign = TextAlign.End,
                                color = lineNumColor,
                                maxLines = 1
                            )
                        }
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(22.dp)
                                .background(gutterDivider)
                        )
                    }

                    // Line content — extracted on-demand for visible rows only
                    val line = doc.getLine(index)
                    val lineStart = doc.lineStarts[index]
                    val lineEnd = if (index + 1 < doc.lineCount) doc.lineStarts[index + 1] else doc.content.length

                    val hasMatchOnThisLine = searchQuery.isNotBlank() && searchMatches.any { it in lineStart until lineEnd }

                    if (hasMatchOnThisLine) {
                        val annotated = remember(line, activeMatchOffset, searchQuery) {
                            buildAnnotatedString {
                                append(line)
                                val qLen = searchQuery.length
                                var searchIdx = 0
                                while (searchIdx < line.length) {
                                    val found = line.indexOf(searchQuery, searchIdx, ignoreCase = true)
                                    if (found == -1) break
                                    val globalCharOffset = lineStart + found
                                    val isActive = activeMatchOffset != null && globalCharOffset == activeMatchOffset
                                    addStyle(
                                        SpanStyle(
                                            background = if (isActive) activeHighlightColor else highlightColor,
                                            color = if (isActive) onActiveHighlightTextColor else onHighlightTextColor,
                                            fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium
                                        ),
                                        found,
                                        (found + qLen).coerceAtMost(line.length)
                                    )
                                    searchIdx = found + qLen.coerceAtLeast(1)
                                }
                            }
                        }
                        Text(
                            text = annotated,
                            fontFamily = fontFamily,
                            fontSize = 13.5.sp,
                            lineHeight = 22.sp,
                            color = textColor,
                            softWrap = wordWrap,
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 12.dp)
                        )
                    } else {
                        Text(
                            text = line,
                            fontFamily = fontFamily,
                            fontSize = 13.5.sp,
                            lineHeight = 22.sp,
                            color = textColor,
                            softWrap = wordWrap,
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 12.dp)
                        )
                    }
                }
            }
        }

        // Fast Scrollbar
        LazyColumnFastScrollbar(
            listState = listState,
            totalItems = doc.lineCount,
            modifier = Modifier.align(Alignment.CenterEnd)
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════
// 2. NATIVE EditText EDITOR (for editing large files)
//    Decoupled keystroke updating prevents continuous recompositions
//    and string allocations during typing. 60fps typing speed.
// ═══════════════════════════════════════════════════════════════════════

@Composable
private fun NativeTextEditor(
    initialContent: String,
    onTextChanged: () -> Unit,
    wordWrap: Boolean,
    useMonospace: Boolean,
    onRegisterEditor: (() -> String) -> Unit
) {
    val context = LocalContext.current
    val surfaceColor = MaterialTheme.colorScheme.surface
    val textColor = MaterialTheme.colorScheme.onSurface
    val cursorColor = MaterialTheme.colorScheme.primary

    AndroidView(
        factory = { ctx ->
            EditText(ctx).apply {
                setText(initialContent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setLineSpacing(0f, 1.35f)
                typeface = if (useMonospace) Typeface.MONOSPACE else Typeface.DEFAULT
                setTextColor(textColor.toArgb())
                setBackgroundColor(surfaceColor.toArgb())
                highlightColor = cursorColor.copy(alpha = 0.3f).toArgb()
                setPadding(
                    dpToPx(ctx, 12f), dpToPx(ctx, 12f),
                    dpToPx(ctx, 12f), dpToPx(ctx, 160f)
                )
                isFocusable = true
                isFocusableInTouchMode = true
                gravity = android.view.Gravity.TOP or android.view.Gravity.START
                inputType = EditorInfo.TYPE_CLASS_TEXT or
                        EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE or
                        EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                isSingleLine = false
                setHorizontallyScrolling(!wordWrap)
                if (!wordWrap) {
                    isHorizontalScrollBarEnabled = true
                }
                isVerticalScrollBarEnabled = true

                var hasNotifiedFirstChange = false
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        if (!hasNotifiedFirstChange) {
                            hasNotifiedFirstChange = true
                            onTextChanged()
                        }
                    }
                })

                onRegisterEditor { text.toString() }
            }
        },
        update = { editText ->
            editText.typeface = if (useMonospace) Typeface.MONOSPACE else Typeface.DEFAULT
            editText.setHorizontallyScrolling(!wordWrap)
        },
        modifier = Modifier.fillMaxSize()
    )
}

private fun dpToPx(context: Context, dp: Float): Int {
    return TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, dp,
        context.resources.displayMetrics
    ).toInt()
}

// ═══════════════════════════════════════════════════════════════════════
// 3. FAST SCROLLBAR FOR LazyColumn
// ═══════════════════════════════════════════════════════════════════════

@Composable
private fun LazyColumnFastScrollbar(
    listState: LazyListState,
    totalItems: Int,
    modifier: Modifier = Modifier
) {
    if (totalItems <= 0) return

    val density = LocalDensity.current
    val coroutineScope = rememberCoroutineScope()
    var trackHeightPx by remember { mutableStateOf(0f) }
    var isDragging by remember { mutableStateOf(false) }

    val isScrolling = listState.isScrollInProgress || isDragging
    val alpha by animateFloatAsState(
        targetValue = if (isScrolling) 0.85f else 0.35f,
        animationSpec = tween(durationMillis = 200),
        label = "scrollbarAlpha"
    )
    val thumbWidth by animateDpAsState(
        targetValue = if (isDragging) 7.dp else 4.dp,
        animationSpec = tween(durationMillis = 150),
        label = "thumbWidth"
    )

    Box(
        modifier = modifier
            .fillMaxHeight()
            .width(28.dp)
            .onGloballyPositioned { coordinates ->
                trackHeightPx = coordinates.size.height.toFloat()
            }
            .pointerInput(listState, trackHeightPx, totalItems) {
                detectTapGestures { offset ->
                    if (trackHeightPx > 0f && totalItems > 0) {
                        val fraction = (offset.y / trackHeightPx).coerceIn(0f, 1f)
                        val targetIndex = (fraction * totalItems).toInt().coerceIn(0, totalItems - 1)
                        coroutineScope.launch {
                            listState.scrollToItem(targetIndex)
                        }
                    }
                }
            }
            .pointerInput(listState, trackHeightPx, totalItems) {
                detectVerticalDragGestures(
                    onDragStart = { isDragging = true },
                    onDragEnd = { isDragging = false },
                    onDragCancel = { isDragging = false },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        if (trackHeightPx > 0f && totalItems > 0) {
                            val fraction = dragAmount / trackHeightPx
                            val indexDelta = (fraction * totalItems).toInt()
                            val firstVisible = listState.firstVisibleItemIndex
                            val targetIndex = (firstVisible + indexDelta).coerceIn(0, totalItems - 1)
                            coroutineScope.launch {
                                listState.scrollToItem(targetIndex)
                            }
                        }
                    }
                )
            }
    ) {
        if (trackHeightPx > 0f && totalItems > 0) {
            val firstVisibleFraction = listState.firstVisibleItemIndex.toFloat() / totalItems
            val visibleFraction = (listState.layoutInfo.visibleItemsInfo.size.toFloat() / totalItems).coerceIn(0.02f, 1f)

            val minThumbHeightPx = with(density) { 36.dp.toPx() }
            val thumbHeightPx = (trackHeightPx * visibleFraction).coerceIn(minThumbHeightPx, trackHeightPx)
            val maxThumbOffset = (trackHeightPx - thumbHeightPx).coerceAtLeast(0f)
            val currentOffsetPx = firstVisibleFraction * maxThumbOffset
            val thumbHeightDp = with(density) { thumbHeightPx.toDp() }

            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(end = 3.dp)
                    .offset { IntOffset(0, currentOffsetPx.roundToInt()) }
                    .width(thumbWidth)
                    .height(thumbHeightDp)
                    .clip(CircleShape)
                    .background(
                        (if (isDragging) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            .copy(alpha = alpha)
                    )
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════
// 4. VERTICAL FAST SCROLLBAR FOR SCROLL STATE
// ═══════════════════════════════════════════════════════════════════════

@Composable
fun VerticalFastScrollbar(
    scrollState: ScrollState,
    modifier: Modifier = Modifier
) {
    if (scrollState.maxValue <= 0) return

    val density = LocalDensity.current
    val coroutineScope = rememberCoroutineScope()
    var trackHeightPx by remember { mutableStateOf(0f) }
    var isDragging by remember { mutableStateOf(false) }

    val isScrolling = scrollState.isScrollInProgress || isDragging
    val alpha by animateFloatAsState(
        targetValue = if (isScrolling) 0.85f else 0.35f,
        animationSpec = tween(durationMillis = 200),
        label = "scrollbarAlpha"
    )
    val thumbWidth by animateDpAsState(
        targetValue = if (isDragging) 7.dp else 4.dp,
        animationSpec = tween(durationMillis = 150),
        label = "thumbWidth"
    )

    Box(
        modifier = modifier
            .fillMaxHeight()
            .width(28.dp)
            .onGloballyPositioned { coordinates ->
                trackHeightPx = coordinates.size.height.toFloat()
            }
            .pointerInput(scrollState, trackHeightPx) {
                detectTapGestures { offset ->
                    if (trackHeightPx > 0f && scrollState.maxValue > 0) {
                        val fraction = (offset.y / trackHeightPx).coerceIn(0f, 1f)
                        coroutineScope.launch {
                            scrollState.scrollTo((fraction * scrollState.maxValue).toInt())
                        }
                    }
                }
            }
            .pointerInput(scrollState, trackHeightPx) {
                detectVerticalDragGestures(
                    onDragStart = { isDragging = true },
                    onDragEnd = { isDragging = false },
                    onDragCancel = { isDragging = false },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        if (trackHeightPx > 0f && scrollState.maxValue > 0) {
                            val minThumbHeightPx = with(density) { 36.dp.toPx() }
                            val totalContentHeight = scrollState.maxValue + trackHeightPx
                            val proportion = (trackHeightPx / totalContentHeight).coerceIn(0.05f, 1f)
                            val thumbHeightPx = (trackHeightPx * proportion).coerceIn(minThumbHeightPx, trackHeightPx)
                            val maxThumbOffset = (trackHeightPx - thumbHeightPx).coerceAtLeast(1f)

                            val scrollDelta = (dragAmount / maxThumbOffset) * scrollState.maxValue
                            coroutineScope.launch {
                                scrollState.scrollBy(scrollDelta)
                            }
                        }
                    }
                )
            }
    ) {
        if (trackHeightPx > 0f && scrollState.maxValue > 0) {
            val minThumbHeightPx = with(density) { 36.dp.toPx() }
            val totalContentHeight = scrollState.maxValue + trackHeightPx
            val proportion = (trackHeightPx / totalContentHeight).coerceIn(0.05f, 1f)
            val thumbHeightPx = (trackHeightPx * proportion).coerceIn(minThumbHeightPx, trackHeightPx)
            val maxThumbOffset = (trackHeightPx - thumbHeightPx).coerceAtLeast(0f)

            val currentOffsetPx = if (scrollState.maxValue > 0) {
                (scrollState.value.toFloat() / scrollState.maxValue) * maxThumbOffset
            } else 0f

            val thumbHeightDp = with(density) { thumbHeightPx.toDp() }

            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(end = 3.dp)
                    .offset { IntOffset(0, currentOffsetPx.roundToInt()) }
                    .width(thumbWidth)
                    .height(thumbHeightDp)
                    .clip(CircleShape)
                    .background(
                        (if (isDragging) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            .copy(alpha = alpha)
                    )
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════
// 5. SMALL-FILE COMPOSE TEXT EDITOR (< 50,000 chars)
// ═══════════════════════════════════════════════════════════════════════

class SearchHighlightTransformation(
    private val searchQuery: String,
    private val activeMatchCharOffset: Int?,
    private val highlightColor: Color,
    private val activeHighlightColor: Color,
    private val onHighlightTextColor: Color,
    private val onActiveHighlightTextColor: Color
) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        if (searchQuery.isBlank()) {
            return TransformedText(text, OffsetMapping.Identity)
        }
        val rawText = text.text
        val queryLength = searchQuery.length
        val builder = AnnotatedString.Builder(text)
        var idx = 0
        while (idx < rawText.length) {
            val found = rawText.indexOf(searchQuery, idx, ignoreCase = true)
            if (found == -1) break
            val isActive = (activeMatchCharOffset != null && found == activeMatchCharOffset)
            val bg = if (isActive) activeHighlightColor else highlightColor
            val fg = if (isActive) onActiveHighlightTextColor else onHighlightTextColor

            builder.addStyle(
                SpanStyle(
                    background = bg,
                    color = fg,
                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium
                ),
                found,
                found + queryLength
            )
            idx = found + queryLength.coerceAtLeast(1)
        }
        return TransformedText(builder.toAnnotatedString(), OffsetMapping.Identity)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SmallFileTextEditorContent(
    content: String,
    onContentChange: (String) -> Unit,
    isReadOnly: Boolean,
    wordWrap: Boolean,
    showLineNumbers: Boolean,
    useMonospace: Boolean,
    searchQuery: String = "",
    searchMatches: List<Int> = emptyList(),
    currentMatchIndex: Int = 0,
    onRegisterEditor: (() -> String) -> Unit
) {
    val verticalScrollState = rememberScrollState()
    val horizontalScrollState = rememberScrollState()
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    var scrollJob by remember { mutableStateOf<Job?>(null) }

    var textFieldValue by remember {
        mutableStateOf(
            TextFieldValue(
                text = content,
                selection = TextRange.Zero
            )
        )
    }

    LaunchedEffect(content) {
        if (textFieldValue.text != content) {
            textFieldValue = textFieldValue.copy(text = content)
        }
    }

    LaunchedEffect(textFieldValue.text) {
        onRegisterEditor { textFieldValue.text }
    }

    val lines = remember(textFieldValue.text) { textFieldValue.text.split('\n') }
    val lineCount = lines.size

    val textStyle = TextStyle(
        fontFamily = if (useMonospace) FontFamily.Monospace else FontFamily.Default,
        fontSize = 13.5.sp,
        lineHeight = 22.sp,
        color = MaterialTheme.colorScheme.onSurface
    )

    var textLayoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }
    var viewportHeightPx by remember { mutableStateOf(0) }

    val activeMatchCharOffset = remember(searchMatches, currentMatchIndex) {
        searchMatches.getOrNull(currentMatchIndex)
    }

    val highlightColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.85f)
    val activeHighlightColor = MaterialTheme.colorScheme.primary
    val onHighlightTextColor = MaterialTheme.colorScheme.onTertiaryContainer
    val onActiveHighlightTextColor = MaterialTheme.colorScheme.onPrimary

    val visualTransformation = remember(
        searchQuery,
        activeMatchCharOffset,
        highlightColor,
        activeHighlightColor,
        onHighlightTextColor,
        onActiveHighlightTextColor
    ) {
        if (searchQuery.isNotBlank()) {
            SearchHighlightTransformation(
                searchQuery = searchQuery,
                activeMatchCharOffset = activeMatchCharOffset,
                highlightColor = highlightColor,
                activeHighlightColor = activeHighlightColor,
                onHighlightTextColor = onHighlightTextColor,
                onActiveHighlightTextColor = onActiveHighlightTextColor
            )
        } else {
            VisualTransformation.None
        }
    }

    LaunchedEffect(activeMatchCharOffset, textLayoutResult) {
        if (activeMatchCharOffset != null) {
            val layout = textLayoutResult
            val vHeight = if (verticalScrollState.viewportSize > 0) {
                verticalScrollState.viewportSize.toFloat()
            } else {
                viewportHeightPx.toFloat()
            }
            val paddingTopPx = with(density) { 12.dp.toPx() }

            if (layout != null && activeMatchCharOffset in 0..layout.layoutInput.text.length) {
                try {
                    val safeOffset = activeMatchCharOffset.coerceIn(0, (layout.layoutInput.text.length - 1).coerceAtLeast(0))
                    val box = layout.getBoundingBox(safeOffset)
                    val targetY = (box.top + paddingTopPx - vHeight / 3f)
                        .coerceIn(0f, verticalScrollState.maxValue.toFloat())
                    verticalScrollState.animateScrollTo(targetY.toInt())

                    if (!wordWrap) {
                        val targetX = (box.left - 40f).coerceIn(0f, horizontalScrollState.maxValue.toFloat())
                        horizontalScrollState.animateScrollTo(targetX.toInt())
                    }
                } catch (_: Exception) {}
            } else {
                val lineIndex = content.take(activeMatchCharOffset).count { it == '\n' }
                val lineHeightPx = with(density) { 22.sp.toPx() }
                val estimatedY = (lineIndex * lineHeightPx + paddingTopPx - vHeight / 3f)
                    .coerceIn(0f, verticalScrollState.maxValue.toFloat())
                verticalScrollState.animateScrollTo(estimatedY.toInt())
            }
        }
    }

    val bringIntoViewResponder = remember(verticalScrollState) {
        object : BringIntoViewResponder {
            override fun calculateRectForParent(localRect: Rect): Rect {
                val currentY = verticalScrollState.value.toFloat()
                return Rect(0f, currentY, localRect.width, currentY + 1f)
            }

            override suspend fun bringChildIntoView(localRect: () -> Rect?) {
                val rect = localRect() ?: return
                val viewportHeight = if (verticalScrollState.viewportSize > 0) {
                    verticalScrollState.viewportSize.toFloat()
                } else {
                    viewportHeightPx.toFloat()
                }
                if (viewportHeight <= 0f) return

                if (rect.height > viewportHeight * 0.5f) {
                    return
                }

                val paddingTopPx = with(density) { 12.dp.toPx() }

                if (rect.top <= paddingTopPx && verticalScrollState.value > 40) {
                    return
                }

                val actualTop = rect.top + paddingTopPx
                val actualBottom = rect.bottom + paddingTopPx
                val currentScroll = verticalScrollState.value.toFloat()
                val marginPx = with(density) { 48.dp.toPx() }

                val isOffScreen = actualTop < currentScroll + marginPx || actualBottom > currentScroll + viewportHeight - marginPx
                if (isOffScreen) {
                    val targetScroll = (actualTop - viewportHeight / 3f).coerceIn(0f, verticalScrollState.maxValue.toFloat())
                    verticalScrollState.animateScrollTo(targetScroll.toInt())
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coordinates ->
                viewportHeightPx = coordinates.size.height
            }
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
        ) {
            if (showLineNumbers) {
                val lineNumbersText = remember(lineCount) {
                    val sb = StringBuilder(lineCount * 4)
                    for (i in 1..lineCount) {
                        sb.append(i).append('\n')
                    }
                    sb.toString()
                }
                Box(
                    modifier = Modifier
                        .verticalScroll(verticalScrollState)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.5f))
                        .padding(horizontal = 8.dp, vertical = 12.dp),
                    contentAlignment = Alignment.TopEnd
                ) {
                    Text(
                        text = lineNumbersText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 22.sp,
                        textAlign = TextAlign.End,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                    )
                }
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .verticalScroll(verticalScrollState)
                    .then(
                        if (!wordWrap) Modifier.horizontalScroll(horizontalScrollState) else Modifier
                    )
                    .padding(horizontal = 12.dp, vertical = 12.dp)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    BasicTextField(
                        value = textFieldValue,
                        onValueChange = { newValue ->
                            val textChanged = newValue.text != textFieldValue.text
                            textFieldValue = newValue
                            if (textChanged) {
                                onContentChange(newValue.text)
                                val cursorOffset = newValue.selection.end.coerceIn(0, newValue.text.length)
                                val paddingTopPx = with(density) { 12.dp.toPx() }
                                val lineHeightPx = with(density) { 22.sp.toPx() }

                                val layout = textLayoutResult
                                val cursorRect = if (layout != null && layout.layoutInput.text.isNotEmpty()) {
                                    val safeOffset = cursorOffset.coerceIn(0, layout.layoutInput.text.length)
                                    try {
                                        layout.getCursorRect(safeOffset)
                                    } catch (e: Exception) {
                                        null
                                    }
                                } else null

                                val rawTop = cursorRect?.top ?: (newValue.text.take(cursorOffset).count { it == '\n' } * lineHeightPx)
                                val rawBottom = cursorRect?.bottom ?: (rawTop + lineHeightPx)
                                val cursorTop = rawTop + paddingTopPx
                                val cursorBottom = rawBottom + paddingTopPx

                                val vHeight = if (verticalScrollState.viewportSize > 0) {
                                    verticalScrollState.viewportSize.toFloat()
                                } else {
                                    viewportHeightPx.toFloat()
                                }

                                if (vHeight > 0f) {
                                    val currentScroll = verticalScrollState.value.toFloat()
                                    val marginPx = with(density) { 48.dp.toPx() }
                                    val isOffScreen = cursorTop < currentScroll + marginPx || cursorBottom > currentScroll + vHeight - marginPx
                                    if (isOffScreen) {
                                        val targetScroll = (cursorTop - vHeight / 3f).coerceIn(0f, verticalScrollState.maxValue.toFloat())
                                        if (scrollJob?.isActive != true) {
                                            scrollJob = scope.launch {
                                                verticalScrollState.animateScrollTo(targetScroll.toInt())
                                            }
                                        }
                                    }
                                }
                            }
                        },
                        readOnly = isReadOnly,
                        textStyle = textStyle,
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        visualTransformation = visualTransformation,
                        onTextLayout = { layoutResult ->
                            textLayoutResult = layoutResult
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .bringIntoViewResponder(bringIntoViewResponder)
                    )

                    if (!isReadOnly) {
                        Spacer(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 160.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) {
                                    focusRequester.requestFocus()
                                    textFieldValue = textFieldValue.copy(
                                        selection = TextRange(textFieldValue.text.length)
                                    )
                                }
                        )
                    }
                }
            }
        }

        VerticalFastScrollbar(
            scrollState = verticalScrollState,
            modifier = Modifier.align(Alignment.CenterEnd)
        )
    }
}

@Composable
fun StatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
