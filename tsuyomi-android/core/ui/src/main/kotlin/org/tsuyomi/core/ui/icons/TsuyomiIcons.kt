/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.ui.icons

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.NavigateBefore
import androidx.compose.material.icons.automirrored.filled.NavigateNext
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Label
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Reorder
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.SyncAlt
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.ui.graphics.vector.ImageVector

/** Standard Material icon catalogue used by production UI. */
object TsuyomiIcons {
    val Back: ImageVector get() = Icons.AutoMirrored.Filled.ArrowBack
    val Disclosure: ImageVector get() = Icons.Filled.ArrowDropDown
    val Shelf: ImageVector get() = Icons.AutoMirrored.Filled.MenuBook
    val Compass: ImageVector get() = Icons.Filled.Explore
    val More: ImageVector get() = Icons.Filled.MoreHoriz
    val Search: ImageVector get() = Icons.Filled.Search
    val Add: ImageVector get() = Icons.Filled.Add
    val Grid: ImageVector get() = Icons.Filled.GridView
    val List: ImageVector get() = Icons.AutoMirrored.Filled.ViewList
    val Compact: ImageVector get() = Icons.Filled.Reorder
    val Overflow: ImageVector get() = Icons.Filled.MoreVert
    val Refresh: ImageVector get() = Icons.Filled.Refresh
    val ContinueReading: ImageVector get() = Icons.Filled.PlayArrow
    val Recent: ImageVector get() = Icons.Filled.History
    val Bookmark: ImageVector get() = Icons.Filled.Bookmark
    val BookmarkOutline: ImageVector get() = Icons.Filled.BookmarkBorder
    val Selected: ImageVector get() = Icons.Filled.Check
    val Previous: ImageVector get() = Icons.AutoMirrored.Filled.NavigateBefore
    val Next: ImageVector get() = Icons.AutoMirrored.Filled.NavigateNext
    val Chapters: ImageVector get() = Icons.AutoMirrored.Filled.FormatListBulleted
    val Settings: ImageVector get() = Icons.Filled.Settings
    val Dormant: ImageVector get() = Icons.Filled.VisibilityOff
    val Folder: ImageVector get() = Icons.Filled.Folder
    val SmartCollection: ImageVector get() = Icons.Filled.AutoAwesome
    val Mirror: ImageVector get() = Icons.Filled.SyncAlt
    val Updates: ImageVector get() = Icons.Filled.Notifications
    val ViewAll: ImageVector get() = Icons.Filled.OpenInFull
    val Lock: ImageVector get() = Icons.Filled.Lock
    val LockOpen: ImageVector get() = Icons.Filled.LockOpen
    val Info: ImageVector get() = Icons.Filled.Info
    val Verify: ImageVector get() = Icons.Filled.VerifiedUser
    val Cache: ImageVector get() = Icons.Filled.Download
    val Star: ImageVector get() = Icons.Filled.Star
    val StarOutline: ImageVector get() = Icons.Filled.StarBorder
    val Filter: ImageVector get() = Icons.Filled.FilterList
    val Downloaded: ImageVector get() = Icons.Filled.DownloadDone
    val ToTop: ImageVector get() = Icons.Filled.ArrowUpward
    val ToBottom: ImageVector get() = Icons.Filled.ArrowDownward
    val Close: ImageVector get() = Icons.Filled.Close
    val Pin: ImageVector get() = Icons.Filled.PushPin
    val PinOutline: ImageVector get() = Icons.Outlined.PushPin
    val Copy: ImageVector get() = Icons.Filled.ContentCopy
    val Delete: ImageVector get() = Icons.Filled.Delete
    val CreateFolder: ImageVector get() = Icons.Filled.CreateNewFolder
    val MoveToFolder: ImageVector get() = Icons.AutoMirrored.Filled.DriveFileMove
    val SelectAll: ImageVector get() = Icons.Filled.SelectAll
    val DeselectAll: ImageVector get() = Icons.Filled.Deselect
    val Tag: ImageVector get() = Icons.Filled.Label
    val Fullscreen: ImageVector get() = Icons.Filled.Fullscreen
    val FullscreenExit: ImageVector get() = Icons.Filled.FullscreenExit
    val ReadingInfo: ImageVector get() = Icons.Filled.Subtitles
}
