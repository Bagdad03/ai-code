package com.openai.codex.jetbrains.bridge

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe

internal object GitLabCredentials {
    fun token(host: String): String? = PasswordSafe.instance.getPassword(attributes(host))

    fun store(host: String, token: String?) {
        PasswordSafe.instance.setPassword(attributes(host), token)
    }

    private fun attributes(host: String) = CredentialAttributes(generateServiceName("AI Code GitLab", host))
}
