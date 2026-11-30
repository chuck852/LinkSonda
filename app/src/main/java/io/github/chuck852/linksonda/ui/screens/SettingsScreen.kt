package io.github.chuck852.linksonda.ui.screens

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.chuck852.linksonda.BuildConfig
import io.github.chuck852.linksonda.R
import io.github.chuck852.linksonda.settings.AppLanguage
import io.github.chuck852.linksonda.settings.AppSettings
import io.github.chuck852.linksonda.settings.notificationPermissionUiState
import io.github.chuck852.linksonda.ui.components.Disclosure
import io.github.chuck852.linksonda.ui.theme.LinkSondaSpacing
import io.github.chuck852.linksonda.ui.theme.ThemeBrightness
import io.github.chuck852.linksonda.ui.theme.ThemeMode
import io.github.chuck852.linksonda.updater.UpdaterUiState

@Composable
fun SettingsScreen(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    modifier: Modifier = Modifier,
    updaterState: UpdaterUiState = UpdaterUiState(),
    updaterActions: UpdaterActions = UpdaterActions(),
    backgroundApprovalContent: (@Composable () -> Unit)? = null,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(LinkSondaSpacing.screen),
        verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
    ) {
        item("color-mode") {
            SettingsChoices(
                title = stringResource(R.string.settings_theme_mode_title),
                choices = ThemeMode.entries,
                current = settings.themeMode,
                label = { stringResource(it.titleRes()) },
                detail = { stringResource(it.bodyRes()) },
                onChange = { mode -> onSettingsChange { it.copy(themeMode = mode) } },
            )
        }
        item("brightness") {
            SettingsChoices(
                title = stringResource(R.string.settings_brightness_title),
                choices = ThemeBrightness.entries,
                current = settings.themeBrightness,
                label = { stringResource(it.titleRes()) },
                onChange = { brightness -> onSettingsChange { it.copy(themeBrightness = brightness) } },
            )
        }
        item("language") {
            SettingsChoices(
                title = stringResource(R.string.settings_language_title),
                choices = AppLanguage.entries,
                current = settings.language,
                label = { stringResource(it.titleRes()) },
                onChange = { language -> onSettingsChange { it.copy(language = language) } },
            )
        }
        item("notifications") { NotificationsSection(settings, onSettingsChange) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            item("local-network") { LocalNetworkPermissionSection() }
        }
        if (backgroundApprovalContent != null) {
            item("approved-requests") { backgroundApprovalContent() }
        }
        item("history") { HistorySection(settings, onSettingsChange) }
        item("updates") { UpdatesSection(settings, updaterState, updaterActions, onSettingsChange) }
        item("about") { LocalDataSection() }
    }
}

