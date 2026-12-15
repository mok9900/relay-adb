package kr.dot.relay

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

internal object RelayDesign {
    val pad = 16.dp
    val gap = 8.dp
    val icon = 42.dp
    val panel = RoundedCornerShape(12.dp)
    val warning = Color(0xffaa701e)
}
internal enum class RelayTheme(val title: String) {
    SYSTEM("시스템"), LIGHT("라이트"), DARK("다크"), BLACK("AMOLED"), DYNAMIC("동적 색상")
}

@Composable internal fun RelayPalette(mode: RelayTheme, content: @Composable () -> Unit) {
    val systemDark = isSystemInDarkTheme()
    val dark = mode == RelayTheme.DARK || mode == RelayTheme.BLACK ||
        (mode in listOf(RelayTheme.SYSTEM, RelayTheme.DYNAMIC) && systemDark)
    val context = LocalContext.current
    val scheme = when {
        mode == RelayTheme.DYNAMIC && Build.VERSION.SDK_INT >= 31 ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme(
            primary = Color(0xff83e0bc), onPrimary = Color(0xff04382a), secondary = Color(0xffa2cfc2),
            background = if (mode == RelayTheme.BLACK) Color.Black else Color(0xff10171a),
            surface = if (mode == RelayTheme.BLACK) Color.Black else Color(0xff10171a),
            surfaceContainer = Color(0xff1b272a), onSurface = Color(0xffe9eff2),
            onSurfaceVariant = Color(0xffb9c9cc), outline = Color(0xff819393),
            outlineVariant = Color(0xff3e5151))
        else -> lightColorScheme(primary = Color(0xff00634d), onPrimary = Color.White,
            secondary = Color(0xff42635a), background = Color(0xfff8fbfa), surface = Color(0xfff8fbfa),
            surfaceContainer = Color(0xffe8f1ef), onSurface = Color(0xff172221),
            onSurfaceVariant = Color(0xff405351), outline = Color(0xff607572),
            outlineVariant = Color(0xffc3d4d1))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable internal fun RelayTag(text: String, active: Boolean = false) {
    Surface(color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        contentColor = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        shape = RoundedCornerShape(6.dp)) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}
