package cn.newsanalysis.brief

import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

internal val gold = Color(0xfffcd535)
internal val masthead = Color(0xff181a20)

@Composable
internal fun actionColors() = ButtonDefaults.buttonColors(
    containerColor = gold, contentColor = masthead,
    disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
    disabledContentColor = muted
)

@Composable
internal fun BriefMark(modifier: Modifier) {
    Image(painterResource(R.drawable.ic_brief), contentDescription = null, modifier = modifier)
}

private val Day = lightColorScheme(
    background = Color(0xfff8f9fa), onBackground = Color(0xff181a20),
    surface = Color.White, onSurface = Color(0xff181a20),
    surfaceVariant = Color(0xffeeeff1), onSurfaceVariant = Color(0xff58616f),
    primary = Color(0xff23272f), onPrimary = Color.White,
    primaryContainer = Color(0xfffff7d6), onPrimaryContainer = Color(0xff382f10),
    secondary = Color(0xff007455), onSecondary = Color.White,
    secondaryContainer = Color(0xfffff4bf), onSecondaryContainer = Color(0xff382f10),
    tertiary = Color(0xff88450a), tertiaryContainer = Color(0xffffefd2),
    onTertiaryContainer = Color(0xff683306), outline = Color(0xff757a84),
    outlineVariant = Color(0xffe6e8eb), surfaceTint = Color(0xff23272f),
    surfaceContainerHigh = Color(0xfffafafa), surfaceContainer = Color(0xfff2f3f4)
)

private val Night = darkColorScheme(
    background = Color(0xff101114), onBackground = Color(0xffeaecef),
    surface = Color(0xff181a20), onSurface = Color(0xffeaecef),
    surfaceVariant = Color(0xff2b2f36), onSurfaceVariant = Color(0xffa6aeba),
    primary = Color(0xfffcd535), onPrimary = Color(0xff181a20),
    primaryContainer = Color(0xff302a18), onPrimaryContainer = Color(0xffffe991),
    secondary = Color(0xff32d69a), onSecondary = Color(0xff063427),
    secondaryContainer = Color(0xff38321e), onSecondaryContainer = Color(0xffffe991),
    tertiary = Color(0xffffb566), tertiaryContainer = Color(0xff402810),
    onTertiaryContainer = Color(0xffffd79f), outline = Color(0xff8a929e),
    outlineVariant = Color(0xff30343b), surfaceTint = Color(0xfffcd535),
    surfaceContainerHigh = Color(0xff25282e), surfaceContainer = Color(0xff1f2229)
)

internal val muted: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
internal val accent: Color @Composable get() = MaterialTheme.colorScheme.primary
internal val warning: Color @Composable get() = MaterialTheme.colorScheme.tertiary

private val BriefType = Typography().run {
    copy(
        headlineLarge = headlineLarge.copy(letterSpacing = 0.6.sp, fontSize = 28.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold),
        titleLarge = titleLarge.copy(fontSize = 21.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold),
        titleMedium = titleMedium.copy(fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = 0.sp, fontWeight = FontWeight.SemiBold),
        bodyLarge = bodyLarge.copy(lineHeight = 25.sp, letterSpacing = 0.sp),
        bodySmall = bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp, letterSpacing = 0.sp),
        labelLarge = labelLarge.copy(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium)
    )
}

@Composable
internal fun BriefTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Night else Day,
        typography = BriefType, shapes = Shapes(small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(12.dp)),
        content = content)
}
