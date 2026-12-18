package com.lume.app.ui.screens

import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.lume.app.data.server.ServerAuth
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import com.lume.app.ui.components.ActionSheetDivider
import com.lume.app.ui.components.ActionSheetRow
import com.lume.app.ui.components.BackButton
import com.lume.app.ui.components.LumeActionSheet
import com.lume.app.ui.components.LumeBadge
import com.lume.app.ui.components.LumeEmptyState
import androidx.compose.material.icons.automirrored.outlined.Login
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.ReportProblem
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import com.lume.app.data.source.SourceProblem
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import com.lume.app.LocalAppContainer
import com.lume.app.R
import com.lume.app.data.library.LibImportStage
import com.lume.app.data.library.LibImportStatus
import com.lume.app.data.network.LineProbeResult
import com.lume.app.data.source.SourceEngines
import com.lume.app.domain.CatalogSource
import com.lume.app.domain.PackState
import com.lume.app.domain.SourceSetting
import com.lume.app.ui.components.CheckRow
import com.lume.app.ui.components.ChoiceChip
import com.lume.app.ui.components.LumeInsets
import com.lume.app.ui.components.SwitchRow
import com.lume.app.ui.components.sourceProblemText
import com.lume.app.ui.nav.Routes
import com.lume.app.ui.source.SourceLoginActivity
import com.lume.app.ui.theme.AppColors
import com.lume.app.ui.theme.animatedItem

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SourcesScreen(nav: NavHostController) {
    val context = LocalContext.current
    val container = LocalAppContainer.current
    val vm: SourcesViewModel = viewModel { SourcesViewModel(container) }
    val sources by vm.sources.collectAsState()
    val activeId by vm.activeId.collectAsState()
    val disabled by vm.disabled.collectAsState()
    val pinned by vm.pinned.collectAsState()
    val importStatus by vm.importStatus.collectAsState()
    val problems by vm.problems.collectAsState()
    val lineChooserSourceId = vm.lineChooserSourceId
    val lineProbeResults = vm.lineProbeResults
    val probingLines = vm.probingLines
    val snack = remember { SnackbarHostState() }
    val importPackFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::importFile)
    }
    var settingsForId by rememberSaveable { mutableStateOf<String?>(null) }
    val settingsFor = sources.firstOrNull { it.manifest.id == settingsForId }
    LaunchedEffect(vm) { vm.messages.collect { snack.showSnackbar(it) } }

    // Pinned sources first, then by language, each group alphabetical.
    val grouped = remember(sources, pinned) {
        val sorted = sources.sortedBy { it.manifest.name.lowercase() }
        val pinnedList = sorted.filter { it.manifest.id in pinned }
        val rest = sorted.filterNot { it.manifest.id in pinned }
            .groupBy { languageGroupKey(it.manifest.language) }
            .toList()
            .sortedBy { languageGroupSort(it.first) }
        (if (pinnedList.isEmpty()) emptyList() else listOf(PINNED_GROUP to pinnedList)) + rest
    }

    Scaffold(
        containerColor = AppColors.background,
        contentWindowInsets = LumeInsets.scaffold,
        snackbarHost = { SnackbarHost(snack) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.sources_title), color = AppColors.textPrimary) },
                navigationIcon = {
                    BackButton(onClick = { nav.popBackStack() })
                },
                actions = {
                    IconButton(onClick = { nav.navigate(Routes.ErrorLog) }) {
                        Icon(
                            Icons.Outlined.ReportProblem,
                            stringResource(R.string.error_log_title),
                            tint = if (problems.isEmpty()) AppColors.textSecondary else AppColors.danger,
                        )
                    }
                },
                windowInsets = LumeInsets.topBar,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = AppColors.background),
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
                .fillMaxSize()
                .background(AppColors.background),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        ) {
            importStatus?.let { status ->
                item(key = "bookmark-import") {
                    BookmarkImportCard(status, onDismiss = vm::dismissImportStatus, modifier = animatedItem())
                }
            }
            item(key = "import") { ImportSection(vm) { importPackFile.launch(arrayOf("application/json", "text/json", "text/plain", "*/*")) } }
            item(key = "packs") { PackCatalogue(vm) }
            if (grouped.isEmpty()) {
                item(key = "mode-empty") {
                    val activeMode by container.prefs.activeMode.collectAsState()
                    val label = container.installedModules.firstOrNull { it.kind == activeMode }?.labelRes
                    LumeEmptyState(
                        icon = Icons.Outlined.Explore,
                        title = stringResource(R.string.mode_coming_title, label?.let { stringResource(it) }.orEmpty()),
                    )
                }
            }
            grouped.forEach { (langKey, list) ->
                item(key = "lang-$langKey") {
                    SourcesSectionLabel(
                        if (langKey == PINNED_GROUP) stringResource(R.string.source_pinned) else languageGroupLabel(langKey),
                    )
                }
                items(list, key = { "$langKey-${it.manifest.id}" }) { source ->
                    val id = source.manifest.id
                    val isLib = SourceEngines.isLib(source.manifest.engine)
                    val token by vm.loginToken(id).collectAsState(initial = null)
                    CatalogSourceRow(
                        source = source,
                        selected = id == activeId,
                        disabled = id in disabled,
                        pinned = id in pinned,
                        removable = vm.isRemovable(id),
                        isServer = vm.isServer(id),
                        onEditServer = { vm.startEditServer(id) },
                        onPicaCredentials = if (vm.isPicaComic(id)) ({ vm.startPicaCredentials(id) }) else null,
                        loggedIn = token != null,
                        showLogin = isLib,
                        hasSettings = source.settings().isNotEmpty(),
                        problem = problems[id],
                        modifier = animatedItem(),
                        onSelect = {
                            vm.setActive(id)
                            nav.navigate(Routes.browse(id))
                        },
                        onLineChoices = { vm.openLineChooser(id) },
                        onBrowse = { nav.navigate(Routes.browse(id)) },
                        onSettings = { settingsForId = source.manifest.id },
                        onPin = { vm.setPinned(id, it) },
                        onDisable = { vm.setDisabled(id, it) },
                        onRemove = { vm.remove(id) },
                        onLogin = { SourceLoginActivity.start(context, id) },
                        onLogout = { vm.logout(id) },
                        onImportBookmarks = if (isLib && token != null) ({ vm.importBookmarks(id) }) else null,
                        importingBookmarks = importStatus?.let { it.running && it.sourceId == id } == true,
                    )
                }
                item(key = "gap-$langKey") { Spacer(Modifier.height(8.dp)) }
            }
            item(key = "disabled-hint") {
                Text(
                    stringResource(R.string.sources_disabled_hint),
                    color = AppColors.textTertiary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                Text(
                    stringResource(R.string.source_line_long_press_hint),
                    color = AppColors.textTertiary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
        }
    }

    // Android 17 times out connections to a home server until the user allows local network access.
    val localNetworkPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        vm.saveServer()
    }
    vm.serverDraft?.let { draft ->
        ServerDialog(
            draft,
            onSave = {
                val needs = Build.VERSION.SDK_INT >= 37 && ServerAuth.isLocalNetwork(draft.url) &&
                    ContextCompat.checkSelfPermission(context, LOCAL_NETWORK_PERMISSION) != PackageManager.PERMISSION_GRANTED
                if (needs) localNetworkPermission.launch(LOCAL_NETWORK_PERMISSION) else vm.saveServer()
            },
            onDismiss = vm::dismissServerDialog,
        )
    }

    vm.picaCredentialDraft?.let { draft ->
        PicaCredentialsDialog(
            draft = draft,
            onSave = vm::savePicaCredentials,
            onClear = vm::clearPicaCredentials,
            onDismiss = vm::dismissPicaCredentials,
        )
    }

    lineChooserSourceId?.let { sourceId ->
        val source = sources.firstOrNull { it.manifest.id == sourceId }
        SourceLineChooserDialog(
            sourceName = source?.manifest?.name ?: sourceId,
            results = lineProbeResults[sourceId].orEmpty(),
            allResults = lineProbeResults,
            selectedHost = source?.let(::selectedLineHost),
            testing = probingLines,
            onSelect = { vm.selectLine(sourceId, it) },
            onDismiss = vm::closeLineChooser,
        )
    }

    settingsFor?.let { source ->
        SourceSettingsDialog(
            name = source.manifest.name,
            settings = source.settings(),
            initial = vm.settingsOf(source.manifest.id),
            onDismiss = { settingsForId = null },
            onSave = { values ->
                vm.saveSettings(source.manifest.id, values)
                settingsForId = null
            },
        )
    }
}