@RequiresApi(Build.VERSION_CODES.CINNAMON_BUN)
@Composable
private fun LocalNetworkPermissionSection() {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
    var permissionGranted by remember {
        mutableStateOf(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
    }
    var openSettingsInstead by rememberSaveable { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionGranted = granted
        openSettingsInstead = !granted && activity?.shouldShowRequestPermissionRationale(permission) == false
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissionGranted = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
                if (permissionGranted) {
                    openSettingsInstead = false
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Disclosure(
        title = stringResource(R.string.settings_local_network_title),
        summary = stringResource(
            if (permissionGranted) R.string.settings_local_network_allowed else R.string.settings_local_network_off,
        ),
    ) {
        SettingsSectionContent {
            SettingsNote(stringResource(R.string.settings_local_network_body))
            if (!permissionGranted) {
                TextButton(
                    onClick = {
                        if (openSettingsInstead) {
                            context.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                    .setData(Uri.fromParts("package", context.packageName, null)),
                            )
                        } else {
                            permissionLauncher.launch(permission)
                        }
                    },
                    modifier = Modifier.heightIn(min = LinkSondaSpacing.minTouchTarget),
                ) {
                    Text(
                        stringResource(
                            if (openSettingsInstead) {
                                R.string.settings_local_network_open_settings
                            } else {
                                R.string.settings_local_network_request
                            },
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun <T> SettingsChoices(
    title: String,
    choices: List<T>,
    current: T,
    label: @Composable (T) -> String,
    onChange: (T) -> Unit,
    detail: (@Composable (T) -> String)? = null,
    note: (@Composable () -> Unit)? = null,
) {
    Disclosure(title = title, summary = label(current)) {
        SettingsSectionContent {
            Column(modifier = Modifier.selectableGroup()) {
                for (choice in choices) {
                    SettingsRadioRow(
                        title = label(choice),
                        body = detail?.invoke(choice),
                        selected = current == choice,
                        onClick = { if (current != choice) onChange(choice) },
                    )
                }
            }
            note?.invoke()
        }
    }
}

@SuppressLint("InlinedApi") // POST_NOTIFICATIONS is only requested after the API 33 check.
@Composable
private fun NotificationsSection(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var permissionGranted by remember { mutableStateOf(hasNotificationPermission(context)) }
    val latestSettings by rememberUpdatedState(settings)
    val latestOnSettingsChange by rememberUpdatedState(onSettingsChange)

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = hasNotificationPermission(context)
                permissionGranted = granted
                if (!granted && latestSettings.notificationsEnabled) {
                    // Keep the user's preference; only persist that a request was shown.
                    latestOnSettingsChange { current ->
                        if (current.notificationsEnabled) {
                            current.copy(notificationsPermissionRequested = true)
                        } else {
                            current
                        }
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionGranted = granted
        latestOnSettingsChange {
            it.copy(
                notificationsEnabled = granted,
                notificationsPermissionRequested = true,
            )
        }
    }

    val openNotificationSettings: () -> Unit = {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        context.startActivity(intent)
    }

    val permissionUi = notificationPermissionUiState(
        granted = permissionGranted,
        requested = settings.notificationsPermissionRequested,
        preferenceEnabled = settings.notificationsEnabled,
    )

    Disclosure(
        title = stringResource(R.string.settings_notifications_title),
        summary = stringResource(if (permissionUi.effectiveEnabled) R.string.settings_state_on else R.string.settings_state_off),
    ) {
        SettingsSectionContent {
            SettingsSwitchRow(
                title = stringResource(R.string.settings_notifications_switch),
                supportingText = stringResource(R.string.settings_notifications_body),
                checked = permissionUi.effectiveEnabled,
                onCheckedChange = { enabled ->
                    when {
                        !enabled -> onSettingsChange { it.copy(notificationsEnabled = false) }

                        permissionGranted -> onSettingsChange {
                            it.copy(
                                notificationsEnabled = true,
                                notificationsPermissionRequested = true,
                            )
                        }

                        else -> permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                },
            )
            if (permissionUi.showRationale) {
                Text(
                    text = stringResource(R.string.settings_notifications_denied),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                TextButton(
                    onClick = openNotificationSettings,
                    modifier = Modifier.heightIn(min = LinkSondaSpacing.minTouchTarget),
                ) {
                    Text(stringResource(R.string.settings_notifications_open_settings))
                }
            }
        }
    }
}

@Composable
private fun HistorySection(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
) {
    SettingsChoices(
        title = stringResource(R.string.settings_history_retention),
        choices = AppSettings.HISTORY_RETENTION_DAYS,
        current = settings.historyRetentionDays,
        label = { days -> pluralStringResource(R.plurals.settings_history_days, days, days) },
        onChange = { days -> onSettingsChange { it.copy(historyRetentionDays = days) } },
        note = { SettingsNote(stringResource(R.string.settings_history_retention_on_start)) },
    )
}

@Composable
private fun LocalDataSection() {
    Disclosure(
        title = stringResource(R.string.settings_about_title),
        summary = stringResource(R.string.settings_version, BuildConfig.VERSION_NAME),
    ) {
        SettingsSectionContent {
            SettingsNote(stringResource(R.string.settings_local_data_body))
        }
    }
}

@Composable
internal fun SettingsSectionContent(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.padding(horizontal = LinkSondaSpacing.screen, vertical = LinkSondaSpacing.small),
        verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.small),
        content = content,
    )
}

@Composable
internal fun SettingsRadioRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    body: String? = null,
) {
    val selectedDescription = stringResource(R.string.settings_state_selected)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = LinkSondaSpacing.minTouchTarget)
            .minimumInteractiveComponentSize()
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .semantics {
                if (selected) {
                    stateDescription = selectedDescription
                }
            }
            .padding(vertical = LinkSondaSpacing.extraSmall),
        horizontalArrangement = Arrangement.spacedBy(LinkSondaSpacing.medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.extraSmall),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (body != null) {
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun SettingsSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    supportingText: String? = null,
) {
    val state = stringResource(
        if (checked) R.string.settings_state_on else R.string.settings_state_off,
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = LinkSondaSpacing.minTouchTarget)
            .minimumInteractiveComponentSize()
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .semantics { stateDescription = state }
            .padding(vertical = LinkSondaSpacing.extraSmall),
        horizontalArrangement = Arrangement.spacedBy(LinkSondaSpacing.medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(LinkSondaSpacing.extraSmall),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (supportingText != null) {
                Text(
                    text = supportingText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
    }
}

@Composable
internal fun SettingsSubheading(text: String) {
    Text(
        text = text,
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
internal fun SettingsNote(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun hasNotificationPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

@StringRes
private fun ThemeMode.titleRes(): Int = when (this) {
    ThemeMode.ADAPTIVE -> R.string.settings_theme_mode_adaptive
    ThemeMode.ACCENTS -> R.string.settings_theme_mode_accents
    ThemeMode.STATIC -> R.string.settings_theme_mode_static
}

@StringRes
private fun ThemeMode.bodyRes(): Int = when (this) {
    ThemeMode.ADAPTIVE -> R.string.settings_theme_mode_adaptive_body
    ThemeMode.ACCENTS -> R.string.settings_theme_mode_accents_body
    ThemeMode.STATIC -> R.string.settings_theme_mode_static_body
}

@StringRes
private fun ThemeBrightness.titleRes(): Int = when (this) {
    ThemeBrightness.SYSTEM -> R.string.settings_brightness_system
    ThemeBrightness.LIGHT -> R.string.settings_brightness_light
    ThemeBrightness.DARK -> R.string.settings_brightness_dark
}

@StringRes
private fun AppLanguage.titleRes(): Int = when (this) {
    AppLanguage.SYSTEM -> R.string.settings_language_system
    AppLanguage.RUSSIAN -> R.string.settings_language_russian
    AppLanguage.ENGLISH -> R.string.settings_language_english
}
