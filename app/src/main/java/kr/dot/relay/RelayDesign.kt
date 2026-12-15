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

@Composable internal fun RelayNavGlyph(page: Int) {
    val ink = LocalContentColor.current
    androidx.compose.foundation.Canvas(Modifier.size(22.dp)) {
        val f = size.width / 24f
        val w = 1.65f * f
        fun point(x: Float, y: Float) = androidx.compose.ui.geometry.Offset(x * f, y * f)
        fun line(x: Float, y: Float, xx: Float, yy: Float) = drawLine(ink,point(x,y),point(xx,yy),w,
            cap = androidx.compose.ui.graphics.StrokeCap.Round)
        fun box(x: Float,y: Float, width: Float,height: Float) =
            drawRoundRect(ink,point(x,y),androidx.compose.ui.geometry.Size(width*f,height*f),
                androidx.compose.ui.geometry.CornerRadius(1.8f*f),style=androidx.compose.ui.graphics.drawscope.Stroke(w))
        when (page) {
            0 -> { box(5f,3f,14f,18f); line(10f,17f,14f,17f) }
            1 -> { box(3f,8f,11f,8f); box(10f,4f,11f,8f) }
            2 -> { box(4f,4f,6f,6f); box(14f,4f,6f,6f); box(4f,14f,6f,6f); box(14f,14f,6f,6f) }
            3 -> { box(3f,4f,18f,16f); line(7f,9f,10f,12f); line(10f,12f,7f,15f); line(13f,15f,17f,15f) }
            4 -> { box(5f,3f,14f,18f); for(y in listOf(8f,12f,16f)) line(8f,y,16f,y) }
            5 -> { line(12f,4f,12f,16f); line(7f,11f,12f,16f); line(12f,16f,17f,11f); line(5f,20f,19f,20f) }
            else -> {
                for (y in listOf(6f,12f,18f)) line(4f,y,20f,y)
                drawCircle(ink,2.2f*f,point(8f,6f)); drawCircle(ink,2.2f*f,point(15f,12f))
                drawCircle(ink,2.2f*f,point(10f,18f))
            }
        }
    }
}