private const val PINNED_GROUP = "pinned"
private const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

/** The bookmark import: its stage and a progress bar while it runs, its summary once done. */
@Composable
private fun BookmarkImportCard(status: LibImportStatus, onDismiss: () -> Unit, modifier: Modifier) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(AppColors.surface)
            .padding(14.dp),
    ) {
        Text(
            stringResource(R.string.source_bookmarks_card_title, status.sourceName),
            color = AppColors.textPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(6.dp))
        when (val stage = status.stage) {
            LibImportStage.Fetching -> ImportStageLine(stringResource(R.string.source_bookmarks_stage_fetching), null)
            is LibImportStage.Adding -> ImportStageLine(stringResource(R.string.source_bookmarks_stage_adding, stage.titles), null)
            is LibImportStage.Progress -> ImportStageLine(
                pluralStringResource(R.plurals.source_bookmarks_stage_progress, stage.total, stage.done, stage.total),
                if (stage.total > 0) stage.done.toFloat() / stage.total else null,
            )
            LibImportStage.Finished -> {
                val r = status.result
                val error = status.error
                val summary = when {
                    error != null -> stringResource(R.string.source_bookmarks_failed, error)
                    r == null || (r.added == 0 && r.alreadyInLibrary == 0) ->
                        stringResource(R.string.source_bookmarks_empty, status.sourceName)
                    else -> stringResource(
                        R.string.source_bookmarks_done, status.sourceName, r.added, r.alreadyInLibrary, r.folders, r.progress,
                    )
                }
                Text(
                    summary,
                    color = if (status.error != null) AppColors.danger else AppColors.textSecondary,
                    fontSize = 13.sp,
                )
                if (r != null && r.progressMissed > 0) {
                    Text(
                        pluralStringResource(R.plurals.source_bookmarks_progress_missed, r.progressMissed, r.progressMissed),
                        color = AppColors.textTertiary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                    Text(stringResource(R.string.action_close), color = AppColors.accentText)
                }
            }
        }
    }
}

