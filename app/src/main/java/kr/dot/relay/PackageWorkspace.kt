package kr.dot.relay

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.text.Collator
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private enum class AppFilter(val text: String) {
    ALL("설치됨"), SYSTEM("시스템"), USER("사용자 앱"), DISABLED("비활성"), ENABLED("활성"),
    REMOVED("제거됨"), UPDATED("업데이트된 시스템 앱")
}

private fun AppMetadata?.display(): String? = this?.launcherLabel ?: this?.label

@Composable private fun AppGlyph(resolver: AppMetadataResolver, d: Device?, user: Int?, p: PackageEntry,
    meta: AppMetadata?, config: String, epoch: Int, dp: Int, original: Boolean, enabled: Boolean) {
    if (!enabled) return
    val px = with(LocalDensity.current) { dp.dp.roundToPx().coerceIn(24, 192) }
    key(d, user, p.name, meta, config, epoch, dp, px, original) {
        val image by produceState<android.graphics.Bitmap?>(null) {
            if (d != null && user != null && meta != null) {
                value = resolver.icon(d.endpoint, user, p.name, meta, config, px, original, epoch)
            }
        }
        val bitmap = image
        if (bitmap != null) {
            val rendered = remember(bitmap) { bitmap.asImageBitmap() }
            Image(rendered, contentDescription = null, modifier = Modifier.size(dp.dp))
        } else {
            val ink = MaterialTheme.colorScheme.outline
            Canvas(Modifier.size(dp.dp)) {
                val s = size.width
                drawRect(ink.copy(alpha = .22f), Offset(.18f*s,.22f*s), Size(.64f*s,.56f*s))
                drawLine(ink, Offset(.18f*s,.44f*s), Offset(.82f*s,.44f*s), s*.055f)
                drawLine(ink, Offset(.5f*s,.22f*s), Offset(.5f*s,.44f*s), s*.05f)
            }
        }
    }
}

@Composable internal fun PackageWorkspace(model: RelayModel) {
    val d = model.device?.takeUnless { model.needsTrust }
    val user = model.packageUser
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val qualifier = config.locales.toLanguageTags() + ":" + config.densityDpi + ":" + config.uiMode
    val locale = config.locales[0] ?: Locale.getDefault()
    val resolver = remember(context.applicationContext) { AppMetadataResolver(context.applicationContext) }
    val prefs = remember(context.applicationContext) { context.getSharedPreferences("appearance", Context.MODE_PRIVATE) }
    var epoch by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) { epoch++ }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED); addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    var processedChange by remember(d) { mutableIntStateOf(if (user == null) -1 else epoch) }
    LaunchedEffect(d, epoch, model.busy, user) {
        if (d != null && !model.busy && processedChange != epoch) {
            processedChange = epoch
            model.refreshPackages()
        }
    }
    val packages = model.packages
    val installed = remember(packages) { packages.filter { it.installed }.map { it.name }.toSet() }
    val currentMetadata = key(d, user, qualifier, epoch, installed) {
        val metadata by produceState<Map<String, AppMetadata>>(emptyMap()) {
            if (d != null && user != null && installed.isNotEmpty()) {
                value = runCatching { resolver.resolve(d.endpoint, user, installed) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(emptyMap())
            }
        }
        metadata
    }
    PackagePanel(model, d, user, resolver, qualifier, epoch, currentMetadata, locale, prefs)
}

