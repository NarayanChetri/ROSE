package dev.narayan.rose.filejob

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FileCopy
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PublishedWithChanges
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.narayan.rose.R
import dev.narayan.rose.formatFileSize
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun FileConflictDialog(
    conflict: FileConflictRequest,
    onDecision: (ConflictAction, Boolean) -> Unit
) {
    var applyToAll by remember(conflict.id) { mutableStateOf(false) }

    val titleText = when {
        conflict.incomingIsDirectory && conflict.existingIsDirectory -> stringResource(R.string.conflict_title_folder)
        !conflict.incomingIsDirectory && !conflict.existingIsDirectory -> stringResource(R.string.conflict_title_file)
        else -> stringResource(R.string.conflict_title_item)
    }

    val replaceDescription = when {
        !conflict.canReplace -> stringResource(R.string.conflict_same_file_note)
        conflict.incomingIsDirectory && conflict.existingIsDirectory -> stringResource(R.string.conflict_action_replace_folder_desc)
        conflict.incomingIsDirectory != conflict.existingIsDirectory -> stringResource(R.string.conflict_action_replace_type_desc)
        else -> stringResource(R.string.conflict_action_replace_file_desc)
    }

    Dialog(
        onDismissRequest = { onDecision(ConflictAction.CANCEL, false) },
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 460.dp)
                .heightIn(max = 640.dp),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            shadowElevation = 16.dp
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(22.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.tertiaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.WarningAmber,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = titleText,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(
                                R.string.conflict_subtitle,
                                conflict.operationLabel,
                                conflict.targetDirDisplay
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = conflict.fileName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        ConflictItemSummaryRow(
                            label = stringResource(R.string.conflict_label_new),
                            isDirectory = conflict.incomingIsDirectory,
                            size = conflict.incomingSize,
                            lastModified = conflict.incomingLastModified,
                            accentColor = MaterialTheme.colorScheme.primary
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                        )
                        ConflictItemSummaryRow(
                            label = stringResource(R.string.conflict_label_existing),
                            isDirectory = conflict.existingIsDirectory,
                            size = conflict.existingSize,
                            lastModified = conflict.existingLastModified,
                            accentColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                ConflictActionOptionCard(
                    icon = Icons.Default.PublishedWithChanges,
                    title = stringResource(R.string.conflict_action_replace),
                    subtitle = replaceDescription,
                    enabled = conflict.canReplace,
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                    iconTint = MaterialTheme.colorScheme.error,
                    onClick = { onDecision(ConflictAction.REPLACE, applyToAll) }
                )

                Spacer(modifier = Modifier.height(8.dp))

                ConflictActionOptionCard(
                    icon = Icons.Default.FileCopy,
                    title = stringResource(R.string.conflict_action_keep_both),
                    subtitle = stringResource(R.string.conflict_action_keep_both_desc),
                    enabled = true,
                    containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                    iconTint = MaterialTheme.colorScheme.primary,
                    onClick = { onDecision(ConflictAction.KEEP_BOTH, applyToAll) }
                )

                Spacer(modifier = Modifier.height(8.dp))

                ConflictActionOptionCard(
                    icon = Icons.Default.SkipNext,
                    title = stringResource(R.string.conflict_action_skip),
                    subtitle = stringResource(R.string.conflict_action_skip_desc),
                    enabled = true,
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                    onClick = { onDecision(ConflictAction.SKIP, applyToAll) }
                )

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { applyToAll = !applyToAll }
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = applyToAll,
                        onCheckedChange = { applyToAll = it }
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.conflict_apply_to_all),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = { onDecision(ConflictAction.CANCEL, false) }) {
                        Text(
                            text = stringResource(R.string.action_cancel),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConflictItemSummaryRow(
    label: String,
    isDirectory: Boolean,
    size: Long?,
    lastModified: Long?,
    accentColor: Color
) {
    val folderLabel = stringResource(R.string.conflict_item_folder)
    val details = remember(isDirectory, size, lastModified, folderLabel) {
        val parts = mutableListOf<String>()
        if (isDirectory) {
            parts.add(folderLabel)
        } else if (size != null && size >= 0L) {
            parts.add(formatFileSize(size))
        }
        if (lastModified != null && lastModified > 0L) {
            parts.add(SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.getDefault()).format(Date(lastModified)))
        }
        parts.joinToString(" • ")
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(
            imageVector = if (isDirectory) Icons.Default.Folder else Icons.AutoMirrored.Filled.InsertDriveFile,
            contentDescription = null,
            tint = accentColor,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = accentColor,
            modifier = Modifier.widthIn(min = 64.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = details.ifEmpty { if (isDirectory) folderLabel else "—" },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun ConflictActionOptionCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    enabled: Boolean,
    containerColor: Color,
    iconTint: Color,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.48f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
