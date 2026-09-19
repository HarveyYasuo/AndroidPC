package com.harvey.pcruntimeparaandroid.ui.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SportsEsports
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.ui.graphics.vector.ImageVector

enum class LauncherDestination(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
) {
    HOME("home", "Inicio", Icons.Filled.Home, Icons.Outlined.Home),
    LIBRARY("library", "Biblioteca", Icons.Filled.SportsEsports, Icons.Outlined.SportsEsports),
    FILES("files", "Archivos", Icons.Filled.Folder, Icons.Outlined.Folder),
    CONFIG("config", "Configuración", Icons.Filled.Tune, Icons.Outlined.Tune),
    ENGINES("engines", "Motores", Icons.Filled.Download, Icons.Outlined.Download),
    SETTINGS("settings", "Ajustes", Icons.Filled.Settings, Icons.Outlined.Settings),
}