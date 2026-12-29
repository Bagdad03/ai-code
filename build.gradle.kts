// Modified for AI Code from Codex CLI Companion by lawlielt.

import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.jetbrains.intellij.platform.gradle.tasks.PatchPluginXmlTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.intellij.platform)
}

group = "dev.codexreview.cli"
version = providers.gradleProperty("pluginVersion").get()
val reviewIdePath = providers.gradleProperty("reviewIdePath")
require(providers.gradleProperty("aiCodeDistribution").getOrElse("full") == "full") {
    "Use codexComposerPlatform=windows-x86_64 to build the Windows System Codex package"
}
val composerDir = providers.gradleProperty("codexComposerDir").orNull?.let { file(it) }
val composerPlatform = providers.gradleProperty("codexComposerPlatform")
    .getOrElse("windows-linux")
val windowsSystemCodex = composerPlatform == "windows-x86_64"
val releaseTarget = providers.gradleProperty("aiCodeReleaseTarget").getOrElse("zip")
require(releaseTarget == "zip" || releaseTarget == "marketplace") {
    "Set aiCodeReleaseTarget to zip or marketplace"
}
val marketplaceRelease = releaseTarget == "marketplace"
if (marketplaceRelease) {
    require(windowsSystemCodex) { "Marketplace releases require codexComposerPlatform=windows-x86_64" }
    require(Regex("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)").matches(project.version.toString())) {
        "Marketplace releases require a three-part pluginVersion"
    }
    layout.buildDirectory.set(layout.projectDirectory.dir("build/marketplace"))
}
val windowsComposerFiles = listOf("windows-x86_64/codex.exe", "windows-x86_64/codex-code-mode-host.exe")
val composerClients = when (composerPlatform) {
    "windows-linux" -> windowsComposerFiles + "linux-x86_64/codex"
    "windows-x86_64" -> emptyList()
    "linux-x86_64" -> listOf("linux-x86_64/codex")
    "mac-arm64" -> listOf("mac-arm64/codex")
    else -> error("Unknown codexComposerPlatform '$composerPlatform'")
}
val marketplaceOs = when (composerPlatform) {
    "windows-x86_64" -> "windows"
    "linux-x86_64" -> "linux"
    else -> null
}
val marketplaceDependencies = marketplaceOs?.let {
    listOf("com.intellij.modules.os.$it", "com.intellij.modules.arch.x86_64")
}.orEmpty()

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.pdfbox)

    intellijPlatform {
        val localIde = reviewIdePath.orNull
        if (localIde != null) {
            local(localIde)
        } else {
            intellijIdea(libs.versions.intellij.platform.ide)
        }
        bundledPlugin("org.jetbrains.plugins.terminal")
        bundledPlugin("com.intellij.java")
        bundledModule("intellij.libraries.jsoup")
        bundledModule("intellij.platform.vcs.impl")
        pluginVerifier()
    }

    testImplementation(libs.junit)
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

if (!marketplaceRelease) {
    sourceSets.named("main") {
        java.srcDir("src/localZipUpdate/java")
    }
}

kotlin {
    sourceSets.named("main") {
        kotlin.srcDir("src/full/kotlin")
        if (!marketplaceRelease) kotlin.srcDir("src/localZipUpdate/kotlin")
    }
    sourceSets.named("test") {
        kotlin.srcDir("src/full/test")
    }
    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
        languageVersion = KotlinVersion.KOTLIN_2_2
        apiVersion = KotlinVersion.KOTLIN_2_2
    }
}

