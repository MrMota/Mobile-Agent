package com.mobileagent.app.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.app.AgentApp
import com.mobileagent.app.skills.Skill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val NEW_SKILL_TEMPLATE = """---
name: my-new-skill
description: Use when the user asks to ... (one sentence describing WHEN to use this skill)
---

# My new skill

1. First step (exact commands in code blocks)
2. Second step
3. How to check it worked
"""

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkillsScreen(onBack: (() -> Unit)? = null) {
    val app = AgentApp.instance
    val manager = app.skills
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val skills by manager.skills.collectAsStateWithLifecycle()

    // null = list; "" = new skill; otherwise the folder path being edited
    var editingDir by remember { mutableStateOf<String?>(null) }
    var editorText by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf<Skill?>(null) }

    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { manager.refresh() } }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val msg = withContext(Dispatchers.IO) {
                    try {
                        "Imported: " + manager.importUri(uri).joinToString()
                    } catch (e: Exception) {
                        "Import failed: ${e.message}"
                    }
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    val editing = editingDir
    if (editing != null) {
        BackHandler { editingDir = null }
        SkillEditor(
            isNew = editing.isEmpty(),
            text = editorText,
            onText = { editorText = it },
            onCancel = { editingDir = null },
            onSave = {
                scope.launch {
                    val msg = withContext(Dispatchers.IO) {
                        try {
                            val name = manager.saveRaw(editorText, if (editing.isEmpty()) null else File(editing))
                            "Saved $name"
                        } catch (e: Exception) {
                            "Save failed: ${e.message}"
                        }
                    }
                    Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                    if (msg.startsWith("Saved")) editingDir = null
                }
            },
        )
        return
    }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                title = { Text("Skills", style = MaterialTheme.typography.titleMedium) },
                navigationIcon = { if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = { importer.launch(arrayOf("*/*")) }) { Icon(Icons.Outlined.FileUpload, "Import skill (.md or .zip)", tint = AgentColors.Text2) }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { editorText = NEW_SKILL_TEMPLATE; editingDir = "" },
                shape = CardShape,
                containerColor = AgentColors.Text,
                contentColor = AgentColors.Page,
                icon = { Icon(Icons.Outlined.Add, null, modifier = Modifier.size(18.dp)) },
                text = { Text("New skill") },
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Text(
                    "Instruction packs the agent loads when a task matches. Write one here, import a .md or .zip, or ask the agent to create a skill for something it just did",
                    style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted,
                )
            }
            if (skills.isEmpty()) {
                item { Text("No skills yet", color = AgentColors.Muted) }
            }
            items(skills, key = { it.dir.absolutePath }) { skill ->
                Surface(
                    color = AgentColors.Card,
                    shape = CardShape,
                    modifier = Modifier.fillMaxWidth().border(1.dp, AgentColors.Hairline, CardShape).clickable {
                        scope.launch {
                            editorText = withContext(Dispatchers.IO) { manager.readRaw(skill) }
                            editingDir = skill.dir.absolutePath
                        }
                    },
                ) {
                    Row(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Extension, null, tint = if (skill.enabled) AgentColors.Text2 else AgentColors.Muted, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(skill.name, style = CodeStyle, color = if (skill.enabled) AgentColors.Text else AgentColors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (skill.bundled) {
                                    Spacer(Modifier.width(8.dp))
                                    Text("built-in", style = MetaStyle)
                                }
                            }
                            Text(skill.description, style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                        }
                        Switch(
                            checked = skill.enabled,
                            onCheckedChange = { on -> scope.launch(Dispatchers.IO) { manager.setEnabled(skill, on) } },
                            colors = SwitchDefaults.colors(checkedTrackColor = AgentColors.Text, checkedThumbColor = AgentColors.Page),
                        )
                        IconButton(onClick = { confirmDelete = skill }) { Icon(Icons.Outlined.Delete, "Delete skill", tint = AgentColors.Muted, modifier = Modifier.size(18.dp)) }
                    }
                }
            }
            item { Spacer(Modifier.width(80.dp).padding(bottom = 80.dp)) }
        }
    }

    confirmDelete?.let { skill ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete ${skill.name}?", style = MaterialTheme.typography.titleLarge) },
            containerColor = AgentColors.Card,
            shape = PanelShape,
            text = { Text(if (skill.bundled) "Built-in skills come back with their default text the next time the app starts." else "The skill folder is removed.") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch(Dispatchers.IO) { manager.delete(skill) }
                    confirmDelete = null
                }) { Text("Delete", color = AgentColors.Negative) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SkillEditor(isNew: Boolean, text: String, onText: (String) -> Unit, onCancel: () -> Unit, onSave: () -> Unit) {
    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                title = { Text(if (isNew) "New skill" else "Edit skill", style = MaterialTheme.typography.titleMedium) },
                navigationIcon = { IconButton(onClick = onCancel) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
                actions = { IconButton(onClick = onSave) { Icon(Icons.Outlined.Save, "Save") } },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding().padding(12.dp)) {
            Text(
                "Keep the front matter between the --- lines: name, and a description of when to use the skill",
                style = MaterialTheme.typography.bodySmall, color = AgentColors.Muted, modifier = Modifier.padding(bottom = 8.dp),
            )
            OutlinedTextField(
                value = text,
                onValueChange = onText,
                textStyle = CodeStyle.copy(color = AgentColors.Text),
                shape = ControlShape,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
}
