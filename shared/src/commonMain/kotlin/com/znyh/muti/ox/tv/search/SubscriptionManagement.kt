package com.znyh.muti.ox.tv.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.znyh.muti.ox.tv.config.Site

@Composable
internal fun SubscriptionListDialog(
    library: SubscriptionLibrary,
    loaded: Boolean,
    busy: Boolean,
    close: () -> Unit,
    select: (SavedSubscription) -> Unit,
    remove: (SavedSubscription) -> Unit,
) {
    AlertDialog(
        onDismissRequest = close, title = { Text("管理订阅") },
        confirmButton = { TextButton(close) { Text("完成") } },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
                items(library.entries, key = SavedSubscription::id) { entry ->
                    val active = entry.id == library.activeId
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(entry.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (active && loaded) Text("当前", color = MaterialTheme.colorScheme.primary)
                        else TextButton({ select(entry) }, enabled = !busy) { Text("使用") }
                        if (!active) TextButton({ remove(entry) }, enabled = !busy) { Text("移除") }
                    }
                    HorizontalDivider()
                }
            }
        },
    )
}

@Composable
internal fun SubscriptionSitesDialog(
    allSites: List<Site>,
    visibleSites: List<Site>,
    homeKey: String?,
    configKeys: Set<String>,
    busy: Boolean,
    close: () -> Unit,
    setHome: (String) -> Unit,
    setVisible: (String, Boolean) -> Unit,
    setSearchEnabled: (String, Boolean) -> Unit,
) {
    val visible = remember(visibleSites) { visibleSites.associateBy(Site::key) }
    AlertDialog(
        onDismissRequest = close, title = { Text("管理站点") },
        confirmButton = { TextButton(close) { Text("完成") } },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                items(allSites, key = Site::key) { site ->
                    val current = visible[site.key]
                    Column {
                        Text(site.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            Checkbox(current != null, { setVisible(site.key, it) }, enabled = !busy)
                            Text("显示")
                            Checkbox(current?.searchable == true && site.key !in configKeys,
                                { setSearchEnabled(site.key, it) },
                                enabled = !busy && current != null && site.searchable && site.key !in configKeys)
                            Text("搜索")
                            if (current != null && site.key !in configKeys) {
                                TextButton({ setHome(site.key) }, enabled = !busy && site.key != homeKey) {
                                    Text(if (site.key == homeKey) "默认站点" else "设为默认")
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
        },
    )
}
