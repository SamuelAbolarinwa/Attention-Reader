package com.kokoro.reader.ui.components

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kokoro.reader.data.model.DocumentItem
import com.kokoro.reader.data.model.DocumentType
import com.kokoro.reader.ui.theme.SemanticSuccessDark
import java.io.File
import kotlin.math.abs

@Composable
fun DocumentCard(
    document: DocumentItem,
    onClick: () -> Unit,
    onDelete: () -> Unit,
    onToggleArchive: () -> Unit = {},
    onClearCache: () -> Unit = {},
    onOpenOriginalUrl: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var showMenu by remember { mutableStateOf(false) }

    val coverPalette = remember {
        listOf(
            Color(0xFF222629),
            Color(0xFF1F2724),
            Color(0xFF262329),
            Color(0xFF292521),
            Color(0xFF1F242B),
            Color(0xFF262626)
        )
    }
    val coverBg = remember(document.id) {
        coverPalette[abs(document.id.hashCode()) % coverPalette.size]
    }
    val typeLabel = when (document.type) {
        DocumentType.PDF -> "PDF"
        DocumentType.DOCX -> "DOCX"
        DocumentType.EPUB -> "EPUB"
        DocumentType.WEB -> if (document.isAcademicPaper) "ARXIV" else "WEB"
        DocumentType.TEXT -> "TXT"
    }
    val coverBitmap = remember(document.coverImagePath) {
        val path = document.coverImagePath
        if (path.isNullOrBlank()) null
        else runCatching {
            val f = File(path)
            if (f.exists()) BitmapFactory.decodeFile(f.absolutePath)?.asImageBitmap() else null
        }.getOrNull()
    }
    val cleanTitle = document.title
        .replace(Regex("""\.(pdf|docx|epub|txt)$""", RegexOption.IGNORE_CASE), "")
        .replace('_', ' ')
        .trim()
    val isCompleted = document.progress >= 0.99f

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(vertical = 8.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Real webpage cover (clean center crop, zero overlays) or restrained fallback cover
        Box(
            modifier = Modifier
                .width(52.dp)
                .height(72.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(coverBg)
        ) {
            if (coverBitmap != null) {
                Image(
                    bitmap = coverBitmap,
                    contentDescription = cleanTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Text(
                    text = typeLabel,
                    color = Color(0xFFA6A6A6),
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                )
            }
        }

        Spacer(modifier = Modifier.width(14.dp))

        // Metadata Column
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center
        ) {
            val subtitle = document.author?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
                ?: document.collectionName?.takeIf { it.isNotBlank() }
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
            }

            Text(
                text = cleanTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(modifier = Modifier.height(4.dp))

            val pct = (document.progress * 100).toInt()
            val minsLeft = document.estimatedRemainingMinutes
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isCompleted) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = "Completed",
                        tint = SemanticSuccessDark,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Completed",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    val metaLine = buildString {
                        if (pct > 0) append("$pct% • ")
                        append(if (minsLeft == 1) "1 min left" else "$minsLeft mins left")
                    }
                    Text(
                        text = metaLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (document.progress in 0.01f..0.989f) {
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { document.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                )
            }
        }

        Box {
            IconButton(
                onClick = { showMenu = true },
                modifier = Modifier.size(44.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = "Document options",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            DropdownMenu(
                expanded = showMenu,
                onDismissRequest = { showMenu = false }
            ) {
                if (!document.sourceUrl.isNullOrBlank() && onOpenOriginalUrl != null) {
                    DropdownMenuItem(
                        text = { Text("Open original webpage") },
                        leadingIcon = {
                            Icon(Icons.Default.OpenInBrowser, contentDescription = null)
                        },
                        onClick = {
                            onOpenOriginalUrl(document.sourceUrl)
                            showMenu = false
                        }
                    )
                }
                DropdownMenuItem(
                    text = { Text(if (document.isArchived) "Unarchive" else "Archive") },
                    leadingIcon = {
                        Icon(
                            if (document.isArchived) Icons.Default.Unarchive else Icons.Default.Archive,
                            contentDescription = null
                        )
                    },
                    onClick = {
                        onToggleArchive()
                        showMenu = false
                    }
                )
                DropdownMenuItem(
                    text = { Text("Remove from library", color = MaterialTheme.colorScheme.error) },
                    leadingIcon = {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                    },
                    onClick = {
                        onDelete()
                        showMenu = false
                    }
                )
            }
        }
    }
}
