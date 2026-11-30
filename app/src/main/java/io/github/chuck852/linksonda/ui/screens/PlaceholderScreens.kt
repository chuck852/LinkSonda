package io.github.chuck852.linksonda.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DateRange
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import io.github.chuck852.linksonda.R
import io.github.chuck852.linksonda.domain.CompositeRun
import io.github.chuck852.linksonda.ui.components.EmptyState
import io.github.chuck852.linksonda.ui.theme.LinkSondaSpacing
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
fun HistoryScreen(
    modifier: Modifier = Modifier,
    runs: List<CompositeRun> = emptyList(),
    onOpen: (CompositeRun) -> Unit = {},
) {
    if (runs.isNotEmpty()) {
        val timeFormat = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault())
        LazyColumn(
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(LinkSondaSpacing.screen),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        ) {
            items(runs, key = { it.record.session.id }) { run ->
                OutlinedButton(onClick = { onOpen(run) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(
                        R.string.composite_history_entry,
                        run.record.plan.profileName,
                        timeFormat.format(run.record.session.startedAt),
                    ))
                }
            }
        }
        return
    }
    PlaceholderScreen(
        title = R.string.history_empty_title,
        body = R.string.history_empty_body,
        modifier = modifier,
        icon = Icons.Rounded.DateRange,
    )
}

@Composable
private fun PlaceholderScreen(
    title: Int,
    body: Int,
    modifier: Modifier = Modifier,
    icon: ImageVector,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(LinkSondaSpacing.screen),
    ) {
        EmptyState(
            title = title,
            body = body,
            icon = icon,
        )
    }
}