/** One running stage: its label and a bar ([fraction] null: indeterminate). */
@Composable
private fun ImportStageLine(label: String, fraction: Float?) {
    Text(label, color = AppColors.textSecondary, fontSize = 13.sp)
    Spacer(Modifier.height(8.dp))
    if (fraction == null) {
        LinearProgressIndicator(
            modifier = Modifier.fillMaxWidth(),
            color = AppColors.accent,
            trackColor = AppColors.background,
        )
    } else {
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth(),
            color = AppColors.accent,
            trackColor = AppColors.background,
        )
    }
    Spacer(Modifier.height(6.dp))
    Text(stringResource(R.string.source_bookmarks_stage_hint), color = AppColors.textTertiary, fontSize = 11.sp)
}

@Composable
private fun ImportSection(vm: SourcesViewModel, onImportFile: () -> Unit) {
    Column {
        Text(
            text = stringResource(R.string.sources_engines_hint),
            color = AppColors.textSecondary,
            fontSize = 13.sp,
            lineHeight = 18.sp,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.sources_import_hint),
            color = AppColors.textPrimary,
            fontSize = 14.sp,
        )
        Spacer(Modifier.height(8.dp))
        TextField(
            value = vm.importUrl,
            onValueChange = { vm.importUrl = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text("https://…/madara-site.json", color = AppColors.textTertiary) },
            colors = TextFieldDefaults.colors(
                focusedContainerColor = AppColors.search,
                unfocusedContainerColor = AppColors.search,
                focusedTextColor = AppColors.textPrimary,
                unfocusedTextColor = AppColors.textPrimary,
                cursorColor = AppColors.accent,
                focusedIndicatorColor = AppColors.accentText,
                unfocusedIndicatorColor = AppColors.divider,
            ),
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = vm::import,
            enabled = !vm.busy,
            colors = ButtonDefaults.buttonColors(containerColor = AppColors.accent, contentColor = AppColors.onAccent),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                if (vm.busy) stringResource(R.string.sources_importing)
                else stringResource(R.string.sources_import_by_url),
            )
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onImportFile,
            enabled = !vm.busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.sources_import_by_file), color = AppColors.textPrimary)
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = vm::startAddServer, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.server_add), color = AppColors.textPrimary)
        }
        Text(
            text = stringResource(R.string.server_add_hint),
            color = AppColors.textTertiary,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/** A single-line text field in the style of the screen; [secret] hides the characters. */
@Composable
private fun ServerTextField(
    value: String,
    onValueChange: (String) -> Unit,
    secret: Boolean = false,
    placeholder: String? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        placeholder = placeholder?.let { { Text(it, color = AppColors.textTertiary) } },
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (secret) KeyboardType.Password else keyboardType,
            autoCorrectEnabled = false,
            capitalization = KeyboardCapitalization.None,
        ),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = AppColors.search,
            unfocusedContainerColor = AppColors.search,
            focusedTextColor = AppColors.textPrimary,
            unfocusedTextColor = AppColors.textPrimary,
            cursorColor = AppColors.accent,
            focusedIndicatorColor = AppColors.accentText,
            unfocusedIndicatorColor = AppColors.divider,
        ),
    )
}

