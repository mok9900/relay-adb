package kr.dot.relay

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kr.dot.relay.backup.*

@Composable internal fun sizeLabel(bytes:Long) = android.text.format.Formatter.formatFileSize(LocalContext.current,bytes)

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun AdbBrowser(model:BackupCenterModel,relay:RelayModel) {
    val vol=model.volume ?: return
    val dir=model.directory
    val rows=model.listing
    val rules=model.rules
    val enabled=!model.active && model.adb?.current==true
    var query by rememberSaveable(dir) { mutableStateOf("") }
    var hidden by rememberSaveable { mutableStateOf(false) }
    var sort by rememberSaveable { mutableIntStateOf(0) }
    var address by rememberSaveable(dir) { mutableStateOf(vol.absolute(dir)) }
    var editAddress by rememberSaveable(dir) { mutableStateOf(false) }
    var review by rememberSaveable { mutableStateOf(false) }
    val labels=listOf("이름순","최신순","크기순")
    val visible=remember(dir,rows,query,hidden,sort) {
        val filtered=rows.filter { (hidden || !it.name.startsWith(".")) && it.name.contains(query,true) }
        if(sort==0) filtered else filtered.sortedWith(compareBy<AdbNode>{!it.directory}.thenByDescending{ if(sort==1) it.modified else it.size })
    }
    fun open(path:String) { if(enabled) model.browse(relay,path) }
    val home=model.volumes.first().path.removePrefix("/")
    val shortcuts=listOf("최상위  /" to "") + model.volumes.map {
        (if(it.label=="Internal") "내부 저장소" else it.label) to it.path.removePrefix("/")
    } + listOf("DCIM","Download","Documents","Pictures","Android","Movies","Music").map { it to "$home/$it" }
    val shortcutPanel:@Composable (Boolean)->Unit={wide->
        @Composable fun shortcut(item:Pair<String,String>) {
            TextButton({open(item.second)},enabled=enabled && item.second!=dir) { Text(item.first) }
        }
        if(wide) Column(Modifier.width(156.dp).height(388.dp).verticalScroll(rememberScrollState())) {
            shortcuts.forEach { shortcut(it) }
        } else Row(Modifier.horizontalScroll(rememberScrollState())) { shortcuts.forEach { shortcut(it) } }
    }
    if(model.adb?.current!=true) Text("ADB 세션을 다시 확인하세요. 연결이 바뀌면 원본 기기를 다시 선택하세요.",color=MaterialTheme.colorScheme.error)
    Text("ADB  ·  ${model.adb?.target?.model}  ·  사용자 ${vol.user}",style=MaterialTheme.typography.labelLarge)
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        OutlinedButton({open(dir.substringBeforeLast('/',""))},enabled=enabled && dir.isNotEmpty()){ Text("↑ 상위 폴더") }
        TextButton({ open("") },enabled=enabled){Text("/")}
        var path=""
        dir.split('/').filter { it.isNotEmpty() }.forEach { segment->
            path=AdbSelection.child(path,segment)
            val target=path
            TextButton({open(target)},enabled=enabled){Text("$segment  ›")}
        }
    }
    TextButton({editAddress=!editAddress},enabled=enabled) {
        Text(vol.absolute(dir)+"   ·   경로 입력",style=MaterialTheme.typography.bodySmall)
    }
    if(editAddress) {
        val target=runCatching { vol.location(address) }.getOrNull()
        Row(verticalAlignment=Alignment.CenterVertically) {
            OutlinedTextField(address,{address=it},singleLine=true,isError=target==null,
                label={Text("폴더 절대 경로")},modifier=Modifier.weight(1f))
            TextButton({target?.let{open(it)}},enabled=enabled && target!=null){Text("이동")}
        }
        Text("상위 폴더가 열리지 않아도 정확한 하위 경로를 입력하면 ADB에서 읽을 수 있는지 확인합니다.",style=MaterialTheme.typography.bodySmall)
    }
    Row(verticalAlignment=Alignment.CenterVertically) {
        OutlinedTextField(query,{query=it},singleLine=true,label={Text("이 폴더 검색")},modifier=Modifier.weight(1f))
        TextButton({sort=(sort+1)%3}) { Text(labels[sort]) }
        TextButton({open(dir)},enabled=enabled) { Text("새로고침") }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
        Checkbox(hidden,{hidden=it});Text("숨김 표시")
        TextButton({model.markVisible(visible)},enabled=enabled && visible.isNotEmpty()){ Text("표시 항목 선택") }
        TextButton({ model.mark(dir,true) },enabled=enabled && vol.exportReason(dir)==null) { Text("이 폴더 전체") }
        TextButton({ model.mark(home,true) },enabled=enabled) { Text("내부 저장소 전체") }
        TextButton({ model.mark("",false) },enabled=enabled && rules.isNotEmpty()) { Text("선택 해제") }
    }
    val state=rememberLazyListState()
    LaunchedEffect(dir,query,sort) {state.scrollToItem(0)}
    Surface(shape=MaterialTheme.shapes.large,color=MaterialTheme.colorScheme.surfaceContainerLow) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(8.dp)) {
            val wide=maxWidth>=680.dp
            Column {
                if(!wide) shortcutPanel(false)
                Row {
                    if(wide) shortcutPanel(true)
                    LazyColumn(Modifier.weight(1f).height(388.dp),state=state) {
                        if(visible.isEmpty()) item {
                            Text(if(rows.isEmpty()) "빈 폴더입니다." else "표시할 항목이 없습니다. 검색과 숨김 설정을 확인하세요.",Modifier.padding(16.dp))
                        }
                        items(visible) { row ->
                            val path=AdbSelection.child(dir,row.name)
                            val valid=remember(path) { runCatching {vol.absolute(path)}.isSuccess }
                            val why=if(!valid) "지원하지 않는 경로" else vol.browseReason(path)
                            val blocked=why ?: vol.exportReason(path) ?: row.exclusion
                            val canPick=enabled && blocked==null
                            val enter=enabled && row.directory && why==null
                            val checked=AdbSelection.selected(path,rules)
                            val partial=row.directory && rules.keys.any { it.startsWith("$path/") }
                            val flag=when {blocked!=null->ToggleableState.Off; partial->ToggleableState.Indeterminate
                                checked->ToggleableState.On;else->ToggleableState.Off }
                            fun toggle(){ if(canPick) model.mark(path,!checked) }
                            Row(Modifier.fillMaxWidth().combinedClickable(enabled=canPick || enter,
                                onClick={ if(enter)open(path) else toggle() }, onLongClick={toggle()})
                                .padding(vertical=5.dp,horizontal=4.dp),verticalAlignment=Alignment.CenterVertically) {
                                TriStateCheckbox(flag,::toggle,enabled=canPick)
                                Column(Modifier.weight(1f)) {
                                    Text(row.name,maxLines=2,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleSmall)
                                    Text(blocked ?: if(row.directory) "폴더" else "약 "+sizeLabel(row.size),
                                        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if(row.directory) Text("›",Modifier.padding(horizontal=10.dp),style=MaterialTheme.typography.titleLarge)
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
    if(model.active)LinearProgressIndicator(Modifier.fillMaxWidth())
    Text("목록 ${visible.size} / ${rows.size}개 · 폴더를 눌러 열고 체크하거나 길게 눌러 선택하세요. 전체 선택은 검색과 무관하게 하위 항목을 포함합니다.",style=MaterialTheme.typography.bodySmall)
    if(rules.containsKey("")) Text("최상위 / 에서 읽기 가능한 지원 파일을 찾습니다. 앱 비공개 영역, 인증 자료, 가상 파일, 링크는 제외합니다. 오래 걸릴 수 있습니다.")
    TextButton({review=!review}) {Text("포함 ${rules.values.count { it }}개 · 제외 ${rules.values.count { !it }}개   "+if(review)"접기" else "선택 보기")}
    if(review) LazyColumn(Modifier.height(220.dp)) {
        items(rules.entries.toList()) { (path,include)->
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text((if(include)"포함   " else "제외   ")+"/$path",Modifier.weight(1f))
                TextButton({model.mark(path,!include)},enabled=enabled){Text(if(include)"빼기" else "포함")}
            }
        }
    }
}
