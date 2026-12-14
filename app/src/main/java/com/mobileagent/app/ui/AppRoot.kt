package com.mobileagent.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

/** Bottom tabs. Library and Settings each hold a row of sub-tabs. */
enum class Tab(val label: String, val icon: ImageVector) {
    CHAT("Chat", Icons.Outlined.ChatBubbleOutline),
    IMAGE("Image", Icons.Outlined.Image),
    VIDEO("Video", Icons.Outlined.Movie),
    LIBRARY("Library", Icons.Outlined.PhotoLibrary),
    SETTINGS("Settings", Icons.Outlined.Tune),
}

/** Places a screen can ask to go to. */
enum class Screen { CHAT, IMAGE, VIDEO, MEDIA, FILES, SETTINGS, MCP, SKILLS }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppRoot() {
    var tab by rememberSaveable { mutableStateOf(Tab.CHAT) }
    var librarySub by rememberSaveable { mutableStateOf(0) }
    var settingsSub by rememberSaveable { mutableStateOf(0) }

    val open: (Screen) -> Unit = { s ->
        when (s) {
            Screen.CHAT -> tab = Tab.CHAT
            Screen.IMAGE -> tab = Tab.IMAGE
            Screen.VIDEO -> tab = Tab.VIDEO
            Screen.MEDIA -> { tab = Tab.LIBRARY; librarySub = 0 }
            Screen.FILES -> { tab = Tab.LIBRARY; librarySub = 1 }
            Screen.SETTINGS -> { tab = Tab.SETTINGS; settingsSub = 0 }
            Screen.MCP -> { tab = Tab.SETTINGS; settingsSub = 1 }
            Screen.SKILLS -> { tab = Tab.SETTINGS; settingsSub = 2 }
        }
    }
    BackHandler(enabled = tab != Tab.CHAT) { tab = Tab.CHAT }

    LabBackground {
        Scaffold(
            containerColor = Color.Transparent,
            bottomBar = {
                // the keyboard covers the tabs anyway; hiding them keeps the chat input right above it
                if (!WindowInsets.isImeVisible) TabBar(tab) { tab = it }
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                when (tab) {
                    Tab.CHAT -> ChatScreen(onOpen = open)
                    Tab.IMAGE -> ImageScreen(onOpen = open)
                    Tab.VIDEO -> VideoScreen(onOpen = open)
                    Tab.LIBRARY -> SubTabbed(listOf("Media", "Files"), librarySub, { librarySub = it }) { i ->
                        if (i == 0) MediaScreen(onOpen = open)
                        else FilesScreen(onBack = null, onAskAgent = { tab = Tab.CHAT })
                    }
                    Tab.SETTINGS -> SubTabbed(listOf("General", "MCP servers", "Skills"), settingsSub, { settingsSub = it }) { i ->
                        when (i) {
                            0 -> SettingsScreen(onBack = null)
                            1 -> McpScreen(onBack = null)
                            else -> SkillsScreen(onBack = null)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TabBar(current: Tab, onPick: (Tab) -> Unit) {
    Column {
        HorizontalDivider(color = AgentColors.Hairline)
        NavigationBar(containerColor = AgentColors.Page.copy(alpha = 0.92f), tonalElevation = 0.dp) {
            val colors = NavigationBarItemDefaults.colors(
                selectedIconColor = AgentColors.Accent,
                selectedTextColor = AgentColors.Text,
                indicatorColor = AgentColors.Accent.copy(alpha = 0.14f),
                unselectedIconColor = AgentColors.Muted,
                unselectedTextColor = AgentColors.Muted,
            )
            for (t in Tab.entries) {
                NavigationBarItem(
                    selected = t == current,
                    onClick = { onPick(t) },
                    icon = { Icon(t.icon, contentDescription = null) },
                    label = { Text(t.label, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false) },
                    colors = colors,
                )
            }
        }
    }
}

/** A row of sub-tabs above a tab's screens. The screen below keeps its own top bar. */
@Composable
private fun SubTabbed(labels: List<String>, selected: Int, onSelect: (Int) -> Unit, content: @Composable (Int) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().horizontalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            labels.forEachIndexed { i, label -> Pill(label, i == selected) { onSelect(i) } }
        }
        Box(Modifier.weight(1f).consumeWindowInsets(WindowInsets.statusBars)) { content(selected) }
    }
}

/** A selectable chip: sub-tabs, model and aspect-ratio pickers. */
@Composable
fun Pill(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        color = if (selected) AgentColors.Text else AgentColors.Text2,
        modifier = Modifier
            .background(if (selected) AgentColors.Accent.copy(alpha = 0.16f) else AgentColors.Card.copy(alpha = 0.7f), ControlShape)
            .border(1.dp, if (selected) AgentColors.Accent.copy(alpha = 0.6f) else AgentColors.Hairline, ControlShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}
