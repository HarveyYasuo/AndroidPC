package com.harvey.pcruntimeparaandroid.ui

import android.os.StatFs
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Storefront
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harvey.pcruntimeparaandroid.BuildConfig
import com.harvey.pcruntimeparaandroid.ui.common.formatBytes
import com.harvey.pcruntimeparaandroid.ui.theme.TgColors
import com.harvey.pcruntimeparaandroid.ui.theme.liquidGlass

/** Pestaña Perfil: identidad de la app, almacenamiento y enlaces. */
@Composable
fun ProfileScreen() {
    val context = LocalContext.current
    val storage = remember {
        runCatching {
            val sf = StatFs(context.filesDir.path)
            val free = sf.availableBytes
            val total = sf.totalBytes
            (total - free) to free
        }.getOrDefault(0L to 0L)
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 8.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .liquidGlass(shape = RoundedCornerShape(24.dp), fillAlpha = 0.48f)
                .padding(vertical = 22.dp, horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            TgAvatar(size = 92)
            Spacer(Modifier.height(14.dp))
            Text("AndroidPC", color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(2.dp))
            Text(
                "Versión ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                color = TgColors.Secondary,
                fontSize = 14.sp,
            )
        }
        Spacer(Modifier.height(6.dp))
        ProfileRow(Icons.Rounded.FolderOpen, "Almacenamiento", "${formatBytes(storage.first)} usados · ${formatBytes(storage.second)} libres") {}
        ProfileRow(Icons.Rounded.Code, "Repositorio en GitHub", "HarveyYasuo/AndroidPC") {
            openExternal(context, "https://github.com/HarveyYasuo/AndroidPC")
        }
        ProfileRow(Icons.Rounded.Storefront, "Biblioteca de juegos (Play)", "com.harvey.gamespc") {
            openExternal(context, "https://play.google.com/store/apps/details?id=com.harvey.gamespc")
        }
        ProfileRow(Icons.Rounded.Info, "Acerca de", "AndroidPC · Wine + Box64 + DXVK") {}
    }
}

@Composable
private fun ProfileRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    TgRow(icon = icon, title = title, subtitle = subtitle, onClick = onClick)
}