/** Adds or edits a self-hosted server: type, address and sign-in. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServerDialog(draft: SourcesViewModel.ServerDraft, onSave: () -> Unit, onDismiss: () -> Unit) {
    val editing = draft.editId != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (editing) R.string.server_edit_title else R.string.server_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (!editing) {
                    Text(stringResource(R.string.server_type), color = AppColors.textSecondary, fontSize = 13.sp, modifier = Modifier.padding(bottom = 6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SourceEngines.serverEngines.forEach { engine ->
                            ChoiceChip(
                                label = SourceEngines.displayName(engine),
                                selected = draft.engine == engine,
                                onClick = { draft.engine = engine },
                            )
                        }
                    }
                }
                Text(stringResource(R.string.server_name), color = AppColors.textSecondary, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
                ServerTextField(draft.name, { draft.name = it }, placeholder = stringResource(R.string.server_name_hint))
                Text(stringResource(R.string.server_url), color = AppColors.textSecondary, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
                ServerTextField(draft.url, { draft.url = it }, placeholder = "https://komga.example.com", keyboardType = KeyboardType.Uri)
                if (draft.isPlainHttp) {
                    Text(
                        stringResource(R.string.server_http_warning),
                        color = AppColors.danger,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                Text(stringResource(R.string.server_signin), color = AppColors.textSecondary, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ChoiceChip(
                        label = stringResource(R.string.server_signin_password),
                        selected = !draft.useApiKey,
                        onClick = { draft.useApiKey = false },
                    )
                    ChoiceChip(
                        label = stringResource(R.string.server_signin_apikey),
                        selected = draft.useApiKey,
                        onClick = { draft.useApiKey = true },
                    )
                }
                Spacer(Modifier.height(8.dp))
                if (draft.useApiKey) {
                    ServerTextField(draft.apiKey, { draft.apiKey = it }, secret = true, placeholder = stringResource(R.string.server_apikey))
                } else {
                    ServerTextField(draft.username, { draft.username = it }, placeholder = stringResource(R.string.server_username))
                    Spacer(Modifier.height(6.dp))
                    ServerTextField(draft.password, { draft.password = it }, secret = true, placeholder = stringResource(R.string.server_password))
                }
                Text(
                    stringResource(if (editing) R.string.server_signin_keep else R.string.server_signin_optional),
                    color = AppColors.textTertiary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
                draft.error?.let {
                    Text(it, color = AppColors.danger, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onSave, enabled = !draft.saving) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun PackCatalogue(vm: SourcesViewModel) {
    val packs = vm.packs
    Column(Modifier.padding(top = 8.dp)) {
        SourcesSectionLabel(stringResource(R.string.sources_section_packs))
        if (packs == null) {
            OutlinedButton(onClick = { vm.checkPacks() }, enabled = !vm.packsLoading, modifier = Modifier.fillMaxWidth()) {
                Text(
                    if (vm.packsLoading) stringResource(R.string.sources_packs_checking)
                    else stringResource(R.string.sources_packs_check),
                    color = AppColors.textPrimary,
                )
            }
        } else if (packs.isEmpty()) {
            Text(stringResource(R.string.sources_packs_empty), color = AppColors.textSecondary, fontSize = 13.sp)
        } else {
            val updates = packs.count { it.state == PackState.UpdateAvailable }
            if (updates > 0) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        pluralStringResource(R.plurals.sources_packs_updates, updates, updates),
                        color = AppColors.accentText,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = vm::updateAllPacks, enabled = !vm.busy) {
                        Text(stringResource(R.string.sources_packs_update_all), color = AppColors.accentText)
                    }
                }
            }
            packs.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(row.entry.name, color = AppColors.textPrimary, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(
                                SourceEngines.displayName(row.entry.engine),
                                row.entry.language?.uppercase(),
                                row.entry.version,
                                "18+".takeIf { row.entry.nsfw },
                            ).joinToString(" · "),
                            color = AppColors.textSecondary,
                            fontSize = 12.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    when (row.state) {
                        PackState.Installed -> Text(
                            stringResource(R.string.sources_pack_installed),
                            color = AppColors.textTertiary,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(end = 8.dp),
                        )
                        PackState.NotInstalled -> TextButton(onClick = { vm.installPack(row.entry) }, enabled = !vm.busy) {
                            Text(stringResource(R.string.sources_pack_install), color = AppColors.accentText)
                        }
                        PackState.UpdateAvailable -> TextButton(onClick = { vm.installPack(row.entry) }, enabled = !vm.busy) {
                            Text(stringResource(R.string.sources_pack_update, row.entry.version), color = AppColors.accentText)
                        }
                    }
                }
            }
        }
        vm.packsError?.let { Text(it, color = AppColors.danger, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp)) }
        if (vm.packsLoading && packs != null) {
            Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = AppColors.accent, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

private fun languageGroupKey(language: String?): String {
    val tag = language?.trim()?.lowercase().orEmpty()
    return when {
        tag.isEmpty() || tag == "multi" || tag.contains(",") -> "multi"
        tag.startsWith("ru") -> "ru"
        tag.startsWith("en") -> "en"
        else -> tag.take(8)
    }
}

private fun languageGroupSort(key: String): Int = when (key) {
    "ru" -> 0
    "en" -> 1
    "multi" -> 2
    else -> 3
}

@Composable
private fun languageGroupLabel(key: String): String = when (key) {
    "ru" -> stringResource(R.string.sources_lang_ru)
    "en" -> stringResource(R.string.sources_lang_en)
    "multi" -> stringResource(R.string.sources_lang_multi)
    else -> key.uppercase()
}

@Composable
private fun SourcesSectionLabel(text: String) {
    Text(
        text = text,
        color = AppColors.textTertiary,
        fontSize = 12.sp,
        modifier = Modifier.padding(bottom = 6.dp, top = 4.dp),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CatalogSourceRow(
    source: CatalogSource,
    selected: Boolean,
    disabled: Boolean,
    pinned: Boolean,
    removable: Boolean,
    isServer: Boolean,
    onEditServer: () -> Unit,
    loggedIn: Boolean,
    showLogin: Boolean,
    hasSettings: Boolean,
    /** The source's last failure in this session, if its latest call failed. */
    problem: SourceProblem?,
    modifier: Modifier,
    onSelect: () -> Unit,
    onLineChoices: () -> Unit,
    onBrowse: () -> Unit,
    onSettings: () -> Unit,
    onPin: (Boolean) -> Unit,
    onDisable: (Boolean) -> Unit,
    onRemove: () -> Unit,
    onLogin: () -> Unit,
    onLogout: () -> Unit,
    onPicaCredentials: (() -> Unit)? = null,
    /** Shown in the menu for a signed-in Lib source. */
    onImportBookmarks: (() -> Unit)? = null,
    importingBookmarks: Boolean = false,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val engine = source.manifest.engine
    val langBadge = languageBadge(source.manifest.language)
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) AppColors.selection else AppColors.surface)
            .combinedClickable(
                role = Role.RadioButton,
                onClick = onSelect,
                onLongClick = onLineChoices,
            )
            .padding(start = 4.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            colors = RadioButtonDefaults.colors(
                selectedColor = AppColors.accentText,
                unselectedColor = AppColors.textSecondary,
            ),
        )
        Column(modifier = Modifier.weight(1f).padding(start = 4.dp).alpha(if (disabled) 0.5f else 1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    source.manifest.name,
                    color = AppColors.textPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.padding(horizontal = 4.dp))
                LumeBadge(text = langBadge)
                if (pinned) {
                    Icon(
                        Icons.Outlined.PushPin,
                        contentDescription = null,
                        tint = AppColors.textTertiary,
                        modifier = Modifier.padding(start = 6.dp).size(13.dp),
                    )
                }
            }
            Text(
                buildString {
                    append(SourceEngines.displayName(engine))
                    append(" · ")
                    append(SourceEngines.kindLabel(context, engine))
                    if (showLogin) {
                        append(" · ")
                        append(
                            if (loggedIn) resources.getString(R.string.source_auth_on)
                            else resources.getString(R.string.source_auth_off),
                        )
                    }
                    if (disabled) {
                        append(" · ")
                        append(resources.getString(R.string.source_disabled))
                    }
                },
                color = AppColors.textSecondary,
                fontSize = 12.sp,
            )
            Text(source.manifest.baseUrl, color = AppColors.textTertiary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (problem != null) {
                Text(
                    sourceProblemText(problem),
                    color = AppColors.danger,
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (importingBookmarks) {
            CircularProgressIndicator(
                modifier = Modifier.padding(horizontal = 8.dp).size(18.dp),
                color = AppColors.accent,
                strokeWidth = 2.dp,
            )
        }
        if (showLogin) {
            IconButton(onClick = { if (loggedIn) onLogout() else onLogin() }) {
                Icon(
                    if (loggedIn) Icons.AutoMirrored.Outlined.Logout else Icons.AutoMirrored.Outlined.Login,
                    contentDescription = stringResource(if (loggedIn) R.string.action_logout else R.string.action_login),
                    tint = if (loggedIn) AppColors.accentText else AppColors.textSecondary,
                )
            }
        }
        IconButton(onClick = { menuOpen = true }) {
            Icon(Icons.Outlined.MoreVert, stringResource(R.string.source_action_more), tint = AppColors.textSecondary)
        }
    }

    if (menuOpen) {
        fun pick(action: () -> Unit) {
            menuOpen = false
            action()
        }
        LumeActionSheet(
            title = source.manifest.name,
            subtitle = source.manifest.baseUrl,
            onDismissRequest = { menuOpen = false },
        ) {
            ActionSheetRow(
                icon = Icons.Outlined.Explore,
                label = stringResource(R.string.source_action_browse),
                accent = true,
                onClick = { pick(onBrowse) },
            )
            if (isServer) {
                ActionSheetRow(
                    icon = Icons.Outlined.Edit,
                    label = stringResource(R.string.server_action_edit),
                    onClick = { pick(onEditServer) },
                )
            }
            if (onPicaCredentials != null) {
                ActionSheetRow(
                    icon = Icons.AutoMirrored.Outlined.Login,
                    label = stringResource(R.string.source_action_credentials),
                    onClick = { pick(onPicaCredentials) },
                )
            }
            if (hasSettings) {
                ActionSheetRow(
                    icon = Icons.Outlined.Settings,
                    label = stringResource(R.string.source_action_settings),
                    onClick = { pick(onSettings) },
                )
            }
            if (onImportBookmarks != null) {
                ActionSheetRow(
                    icon = Icons.Outlined.CloudDownload,
                    label = stringResource(R.string.source_action_import_bookmarks),
                    enabled = !importingBookmarks,
                    onClick = { pick(onImportBookmarks) },
                )
            }
            ActionSheetRow(
                icon = Icons.Outlined.PushPin,
                label = stringResource(if (pinned) R.string.source_action_unpin else R.string.source_action_pin),
                onClick = { pick { onPin(!pinned) } },
            )
            // The active source stays enabled.
            if (!selected || disabled) {
                ActionSheetRow(
                    icon = if (disabled) Icons.Outlined.Visibility else Icons.Outlined.VisibilityOff,
                    label = stringResource(if (disabled) R.string.source_action_enable else R.string.source_action_disable),
                    onClick = { pick { onDisable(!disabled) } },
                )
            }
            if (removable) {
                ActionSheetDivider()
                ActionSheetRow(
                    icon = Icons.Outlined.Delete,
                    label = stringResource(R.string.action_remove),
                    danger = true,
                    onClick = { pick(onRemove) },
                )
            }
        }
    }
}

@Composable
private fun SourceLineChooserDialog(
    sourceName: String,
    results: List<LineProbeResult>,
    allResults: Map<String, List<LineProbeResult>>,
    selectedHost: String?,
    testing: Boolean,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val reachableSources = allResults.values.count { rows -> rows.any(LineProbeResult::reachable) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.source_line_dialog_title, sourceName)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    stringResource(R.string.source_line_dialog_hint),
                    color = AppColors.textSecondary,
                    fontSize = 12.sp,
                )
                if (testing) {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = AppColors.accent,
                        trackColor = AppColors.background,
                    )
                    Text(stringResource(R.string.source_line_auto_testing), color = AppColors.textTertiary, fontSize = 12.sp)
                }
                if (allResults.isNotEmpty()) {
                    Text(
                        stringResource(R.string.source_line_tested_summary, reachableSources, allResults.size),
                        color = AppColors.textTertiary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                    )
                }
                if (results.isEmpty() && !testing) {
                    Text(
                        stringResource(R.string.source_line_probe_none),
                        color = AppColors.textTertiary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
                results.forEach { result ->
                    val selected = result.host.equals(selectedHost, ignoreCase = true)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) AppColors.selection else AppColors.surface)
                            .clickable(enabled = result.reachable) { onSelect(result.host) }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = selected,
                            onClick = { if (result.reachable) onSelect(result.host) },
                            enabled = result.reachable,
                            colors = RadioButtonDefaults.colors(
                                selectedColor = AppColors.accentText,
                                unselectedColor = AppColors.textSecondary,
                            ),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(result.host, color = AppColors.textPrimary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val status = if (result.reachable) {
                                stringResource(
                                    R.string.source_line_status_ok,
                                    result.statusCode ?: 0,
                                    result.elapsedMillis ?: 0L,
                                )
                            } else {
                                stringResource(R.string.source_line_status_failed, result.failure ?: "HTTP ${result.statusCode ?: 0}")
                            }
                            Text(status, color = if (result.reachable) AppColors.textSecondary else AppColors.danger, fontSize = 11.sp)
                        }
                        if (selected) Text(
                            stringResource(R.string.source_line_selected),
                            color = AppColors.accentText,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}

private fun selectedLineHost(source: CatalogSource): String? = source.manifest.configString("lineHost") ?: runCatching {
    java.net.URI(source.manifest.configString("apiBase") ?: source.manifest.baseUrl).host
}.getOrNull()

@Composable
private fun PicaCredentialsDialog(
    draft: SourcesViewModel.PicaCredentialDraft,
    onSave: () -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.pica_credentials_title, draft.sourceName)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(R.string.pica_credentials_hint),
                    color = AppColors.textSecondary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.pica_username_email), color = AppColors.textSecondary, fontSize = 13.sp)
                ServerTextField(draft.username, { draft.username = it }, placeholder = stringResource(R.string.pica_username_email))
                Text(
                    stringResource(R.string.server_password),
                    color = AppColors.textSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 8.dp),
                )
                ServerTextField(
                    draft.password,
                    { draft.password = it },
                    secret = true,
                    placeholder = if (draft.hasSavedCredentials) stringResource(R.string.pica_password_keep) else null,
                )
                draft.error?.let { Text(it, color = AppColors.danger, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = {
            TextButton(onClick = onSave, enabled = !draft.saving) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            Row {
                if (draft.hasSavedCredentials) {
                    TextButton(onClick = onClear, enabled = !draft.saving) { Text(stringResource(R.string.action_clear)) }
                }
                TextButton(onClick = onDismiss, enabled = !draft.saving) { Text(stringResource(R.string.action_cancel)) }
            }
        },
    )
}

