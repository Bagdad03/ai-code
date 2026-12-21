# AI Code privacy

AI Code runs in IntelliJ IDEA and uses a local Codex executable. AI Code has no publisher-operated service or telemetry.

- The account chooser shows local profile names by default. If you select **Check sign-in and show both Codex account emails**, AI Code asks System Codex about saved sign-in and requests available emails for both profiles. The emails and statuses are held in memory while that option is selected in the open chooser. Your choice is reset each time you open it.
- If you separately select **Show the selected Codex account email in this tab**, AI Code reads the email from the selected tab's Codex account response and displays it in the IDEA terminal footer when available. AI Code holds it in memory for that tab. Credentials, sign-in and conversation history are managed by Codex in the selected local profile.
- AI Code connects its terminal client to the local Codex App Server through an authenticated loopback connection. Each tab uses temporary local files for the launcher, connection tokens and large protocol messages, plus the current editor selection when using the bundled terminal client. AI Code removes those temporary files during normal cleanup. Codex manages its own local session files.
- Prompts and context submitted in Codex are handled by your configured Codex service. The current editor selection can be attached to a draft. You can remove the attachment before submitting. Files and commands used within a session depend on the selected Codex mode and permissions.
- In Manual mode, an approved Git push sends commits to the configured upstream repository. The confirmation shows the destination before the operation runs.
- With the Bundled App Server, the HTTPS reader makes anonymous requests to addresses allowed by the managed application network policy. Codex receives the extracted text as conversation context.
- The Git status reader returns repository status as conversation context. With the Bundled App Server, the GitLab reader also returns requested merge request data. GitLab requests use the organization-managed proxy and the configured `glab` login, or an IDEA Password Safe token for the selected GitLab host when `glab` is unavailable. The plugin sends the token exclusively to that GitLab host through the configured proxy.

For OpenAI service data handling, see the [OpenAI Privacy Policy](https://openai.com/policies/privacy-policy/). Contact the plugin publisher through the repository's issue tracker for AI Code questions. Use a private support channel for credentials or private project data.