intellijPlatform {
    buildSearchableOptions = marketplaceOs == null

    pluginConfiguration {
        name = "AI Code"
        version = if (marketplaceRelease || marketplaceOs == null) {
            project.version.toString()
        } else {
            "${project.version}-$composerPlatform"
        }
        if (windowsSystemCodex && project.version.toString() == "0.1.38") {
            val updateInstructions = if (marketplaceRelease) {
                "Install AI Code updates through <strong>Settings &gt; Plugins</strong>."
            } else {
                "Close all AI Code tabs and choose <strong>Tools &gt; Update AI Code from ZIP...</strong> to update from 0.1.37."
            }
            changeNotes = """
                <ul>
                  <li>Switch modes during a response with <strong>Shift+Tab</strong> or the footer menu. AI Code keeps the conversation and no longer sends a chat message to request the switch.</li>
                  <li>When permissions change, AI Code interrupts the response and continues with the new permissions. If an operation may be unfinished, check the result and send a message to continue.</li>
                  <li>Native reviews and context compaction finish before the new mode takes effect.</li>
                  <li>$updateInstructions</li>
                </ul>
            """.trimIndent()
        } else if (marketplaceRelease && project.version.toString() == "0.1.32") {
            changeNotes = """
                <p>First JetBrains Marketplace release for IntelliJ IDEA 2026.2 and 2026.3 on Windows x64.</p>
                <ul>
                  <li>Install and update AI Code through <strong>Settings &gt; Plugins</strong>.</li>
                  <li>Opt in to check sign-in status and show available email addresses for both Codex profiles. A separate setting controls whether the selected account's email appears in the current terminal tab.</li>
                  <li>Run <code>/review</code> in the chosen Git root. Saved conversations are scoped to the project or the explicitly selected external Git root.</li>
                  <li>Applying or rolling back a Java class rename preserves the active editor and split panes. Rollback preserves a file independently created at the destination.</li>
                  <li>Improved startup when the Codex terminal client is slow to connect.</li>
                </ul>
            """.trimIndent()
        } else if (marketplaceRelease && project.version.toString() == "0.1.35") {
            changeNotes = """
                <ul>
                  <li>Choose <strong>Plan</strong> or <strong>Manual</strong> during a response to guide Codex without interrupting the request. The selected mode's permissions apply to the next request.</li>
                  <li>Confirm GitLab read access when AI Code first connects to a GitLab host for your project and Codex profile.</li>
                  <li>Review the tabs using your System Codex installation across IDEA windows before updating it through npm. Tabs with unsent drafts stay open.</li>
                </ul>
            """.trimIndent()
        } else if (marketplaceRelease && project.version.toString() == "0.1.37") {
            changeNotes = """
                <ul>
                  <li>The terminal footer shows the model, reasoning effort, context usage, session name and Fast mode when active.</li>
                  <li>Stage selected code in the terminal while Codex is responding. Press Enter to send it.</li>
                  <li>Codex and npm discovery now respect quoted Windows PATH entries containing spaces or semicolons.</li>
                  <li>Install AI Code updates through <strong>Settings &gt; Plugins</strong>.</li>
                </ul>
            """.trimIndent()
        } else if (windowsSystemCodex && !marketplaceRelease && project.version.toString() == "0.1.37") {
            changeNotes = """
                <ul>
                  <li>Updating from 0.1.36? Use <strong>Settings &gt; Plugins &gt; Install Plugin from Disk</strong>. Restart IDEA if prompted.</li>
                  <li>The terminal footer shows the model, reasoning effort, context usage, session name and Fast mode when active.</li>
                  <li>Stage selected code in the terminal while Codex is responding. Press Enter to send it.</li>
                  <li>For subsequent GitHub releases, close all AI Code tabs and choose <strong>Tools &gt; Update AI Code from ZIP...</strong>. AI Code attempts to restore the previous version if activation fails.</li>
                  <li>Codex and npm discovery now respect quoted Windows PATH entries containing spaces or semicolons.</li>
                </ul>
            """.trimIndent()
        }

        vendor {
            name.set(providers.gradleProperty("pluginVendorName").orElse("AI Code contributors"))
            email.set(providers.gradleProperty("pluginVendorEmail"))
            url.set(providers.gradleProperty("pluginVendorUrl"))
        }

        ideaVersion {
            sinceBuild = "262"
            untilBuild = "263.*"
        }
    }

    pluginVerification {
        ides {
            current()
        }
    }
}

tasks {
    named<PatchPluginXmlTask>("patchPluginXml") {
        inputs.property("aiCodeMarketplaceDependencies", marketplaceDependencies)
        inputs.property("aiCodeWindowsSystemCodex", windowsSystemCodex)
        inputs.property("aiCodeMarketplaceRelease", marketplaceRelease)
        if (marketplaceDependencies.isNotEmpty()) {
            doLast {
                val descriptor = outputFile.get().asFile
                val document = DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder().parse(descriptor)
                val root = document.documentElement
                if (windowsSystemCodex) {
                    val description = root.getElementsByTagName("description").item(0)
                    description.textContent = description.textContent.replace(
                        "Includes Codex CLI 0.172.0 and requires the IntelliJ Terminal plugin.",
                        "Requires an installed Codex CLI and the IntelliJ Terminal plugin. " +
                            "Profiles requiring managed HTTPS or a managed GitLab proxy are unsupported.",
                    )
                    val actions = root.getElementsByTagName("action")
                    val omittedActions = if (marketplaceRelease) {
                        setOf("CodexReview.ConfigureGitLabRead", "CodexReview.UpdateFromZip")
                    } else {
                        setOf("CodexReview.ConfigureGitLabRead")
                    }
                    (0 until actions.length).map { actions.item(it) }.filter {
                        it.attributes.getNamedItem("id")?.nodeValue in omittedActions
                    }.forEach { it.parentNode.removeChild(it) }
                }
                if (marketplaceDependencies.isNotEmpty()) {
                    val dependencies = root.getElementsByTagName("dependencies").item(0)
                        ?: root.appendChild(document.createElement("dependencies"))
                    for (id in marketplaceDependencies) {
                        dependencies.appendChild(document.createElement("plugin").apply { setAttribute("id", id) })
                    }
                }
                TransformerFactory.newDefaultInstance().newTransformer().transform(DOMSource(document), StreamResult(descriptor))
            }
        }
    }

    test {
        useJUnit()
        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }

    named<Zip>("buildPlugin") {
        if (composerPlatform != "windows-linux") {
            archiveVersion.set(project.version.toString())
            archiveClassifier.set(if (marketplaceRelease) "marketplace-$composerPlatform" else composerPlatform)
        }
        from("LICENSE", "NOTICE", "PRIVACY.md")
        if (windowsSystemCodex) {
            from("packaging/windows-system-codex/system-codex-only")
        } else {
            doFirst {
                require(composerDir != null) { "Set -PcodexComposerDir to package the bundled Codex binaries" }
            }
        }
        if (!windowsSystemCodex && composerDir != null) {
            from("native/licenses") { into("native/licenses") }
            val files = composerClients + listOf("LICENSE", "NOTICE")
            doFirst {
                val missing = files.filterNot { composerDir.resolve(it).isFile }
                require(missing.isEmpty()) { "Missing Codex composer files in $composerDir: ${missing.joinToString()}" }
            }
            from(composerDir) {
                into("native")
                include(files)
                filesMatching(listOf("linux-x86_64/codex", "mac-arm64/codex")) {
                    permissions { unix("755") }
                }
            }
        }
    }
}