/** Edits one source's [settings]; [initial] holds the stored values (missing keys use defaults). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceSettingsDialog(
    name: String,
    settings: List<SourceSetting>,
    initial: Map<String, String>,
    onDismiss: () -> Unit,
    onSave: (Map<String, String>) -> Unit,
) {
    var values by remember { mutableStateOf(initial) }
    fun valueOf(setting: SourceSetting): String = values[setting.key] ?: when (setting) {
        is SourceSetting.Toggle -> setting.default.toString()
        is SourceSetting.Choice -> setting.default
        is SourceSetting.MultiChoice -> setting.default.joinToString(",")
        is SourceSetting.Text -> setting.default
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.source_settings_title, name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (settings.isEmpty()) Text(stringResource(R.string.source_settings_none))
                settings.forEach { setting ->
                    when (setting) {
                        is SourceSetting.Toggle -> SwitchRow(
                            label = setting.title,
                            checked = valueOf(setting).toBoolean(),
                            onCheckedChange = { values = values + (setting.key to it.toString()) },
                        )
                        is SourceSetting.Choice -> {
                            Text(setting.title, color = AppColors.textSecondary, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                setting.options.forEach { (value, label) ->
                                    ChoiceChip(label = label, selected = valueOf(setting) == value, onClick = {
                                        values = values + (setting.key to value)
                                    })
                                }
                            }
                        }
                        is SourceSetting.Text -> {
                            Text(setting.title, color = AppColors.textSecondary, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
                            ServerTextField(
                                value = valueOf(setting),
                                onValueChange = { values = values + (setting.key to it) },
                                secret = setting.secret,
                            )
                        }
                        is SourceSetting.MultiChoice -> {
                            Text(
                                setting.title,
                                color = AppColors.textSecondary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Normal,
                                modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                            )
                            val chosen = valueOf(setting).split(',').filter { it.isNotBlank() }.toSet()
                            setting.options.forEach { (value, label) ->
                                CheckRow(label, value in chosen) { on ->
                                    val next = if (on) chosen + value else chosen - value
                                    // Keep the order of the options, never an empty choice.
                                    val ordered = setting.options.map { it.first }.filter { it in next }
                                    if (ordered.isNotEmpty()) values = values + (setting.key to ordered.joinToString(","))
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(values) }) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun languageBadge(language: String?): String {
    val key = languageGroupKey(language)
    return when (key) {
        "ru" -> "RU"
        "en" -> "EN"
        "multi" -> stringResource(R.string.sources_lang_badge_multi)
        else -> key.uppercase()
    }
}
