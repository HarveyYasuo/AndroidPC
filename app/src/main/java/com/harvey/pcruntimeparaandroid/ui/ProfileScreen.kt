package com.harvey.pcruntimeparaandroid.ui

import android.os.StatFs
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Shop
import androidx.compose.material3.Icon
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

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            TgAvatar(size = 96)
            Spacer(Modifier.height(14.dp))
            Text("AndroidPC", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Text(
                "Versión ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                color = TgColors.Secondary,
                fontSize = 15.sp,
            )
        }
        ProfileRow(Icons.Filled.FolderOpen, "Almacenamiento", "${formatBytes(storage.first)} usados · ${formatBytes(storage.second)} libres") {}
        ProfileRow(Icons.Filled.Code, "Repositorio en GitHub", "HarveyYasuo/AndroidPC") {
            openExternal(context, "https://github.com/HarveyYasuo/AndroidPC")
        }
        ProfileRow(Icons.Filled.Shop, "Biblioteca de juegos (Play)", "com.harvey.gamespc") {
            openExternal(context, "https://play.google.com/store/apps/details?id=com.harvey.gamespc")
        }
        ProfileRow(Icons.Filled.Info, "Acerca de", "AndroidPC · Wine + Box64 + DXVK") {}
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
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = 58.dp)
            .height(1.dp)
            .background(TgColors.Divider),
    )
}
