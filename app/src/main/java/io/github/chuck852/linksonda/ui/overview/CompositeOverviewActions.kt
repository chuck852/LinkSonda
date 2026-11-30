package io.github.chuck852.linksonda.ui.overview

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.github.chuck852.linksonda.R

@Composable
internal fun CompositeOverviewActions(onOpenLatest: (() -> Unit)?, onRunExtended: (() -> Unit)?) {
    Column {
        if (onOpenLatest != null) {
            OutlinedButton(onClick = onOpenLatest, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.composite_open_latest))
            }
        }
        if (onRunExtended != null) {
            TextButton(onClick = onRunExtended, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.composite_run_extended))
            }
        }
    }
}
