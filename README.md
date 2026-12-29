<!-- Modified for AI Code from Codex CLI Companion by lawlielt. -->

# AI Code

A local IntelliJ IDEA plugin for running Codex in the built-in Terminal and reviewing proposed text changes before they reach the filesystem.

[Download Windows ZIP](https://github.com/Bagdad03/ai-code/releases) · [Privacy](PRIVACY.md) · [Release preparation](docs/releasing.md)

## Start a session

For a GitHub ZIP, select **Settings > Plugins > Install Plugin from Disk**. Marketplace builds are distributed through **Settings > Plugins** once published. Open a local project and click **AI Code** in the main toolbar or in the **Tools** menu. Each click starts a fresh Codex session in a separate Terminal tab. Use IntelliJ IDEA 2026.2 or 2026.3. The Windows x64 ZIP uses a separately installed Codex CLI. It blocks profiles requiring managed HTTPS or a managed GitLab proxy. Packages with Bundled include Codex CLI 0.172.0. On Linux and macOS, the launcher uses `/bin/sh` and requires `curl` on the terminal's `PATH`.

Ordinary accounts use the Codex CLI installed on IDEA's PATH. In **Settings > Tools > AI Code**, set **System Codex executable** to an absolute path to select a specific installation. On Windows, AI Code accepts `codex.exe` and `codex.cmd`. If IDEA cannot find the CLI, **How to install Codex CLI** opens the official installation instructions. After installation, reopen AI Code to choose an account.

On Windows x64, **Update Codex to …** appears when the selected global npm installation has a newer stable release. One confirmation lists the AI Code tabs using that installation across all IDEA windows of the current Windows user. Choose whether to wait for active replies or stop the listed requests before closing their tabs. Tabs with drafts or an unverified state stay open. Use **Show Codex processes** in the waiting notification to find external processes to close manually. npm starts when the installation is free. Cancel the wait from the terminal footer or the notification, or close the IDEA instance that started the update.

Before opening a tab for an account whose organization requires managed HTTPS or GitLab, mark that account in AI Code settings. Apply this setting before first use or when moving an account to a managed workspace. AI Code also checks for a system requirements file, Windows Group Policy, managed GitLab proxy variables and cached enterprise policy. Packages with Bundled use its managed runtime for these profiles.

Choose **Primary account** to use your existing Codex setup or **Second account** to use a separate Codex home at `~/.codex-ai-code-2`. Sign in to the second account from its terminal on first use. Each tab title shows the selected profile. Enable **Show the selected Codex account email in this tab** in the account chooser to also display its email in the IDEA terminal footer when available. To resume a conversation, open a tab with the account you used to start it.

Select **Check sign-in and show both Codex account emails** to see saved sign-in status and available email addresses on the profile buttons. You can choose a profile while the check runs. The option resets when you close the chooser.

| Mode | Behavior |
| --- | --- |
| Manual | Codex reads the project and proposes individual text changes in editable IDE diffs. |
| Auto edits | Codex writes inside the workspace. Eligible escalations are routed to you. |
| Plan | Codex explores the project and produces a plan in the terminal. The project is read-only. |
| Auto | Codex writes inside the workspace and routes eligible approvals to the Codex Auto-review service. |

Press **Shift+Tab** in the AI Code input to cycle through the modes above, or choose a mode in the footer beside **Restart Codex**. Each conversation starts in Manual and has its own mode indicator. During a request, **Next** shows a pending switch. Switching between Auto and Auto edits changes the reviewer for subsequent steps when supported by the CLI. Existing approvals keep their original reviewer. Other switches interrupt the current response and continue in the same conversation with the new permissions. If an operation might be unfinished or the continuation fails, check its result and send a message to continue. Esc cancels the request. Native reviews and compaction finish before the next mode takes effect. **Send to AI Code** in the editor context menu uses the last selected AI Code tab.

Codex can ask interactive multiple-choice questions in the terminal in all four modes. When Codex has answer text for a request with a command, the **Current response** panel opens automatically beside the terminal. Close it to restore the full terminal width for the rest of that request.

When Codex asks you to approve a file change in the bundled terminal client, **Apply** approves the displayed diff and **Reject** ends the current turn. Highlight **Reject with feedback** and press **Tab** to open the comment field below the diff. Press **Enter** to send the comment and request a revised diff in the same conversation. Press **Esc** in the field to return to the pending review.

On Windows, selecting code in IDEA automatically inserts a short file and line reference into the ordinary System Codex input, even while Codex is answering. Insertion pauses while Codex waits for a decision in the terminal. The plugin briefly retries when the terminal is unavailable and the selection and input still match. A new selection replaces an untouched reference if the terminal can safely erase it. Otherwise the new reference goes at the cursor. Press **Enter** to send the exact code snapshots for references still in the draft, including unsaved edits. Delete a reference from the draft to remove its snapshot.

In other supported clients, the filename and line range of the active editor selection appear by the input. Use the attachment controls to preview or remove it. The Linux client requires glibc 2.35 or later and OpenSSL 3.

In System Codex, write and send requests in the native terminal. A suggested follow-up appears in grey when AI Code can verify the terminal's empty input. Switching modes keeps the suggestion. Typing hides it until you clear the draft. Press **Tab** in the terminal to insert it and **Enter** to send. **Send to AI Code** in the editor stages a file or selection reference at the terminal cursor. Type **/** in the terminal to open Codex's command menu. In Bundled, press **Tab** to insert a suggested follow-up into the terminal draft.

When you choose **Yes, implement this plan** in the terminal, IDEA asks you to pick Manual, Auto edits, or Auto for the implementation. The next request runs in the same conversation. Cancel keeps the selected mode at Plan.

Run `/resume` to see conversations from the selected account in the project and its subdirectories. The resumed conversation keeps its original ID, history, and the current tab's working directory. Saved AI Code conversations with compatible edit tools open in Manual. Other Codex CLI and JetBrains AI Chat conversations open in Plan.

With **System Codex**, **Restart Codex** restarts App Server in the current tab. The terminal client reconnects to the same conversation and keeps its unsent draft and attachments. With **Bundled Codex**, the button saves the native draft and attachments, replaces the terminal client, and restores the draft in the same conversation. Press Enter when you are ready to send it. If restoration fails, **Retry Codex restart** uses the saved draft. When a request is active, confirm that you want to stop it. Review the original conversation before resending an interrupted request.

With Bundled, ask Codex to read an HTTPS document in any AI Code mode. IDEA asks about each requested resource in Plan, Manual, and Auto edits. Auto reads addresses allowed by policy directly. The bundled App Server uses anonymous HTTPS GET and checks the effective managed `[application.network]` allowlist for the initial address and each redirect. The download is limited to 8 MiB and 20 seconds. Codex receives Markdown, PDF text, or compact HTML text with a marker if extraction truncates it. For ordinary System Codex tabs, public pages are read with Codex's built-in web tools.

### Read Git and GitLab

Ask Codex for the current branch and working-copy status, the open merge requests of the current branch, or details and unresolved discussions for a GitLab merge request URL. These tools are available in all modes with the bundled App Server. Git runs from IDEA's PATH and reads the current workspace locally. GitLab reads prompt once per operation in Plan, Manual, and Auto edits. Auto runs policy-approved reads immediately.

For System Codex, install `glab` on IDEA's PATH and sign in to the GitLab host. The first read asks in IDEA for permission to save access to that host for the current project and Codex profile and proceed with the read. Later reads on that host ask again in Plan, Manual, and Auto edits. Auto reads directly. To revoke access, remove the host under **Settings > Tools > AI Code > GitLab**.

The local read reports staged, unstaged, and untracked paths. It uses a private index snapshot with external Git filters disabled and does not descend into submodules. Split indexes are reported as unsupported by this reader.

GitLab requires an explicitly allowed host in managed `[application.network]` and an organization-managed HTTP CONNECT proxy configured as `AI_CODE_GITLAB_PROXY_URL=http://proxy.example.org:3128` in the IDEA process environment. With `glab` 1.128 or later on IDEA's PATH, also set `AI_CODE_GITLAB_PROXY_HOST=git.example.org`. That proxy listener must allow CONNECT only to the specified GitLab origin on port 443 and reject plaintext forwarding. Restart IDEA after changing its environment. AI Code uses the host's existing `glab` credential. Renew expired OAuth logins in `glab`. Without `glab`, choose **Tools → Configure AI Code GitLab Access** and store a token with `read_api` for the host in IDEA Password Safe. A blocked or failed `glab` request is reported in the chat.

The IDEA footer shows the model, reasoning effort when available, percentage of the context window used, and session name. When Fast mode is active, **Fast** appears next to the model. Until Codex reports token usage and the window size, context shows a dash. Unnamed sessions show the last eight characters of the thread ID. Hover over the line to read a long name.

The line below shows the percentages used from the Codex account's five-hour and weekly limits. A dash indicates that Codex has yet to return the corresponding limit. On Windows with System Codex 0.178.0 or later, run `/statusline`, choose **Choose a status line provider**, and select **AI Code Clock and Quotas** to see the local day, time, and available limits in Codex. To show quotas only in Codex, enable **Hide quotas in the IDEA terminal footer** under **Settings > Tools > AI Code**.

In Manual, you can edit the proposed text on the right. **Apply** writes the reviewed result. **Reject** or closing the tab discards the proposal. When the source has changed, Apply merges nonoverlapping changes. Overlap opens a three-way merge in IDEA. After resolving the conflict, review the result and click Apply. An external proposal shows its full target path.

To rename a top-level Java class in Manual, ask Codex to use IDEA's rename refactoring. The review window lists the file rename, declaration, constructors and resolved usages. Select each file to see its diff and edit the right-hand side. **Apply** writes the whole review. **Reject** or closing the window discards it. A conflict with newer changes stops Apply and calls for a fresh review. Java support and an indexed source root are required. Open a new AI Code dialog if a saved dialog offers the earlier single-file tool.

### Commit and push in Manual

Ask Codex to commit selected files after applying their editable diffs in the same AI Code dialog. IDEA shows the branch, exact file list and commit message. **Commit** records the reviewed contents and keeps unrelated staged changes. If a reviewed file changes on disk, review it again before committing.

Use IDEA's Git commit interface for Java class renames, which include removal of the old path.

Ask Codex to push the current branch to update its existing MR. Confirm the remote, upstream branch and local commit in IDEA. The push requires an existing upstream and can only fast-forward it. Cancel either dialog to leave the index, commits and remote branch as they were. Fetch in IDEA to refresh the local remote-tracking ref after a push.

Start a new AI Code dialog if an older saved dialog lacks the Git tool. File approvals are kept while the terminal tab is open. Manual Git uses Git on IDEA's PATH and its configured credentials. Use the regular Git interface for signed commits, custom clean filters or Git hooks.

## Update the AI Code plugin

For Marketplace builds, use **Settings > Plugins** and restart IDEA when prompted.

For Windows x64 GitHub builds, use **Tools > Update AI Code from ZIP...** to update in the same IDEA process. Finish your requests, exit Codex and close all AI Code tabs in every project. Then choose the menu command and select the newer GitHub Windows x64 ZIP. Reopen AI Code with the same account and use `/resume` to continue a saved conversation.

IDEA loads the update from its own directory. If activation fails, AI Code attempts to restore the previous version in the same process. IDEA deletes old plugin files on the next normal start.

Use **Settings > Plugins > Install Plugin from Disk** when first moving from a build containing Bundled to a System Codex ZIP or installing the first version that provides the update command. Restart IDEA when prompted.

### Local Codex runtime updates (Windows x64 prototype)

The prototype applies to development builds with a bundled Windows runtime. It can check a local repository in the background when a new tab opens. In IDEA's custom VM options, set `-Daicode.native.update.repository=<absolute local folder>` and `-Daicode.native.update.publicKey=<base64 DER Ed25519 public key>`. Use a key controlled by the publisher of your patched AI Code runtime.

The repository uses numbered generation folders containing `codex.exe` and `codex-code-mode-host.exe`. Publish a UTF-8 `current.manifest` with these five lines and its raw Ed25519 signature as `current.sig`.

```text
aicode-native-windows-x86_64-v1
<exact installed AI Code plugin version>
<increasing positive generation number>
codex.exe <file size in bytes> <lowercase SHA-256>
codex-code-mode-host.exe <file size in bytes> <lowercase SHA-256>
```

Publish both binaries before switching the manifest and signature. AI Code verifies the pair and starts a test App Server in a temporary profile before new tabs can use the candidate. A rejected generation leaves the last working pair active for that IDE process. Cached versions use IDEA's system directory. The prototype retains previous generations and revalidates the current repository on IDEA startup when the first tab opens.

## Build and verify

Run the Gradle wrapper with JDK 25. Pass `-PreviewIdePath=<path>` to build against a local IDEA installation.

```powershell
.\gradlew.bat '-PreviewIdePath=C:\Program Files\JetBrains\IntelliJ IDEA 2026.2.5.1' test
```

On Linux, pass the path to your Linux IDEA installation. With Codex on `PATH`, `CODEX_REAL_TRANSPORT_SMOKE=1` enables a real launcher and relay smoke test without a model request.

```sh
CODEX_REAL_TRANSPORT_SMOKE=1 ./gradlew -PreviewIdePath=/opt/idea test
```

Pass `-PcodexComposerPlatform=windows-x86_64` to build a System Codex ZIP. GitHub artifacts are under `build/distributions` by default. Pass `-PaiCodeReleaseTarget=marketplace` to build the Windows Marketplace ZIP under `build/marketplace/distributions`. See the [release instructions](docs/releasing.md#build-and-verify-windows-zips) for the full verification procedure.

To build a universal ZIP with the bundled Codex executable for Windows and Linux, run `python native/build-composer.py --output-dir <shared-output>` on both x86-64 platforms using Rust 1.99.1, then run `buildPlugin verifyPlugin` with `-PcodexComposerDir=<shared-output>`. The script applies the terminal client and managed HTTPS patches to Codex 0.172.0 and places each platform's binary and the upstream license files in the output directory. On Windows, use an x64 Visual Studio developer shell. When Bundled is selected, its executable runs both the terminal client and App Server. Development sandboxes without those binaries use the installed Codex CLI.

Apple Silicon uses a separate `-mac-arm64.zip` package. See the [macOS build and verification instructions](docs/plans/macos-arm64.md) for the native client, Gradle options and remaining on-device checks.

## License

AI Code is an independent fork of [Codex CLI Companion](https://github.com/lawlielt/codex-jetbrains) by lawlielt. The source is licensed under [Apache License 2.0](LICENSE).

Copyright 2026 lawlielt for Codex CLI Companion. See [NOTICE](NOTICE) for upstream attribution and the bundled Codex terminal client.