@Composable private fun PackagePanel(model: RelayModel, d: Device?, user: Int?, resolver: AppMetadataResolver,
    config: String, epoch: Int, metadata: Map<String, AppMetadata>, locale: Locale, prefs: android.content.SharedPreferences) {
    var query by rememberSaveable { mutableStateOf("") }
    var filters by remember { mutableStateOf(setOf(AppFilter.ALL)) }
    var users by remember { mutableStateOf(false) }
    var viewOptions by remember { mutableStateOf(false) }
    var grid by remember { mutableStateOf(prefs.getBoolean("package.grid", false)) }
    var showIcons by remember { mutableStateOf(prefs.getBoolean("package.icons", true)) }
    var original by remember { mutableStateOf(prefs.getBoolean("package.original", false)) }
    var iconDp by remember { mutableIntStateOf(prefs.getInt("package.iconDp", 42).coerceIn(32,56)) }
    var sort by rememberSaveable { mutableIntStateOf(0) }
    var selected by rememberSaveable(d?.endpoint?.toString(), user) { mutableStateOf<String?>(null) }
    var pending by remember(d, user, model.expert) { mutableStateOf<Pair<PackageEntry, PackageAction>?>(null) }
    var keep by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val current = model.packages.firstOrNull { it.name == selected }
    val all = model.packages
    val counts = remember(all) {
        listOf(all.count { it.installed }, all.count { it.installed && !it.system },
            all.count { it.installed && it.system }, all.count { it.installed && it.disabled }, all.count { !it.installed })
    }
    val entries = remember(all, metadata, query, filters, sort, locale) {
        val collator = Collator.getInstance(locale)
        val terms = query.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        all.filter { p ->
            val m = metadata[p.name]
            terms.all { t -> listOf(p.name, m?.label, m?.launcherLabel, m?.category).any { it?.contains(t, true) == true } } &&
                (if (AppFilter.REMOVED in filters) !p.installed else p.installed) &&
                (AppFilter.SYSTEM !in filters || p.system) && (AppFilter.USER !in filters || !p.system) &&
                (AppFilter.DISABLED !in filters || p.disabled) && (AppFilter.ENABLED !in filters || !p.disabled) &&
                (AppFilter.UPDATED !in filters || m?.updatedSystem == true)
        }.sortedWith(when (sort) {
            1 -> compareBy { it.name }
            2 -> compareByDescending<PackageEntry> { metadata[it.name]?.updatedAt ?: 0L }.thenBy { it.name }
            3 -> compareByDescending<PackageEntry> { metadata[it.name]?.installedAt ?: 0L }.thenBy { it.name }
            else -> Comparator { a, b ->
                val c = collator.compare(metadata[a.name].display() ?: a.name, metadata[b.name].display() ?: b.name)
                if (c == 0) a.name.compareTo(b.name) else c
            }
        })
    }
    fun copy(text: String) {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Relay ADB", text))
    }
    fun request(p: PackageEntry, action: PackageAction) { keep = false; pending = p to action }
    val detail: @Composable (PackageEntry) -> Unit = { p ->
        val m = metadata[p.name]
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(RelayDesign.pad),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AppGlyph(resolver,d,user,p,m,config,epoch,56,original,showIcons)
                Column(Modifier.weight(1f)) {
                    Text(m.display() ?: "앱 이름 확인 불가", style = MaterialTheme.typography.titleLarge)
                    SelectionContainer { Text(p.name, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                m.display()?.let { name -> TextButton({ copy(name) }) { Text("이름 복사") } }
                TextButton({ copy(p.name) }) { Text("패키지명 복사") }
            }
            Text("패키지 정보", style = MaterialTheme.typography.titleMedium)
            val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale)
            listOf(
                "대상 사용자" to (user?.toString() ?: "미확인"),
                "설치 상태" to stateLabel(p), "설치 유형" to if (p.system) "시스템" else "사용자 앱",
                "런처 이름" to (m?.launcherLabel ?: "조회 불가"),
                "앱 기본 이름" to (m?.label ?: "조회 불가"),
                "버전" to (m?.let { "${it.version ?: "—"} · ${it.code}" } ?: "조회 불가"),
                "카테고리" to (m?.category ?: "조회 불가"),
                "설치 출처" to (m?.installer ?: "조회 불가"),
                "설치 시각" to (m?.installedAt?.takeIf { it > 0 }?.let { date.format(Date(it)) } ?: "조회 불가"),
                "업데이트 시각" to (m?.updatedAt?.takeIf { it > 0 }?.let { date.format(Date(it)) } ?: "조회 불가")
            ).forEach { (label, value) ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(label, Modifier.width(94.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                }
            }
            HorizontalDivider()
            if (model.expert && d != null && user != null) {
                Text("Wireless ADB Shell", style = MaterialTheme.typography.labelLarge)
                if (p.installed) OutlinedButton({ request(p, PackageAction.TOGGLE) }, enabled = !model.busy) {
                    Text(if (p.disabled) "재활성화" else "비활성화")
                }
                if (p.installed) Button({ request(p, PackageAction.REMOVE) }, enabled = !model.busy,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError)) { Text("이 사용자에서 제거") }
                else Button({ request(p, PackageAction.RESTORE) }, enabled = !model.busy) { Text("이 사용자에 복원") }
            } else Text("일반 모드 · 읽기 전용", style = MaterialTheme.typography.labelMedium)
        }
    }
    // A confirmation must remain keyed to the live device, user, and current immutable row.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 720.dp
        val compactHeight = maxHeight < 420.dp
        BackHandler(!wide && current != null) { selected = null }
        if (!wide && current != null) Column {
            TextButton({ selected = null }) { Text("‹  앱 목록") }
            detail(current)
        } else Row(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxHeight().padding(RelayDesign.pad), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text("앱 관리자", style = MaterialTheme.typography.titleLarge)
                Text(d?.let { "${it.model} · 연결됨 · 사용자 ${user ?: it.user}" } ?: "연결된 기기가 없습니다.",
                    style = MaterialTheme.typography.bodySmall)
                if (!compactHeight) Text("설치 ${counts[0]} · 사용자 앱 ${counts[1]} · 시스템 ${counts[2]}\n비활성 ${counts[3]} · 제거됨 ${counts[4]}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilledTonalButton({ model.refreshPackages() }, enabled = d != null && !model.busy) { Text("새로고침") }
                    Box {
                        TextButton({ users = true }, enabled = !model.busy && model.packageUsers.isNotEmpty()) { Text("사용자") }
                        DropdownMenu(users, { users = false }) {
                            model.packageUsers.forEach { u -> DropdownMenuItem({ Text("Android 사용자 $u") },
                                { users = false; selected = null; model.refreshPackages(u) }) }
                        }
                    }
                    Box {
                        TextButton({ viewOptions = true }) { Text("보기") }
                        DropdownMenu(viewOptions, { viewOptions = false }) {
                            DropdownMenuItem({ Text(if (grid) "목록 보기" else "그리드 보기") }, {
                                grid = !grid; prefs.edit().putBoolean("package.grid", grid).apply()
                            })
                            DropdownMenuItem({ Text(if (showIcons) "아이콘 숨기기" else "아이콘 표시") }, {
                                showIcons = !showIcons; prefs.edit().putBoolean("package.icons", showIcons).apply()
                            })
                            DropdownMenuItem({ Text(if (original) "사용자 배지 적용" else "원본 아이콘") }, {
                                original = !original; prefs.edit().putBoolean("package.original", original).apply()
                            })
                            DropdownMenuItem({ Text("아이콘 크기: $iconDp dp") }, {
                                iconDp = when (iconDp) { 32 -> 42; 42 -> 56; else -> 32 }
                                prefs.edit().putInt("package.iconDp", iconDp).apply()
                            })
                            listOf("앱 이름순", "패키지명순", "최근 업데이트순", "최근 설치순").forEachIndexed { index, label ->
                                DropdownMenuItem({ Text(if (index == sort) "✓ $label" else label) }, { sort = index; viewOptions = false })
                            }
                        }
                    }
                }
                OutlinedTextField(query, { query = it.take(255) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("이름, 패키지명, 카테고리 검색") })
                Row(Modifier.horizontalScrollCompat(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    AppFilter.entries.forEach { f ->
                        FilterChip(f in filters, {
                            filters = when {
                                f == AppFilter.ALL -> setOf(f)
                                f == AppFilter.REMOVED -> if (f in filters) setOf(AppFilter.ALL) else setOf(f)
                                else -> {
                                    val exclusive = when (f) {
                                        AppFilter.SYSTEM -> AppFilter.USER
                                        AppFilter.USER -> AppFilter.SYSTEM
                                        AppFilter.DISABLED -> AppFilter.ENABLED
                                        AppFilter.ENABLED -> AppFilter.DISABLED
                                        else -> AppFilter.ALL
                                    }
                                    val rest = filters - AppFilter.ALL - AppFilter.REMOVED - exclusive
                                    (if (f in rest) rest - f else rest + f).ifEmpty { setOf(AppFilter.ALL) }
                                }
                            }
                        }, label = { Text(f.text) })
                    }
                }
                if (model.packageResult.isNotBlank()) TextButton({ result = true }) { Text("최근 작업 결과") }
                if (!compactHeight && all.isNotEmpty() && metadata.size < installedCount(all))
                    Text("확인 가능한 이름·아이콘만 표시합니다. ADB 목록은 유지됩니다.", style = MaterialTheme.typography.bodySmall)
                if (entries.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(if (model.busy) "목록을 읽고 있습니다…" else if (all.isEmpty()) "연결 후 목록을 새로고침하세요." else "조건에 맞는 앱이 없습니다.")
                } else {
                    val row: @Composable (PackageEntry) -> Unit = { p ->
                        val m = metadata[p.name]
                        Surface(Modifier.fillMaxWidth().clickable { selected = p.name },
                            color = if (p == current) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surface) {
                            Row(Modifier.padding(horizontal = 6.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                AppGlyph(resolver,d,user,p,m,config,epoch,iconDp,original,showIcons)
                                Column(Modifier.weight(1f)) {
                                    Text(m.display() ?: "앱 이름 확인 불가", maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.titleSmall)
                                    Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                                    Text("${if (p.system) "시스템" else "사용자 앱"} · ${stateLabel(p)}" +
                                        (m?.version?.let { " · $it" } ?: ""), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                        HorizontalDivider()
                    }
                    if (grid) LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) { items(entries, key = { it.name }) { row(it) } }
                    else LazyColumn(Modifier.weight(1f)) { items(entries, key = { it.name }) { row(it) } }
                }
            }
            if (wide) {
                VerticalDivider()
                Box(Modifier.weight(.84f).fillMaxHeight(), contentAlignment = Alignment.TopStart) {
                    if (current == null) Text("앱을 선택하면 여기에 상세 정보가 표시됩니다.", Modifier.padding(16.dp))
                    else detail(current)
                }
            }
        }
    }

    val request = pending
    if (request != null && d != null && user != null) {
        val (p, action) = request
        val m = metadata[p.name]
        val retainData = action == PackageAction.REMOVE && keep
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(when (action) {
                PackageAction.REMOVE -> "선택한 사용자에서 제거"
                PackageAction.RESTORE -> "기존 시스템 패키지 복원"
                PackageAction.TOGGLE -> "활성 상태 변경"
            }) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        AppGlyph(resolver,d,user,p,m,config,epoch,42,original,showIcons)
                        Column(Modifier.weight(1f)) {
                            Text(m.display() ?: "앱 이름 확인 불가", style = MaterialTheme.typography.titleMedium)
                            Text(p.name, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Text("${d.model} · ${d.endpoint} · Android 사용자 $user\nWireless ADB Shell · 전문가 모드")
                    SelectionContainer { Text(PackageLifecycle.command(user, p.name, action, retainData, p.disabled), fontFamily = FontFamily.Monospace) }
                    if (action == PackageAction.REMOVE) {
                        Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(keep, { keep = it }); Text("데이터 보존 요청") }
                        Text(if (p.system) "시스템 APK는 유지됩니다. 권한이 허용되면 사용자에서 복원할 수 있습니다." else
                            "일반 앱은 APK를 다시 설치해야 할 수 있습니다.")
                    }
                    Text("핵심 앱을 변경하면 화면, 입력 또는 연결이 끊길 수 있습니다. 데이터 복구를 보장하지 않습니다.")
                }
            },
            confirmButton = { Button({
                pending = null; model.managePackage(d, user, p, action, retainData)
            }, enabled = model.expert && !model.busy && p in model.packages) { Text("확인 후 실행") } },
            dismissButton = { TextButton({ pending = null }) { Text("취소") } }
        )
    }
    if (result && model.packageResult.isNotBlank()) AlertDialog(
        onDismissRequest = { result = false }, title = { Text("작업 결과") },
        text = { SelectionContainer { Text(model.packageResult, Modifier.verticalScroll(rememberScrollState())) } },
        confirmButton = { TextButton({ result = false }) { Text("닫기") } }
    )
}

@Composable private fun Modifier.horizontalScrollCompat(): Modifier =
    horizontalScroll(rememberScrollState())

private fun installedCount(packages: List<PackageEntry>) = packages.count { it.installed }
private fun stateLabel(p: PackageEntry) = if (!p.installed) "사용자에서 제거됨" else if (p.disabled) "비활성" else "활성"
