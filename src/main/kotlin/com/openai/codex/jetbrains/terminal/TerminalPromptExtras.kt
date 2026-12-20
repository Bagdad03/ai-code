package com.openai.codex.jetbrains.terminal

import javax.swing.JComponent

internal data class TerminalPromptExtras(val selection: JComponent? = null, val nextPrompt: JComponent? = null)
