// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.util.SystemInfo
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64

internal data class BridgeLaunchSpec(
    val relayEndpoint: String,
    val appServerEndpoint: String,
    val relayTokenFile: Path,
    val appServerTokenFile: Path,
    val relayFailureMarker: Path,
    val stateDirectory: Path,
    val composerExecutable: Path? = null,
    val codexHome: Path? = null,
    val useSystemAppServer: Boolean = false,
    val systemCodexExecutable: Path? = null,
    val gitStatusMcpEndpoint: String? = null,
    val resumeThreadId: String? = null,
    val inheritAuthentication: Boolean = false,
    val restoreBundledDraftId: String? = null,
)

internal data class ShellLaunchOverrides(
    val server: String? = null,
    val client: String? = null,
    val serverEnvironment: String? = null,
    val resetEnvironment: String = "",
    val clientPrefix: String = "",
    val prepareClient: String = "",
    val cleanupClient: String = "",
)

internal data class BridgeLaunchArtifact(
    val terminalCommand: String,
    val scriptFile: Path,
)

/**
 * Installs an isolated launcher and returns the single command submitted to
 * the user's configured Terminal shell. The launcher checks the selected CLI
 * before starting the App Server and connects the selected client to the relay.
 * The launcher reads tokens from private files. Manual Git approvals execute in IDEA
 * and require no change to the App Server's read-only startup policy.
 */
internal object BridgeLaunchCommand {
    const val MCP_TOKEN_FILE = "mcp.token"
    const val RESTART_FILE = "app-server.restart"
    const val STATUS_LINE_FILE = "statusline.ps1"
    private const val MCP_TOKEN_ENV = "AI_CODE_MCP_TOKEN"
    private const val STATUS_LINE_ENV = "AI_CODE_STATUS_LINE_SCRIPT"

    private const val KEEP_CURRENT_CWD = "tui.resume_cwd='current'"
    private const val DEFAULT_MODE_QUESTIONS = "features.default_mode_request_user_input=true"

    fun install(
        spec: BridgeLaunchSpec,
        windows: Boolean = SystemInfo.isWindows,
        startupProbe: Boolean = false,
        protocolProbe: Boolean = false,
    ): BridgeLaunchArtifact {
        val scriptFile = spec.stateDirectory.resolve(if (windows) "launch.ps1" else "launch.sh")
        if (windows && spec.useSystemAppServer) {
            checkNotNull(BridgeLaunchCommand::class.java.getResourceAsStream(STATUS_LINE_FILE)).use {
                Files.copy(it, spec.stateDirectory.resolve(STATUS_LINE_FILE))
            }
        }
        Files.writeString(
            scriptFile,
            if (windows) powerShell(spec, startupProbe, protocolProbe) else posix(spec),
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
        )
        if (!windows) {
            runCatching {
                Files.setPosixFilePermissions(
                    scriptFile,
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE,
                    ),
                )
            }
        }
        val terminalCommand = if (windows) {
            "powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File ${windowsQuote(scriptFile.toString())}"
        } else {
            "/bin/sh ${quote(scriptFile.toString())}"
        }
        return BridgeLaunchArtifact(terminalCommand, scriptFile)
    }

    private fun mcpOverrides(spec: BridgeLaunchSpec): List<String> {
        val endpoint = spec.gitStatusMcpEndpoint?.takeIf { spec.useSystemAppServer } ?: return emptyList()
        return listOf(
            "mcp_servers.aicode_read.url='$endpoint'",
            "mcp_servers.aicode_read.bearer_token_env_var='$MCP_TOKEN_ENV'",
            "mcp_servers.aicode_read.tool_timeout_sec=180",
            "shell_environment_policy.set.$MCP_TOKEN_ENV=''",
        )
    }

    private fun unavailableMessage(spec: BridgeLaunchSpec): String = if (spec.useSystemAppServer) {
        val path = spec.systemCodexExecutable?.let { " at $it" }.orEmpty()
        "Could not start Codex CLI$path. Check the executable and its version, then reopen AI Code."
    } else BundledCodexLaunch.UNAVAILABLE

    private fun inlineTerminalOption(spec: BridgeLaunchSpec): String =
        if (spec.useSystemAppServer) " --no-alt-screen" else ""

    private fun resumeArgument(spec: BridgeLaunchSpec, quote: (String) -> String): String =
        spec.resumeThreadId?.let { " resume ${quote(it)}" }.orEmpty()

    internal fun posix(spec: BridgeLaunchSpec): String {
        val relay = quote(spec.relayEndpoint)
        val appServer = quote(spec.appServerEndpoint)
        val relayToken = quote(spec.relayTokenFile.toString())
        val appToken = quote(spec.appServerTokenFile.toString())
        val relayFailure = quote(spec.relayFailureMarker.toString())
        val state = quote(spec.stateDirectory.toString())
        val ready = quote(spec.appServerEndpoint.replaceFirst("ws://", "http://") + "/readyz")
        val backend = BundledCodexLaunch.posix(spec, ::quote)
        val selectSystem = if (spec.useSystemAppServer) {
            val path = spec.systemCodexExecutable?.let { quote(it.toString()) }
                ?: "\"${'$'}(command -v codex)\""
            """codex_path=$path
case "${'$'}codex_path" in /*) ;; *) unavailable ;; esac
"""
        } else ""
        val systemProgram = if (spec.useSystemAppServer) "\"${'$'}codex_path\"" else "codex"
        val serverProgram = backend.server ?: systemProgram
        val clientProgram = backend.client ?: systemProgram
        val mcpArgs = mcpOverrides(spec).joinToString("") { " -c ${quote(it)}" }
        val mcpFile = quote(spec.stateDirectory.resolve(MCP_TOKEN_FILE).toString())
        val prepareMcp = if (mcpArgs.isEmpty()) "" else """
mcp_token="${'$'}(cat $mcpFile)" || unavailable
rm -f $mcpFile || unavailable
[ -n "${'$'}mcp_token" ] || unavailable
local_no_proxy="${'$'}{no_proxy:-${'$'}{NO_PROXY:-}}"
"""
        val mcpEnvironment = if (mcpArgs.isEmpty()) "" else
            """$MCP_TOKEN_ENV="${'$'}mcp_token" NO_PROXY="${'$'}{local_no_proxy:+${'$'}local_no_proxy,}127.0.0.1" no_proxy="${'$'}{local_no_proxy:+${'$'}local_no_proxy,}127.0.0.1" """
        val serverEnvironment = backend.serverEnvironment ?: mcpEnvironment
        val unavailable = quote(unavailableMessage(spec))
        val tabStateCleanup = BundledCodexLaunch.tabStateFiles.joinToString(" ") { quote(spec.stateDirectory.resolve(it).toString()) }
        val profileEnvironment = spec.codexHome?.let { home ->
            """export CODEX_HOME=${quote(home.toString())}
""" + if (!spec.inheritAuthentication) {
                """export CODEX_SQLITE_HOME="${'$'}CODEX_HOME"
unset CODEX_API_KEY CODEX_ACCESS_TOKEN OPENAI_API_KEY
"""
            } else ""
        }.orEmpty()
        val clientLaunch = "${backend.clientPrefix}$clientProgram -c ${quote(KEEP_CURRENT_CWD)} --cd \"${'$'}PWD\" --remote $relay --remote-auth-token-env CODEX_JETBRAINS_RELAY_TOKEN" +
            inlineTerminalOption(spec) + resumeArgument(spec, ::quote)
        val restartFile = quote(spec.stateDirectory.resolve(RESTART_FILE).toString())
        val startServer = """${serverEnvironment}$serverProgram app-server -c sandbox_mode=read-only -c approval_policy=never -c $DEFAULT_MODE_QUESTIONS$mcpArgs --listen $appServer --ws-auth capability-token --ws-token-file $appToken \
  >"${'$'}bridge_dir/app-server.log" 2>&1 &
server_pid="${'$'}!""""
        val launchServer = if (spec.useSystemAppServer) """(
  stop_server() {
    if [ -n "${'$'}server_pid" ]; then
      kill "${'$'}server_pid" 2>/dev/null || true
      for delay in 1 2 3 4 5 6 7 8 9 10; do
        kill -0 "${'$'}server_pid" 2>/dev/null || break
        sleep 0.1
      done
      kill -KILL "${'$'}server_pid" 2>/dev/null || true
      wait "${'$'}server_pid" 2>/dev/null || true
      server_pid=""
    fi
  }
  trap 'stop_server; exit' HUP INT TERM
  start_server() {
    $startServer
  }
  start_server
  while [ -f $appToken ]; do
    if [ -f $restartFile ]; then
      stop_server
      [ -f $appToken ] || break
      start_server
      rm -f $restartFile
    fi
    sleep 0.2
  done
  stop_server
) &
server_pid="${'$'}!"""" else startServer
        return """#!/bin/sh
set -u
${profileEnvironment}bridge_dir=$state
server_pid=""
cleanup() {
  if [ -n "${'$'}server_pid" ]; then kill "${'$'}server_pid" 2>/dev/null || true; wait "${'$'}server_pid" 2>/dev/null || true; fi
  rm -f $relayToken $appToken $relayFailure $tabStateCleanup $mcpFile $restartFile 2>/dev/null || true
  rm -f "${'$'}bridge_dir/app-server.log" 2>/dev/null || true
  rm -rf "${'$'}bridge_dir/protocol-schema" 2>/dev/null || true
  rm -rf "${'$'}bridge_dir/${BundledDraftTransfer.IMAGES}" 2>/dev/null || true
  rm -f "${'$'}bridge_dir/launch.sh" 2>/dev/null || true
  rmdir "${'$'}bridge_dir" 2>/dev/null || true
}
unavailable() {
  printf '%s\n' $unavailable >&2
  exit 1
}
trap cleanup EXIT INT TERM HUP
unset ${backend.resetEnvironment} $MCP_TOKEN_ENV mcp_token
$selectSystem${backend.prepareClient}if ! $serverProgram app-server --help 2>/dev/null | grep -q -- '--listen' || \
   ! $serverProgram app-server --help 2>/dev/null | grep -q -- '--ws-auth' || \
   ! $serverProgram app-server --help 2>/dev/null | grep -q -- '--ws-token-file' || \
   ! $clientProgram --help 2>/dev/null | grep -q -- '--remote-auth-token-env'; then
  unavailable
fi
schema_dir="${'$'}bridge_dir/protocol-schema"
if ! $serverProgram app-server generate-json-schema --experimental --out "${'$'}schema_dir" >/dev/null 2>&1 || \
   ! grep -R -q -- '"dynamicTools"' "${'$'}schema_dir" || \
   ! grep -R -q -- '"experimentalApi"' "${'$'}schema_dir" || \
   ! grep -R -q -- 'item/tool/call' "${'$'}schema_dir"; then
  unavailable
fi
turn_schema="${'$'}schema_dir/v2/TurnStartParams.json"
for field in approvalPolicy approvalsReviewer sandboxPolicy collaborationMode auto_review; do
  grep -q -- "\"${'$'}field\"" "${'$'}turn_schema" || unavailable
done
rm -rf "${'$'}schema_dir" 2>/dev/null || true
$prepareMcp$launchServer
unset mcp_token
ready=false
attempt=0
while [ "${'$'}attempt" -lt 100 ]; do
  if curl --noproxy 127.0.0.1 --fail --silent --show-error --max-time 1 $ready >/dev/null 2>/dev/null; then ready=true; break; fi
  if ! kill -0 "${'$'}server_pid" 2>/dev/null; then unavailable; fi
  attempt=$((attempt + 1))
  sleep 0.1
done
[ "${'$'}ready" = true ] || unavailable
export CODEX_JETBRAINS_RELAY_TOKEN="$(cat $relayToken)"
$clientLaunch
status="${'$'}?"
unset CODEX_JETBRAINS_RELAY_TOKEN
if [ -f $relayFailure ]; then unavailable; fi
exit "${'$'}status"
"""
    }

    internal fun powerShell(spec: BridgeLaunchSpec, startupProbe: Boolean = false, protocolProbe: Boolean = false): String {
        fun ps(value: String) = "'${value.replace("'", "''")}'"
        val relay = ps(spec.relayEndpoint)
        val appServer = ps(spec.appServerEndpoint)
        val relayToken = ps(spec.relayTokenFile.toString())
        val appToken = ps(spec.appServerTokenFile.toString())
        val relayFailure = ps(spec.relayFailureMarker.toString())
        val state = ps(spec.stateDirectory.toString())
        val ready = ps(spec.appServerEndpoint.replaceFirst("ws://", "http://") + "/readyz")
        val backend = BundledCodexLaunch.powerShell(spec, ::ps)
        val clientProgram = backend.client ?: "${'$'}serverPath"
        val selectServer = spec.systemCodexExecutable?.takeIf { spec.useSystemAppServer }?.let {
            "${'$'}serverPath = ${ps(it.toString())}"
        } ?: backend.server ?: """${'$'}codex = Get-Command codex -CommandType Application -All -ErrorAction SilentlyContinue |
    Where-Object { [IO.Path]::GetExtension(${'$'}_.Source) -in '.exe', '.cmd' } |
    Select-Object -First 1
  if (-not ${'$'}codex) { Unavailable }
  ${'$'}serverPath = ${'$'}codex.Source"""
        val mcpArgs = mcpOverrides(spec).joinToString("") { ", '-c', ${ps(it)}" }
        val mcpFile = ps(spec.stateDirectory.resolve(MCP_TOKEN_FILE).toString())
        val mcpEnvironment = if (mcpArgs.isEmpty()) "" else """
  ${'$'}env:$MCP_TOKEN_ENV = Get-Content -LiteralPath $mcpFile -Raw
  Remove-Item -LiteralPath $mcpFile
  if (-not ${'$'}env:$MCP_TOKEN_ENV) { Unavailable }
  ${'$'}env:NO_PROXY = (${'$'}env:NO_PROXY + ',127.0.0.1').TrimStart(',')
"""
        val statusLineArgs = if (spec.useSystemAppServer) {
            // Codex only lists stdio providers. Pass the script path through the environment
            // so the Windows launcher can start either an .exe or an npm .cmd with the same arguments.
            val bootstrap = Base64.getEncoder().encodeToString("& \$env:$STATUS_LINE_ENV".toByteArray(Charsets.UTF_16LE))
            listOf(
                "mcp_servers.aicode_status_line.command='powershell.exe'",
                "mcp_servers.aicode_status_line.args=['-NoLogo','-NoProfile','-NonInteractive','-ExecutionPolicy','Bypass','-EncodedCommand','$bootstrap']",
                "mcp_servers.aicode_status_line.env_vars=['$STATUS_LINE_ENV']",
            ).joinToString("") { ", '-c', ${ps(it)}" }
        } else ""
        val statusLineEnvironment = if (spec.useSystemAppServer) {
            "\n${'$'}env:$STATUS_LINE_ENV = ${ps(spec.stateDirectory.resolve(STATUS_LINE_FILE).toString())}\n"
        } else ""
        val serverEnvironment = (backend.serverEnvironment ?: mcpEnvironment) + statusLineEnvironment
        val unavailable = ps(unavailableMessage(spec))
        val profileEnvironment = spec.codexHome?.let { home ->
            """${'$'}env:CODEX_HOME = ${ps(home.toString())}
""" + if (!spec.inheritAuthentication) {
                """${'$'}env:CODEX_SQLITE_HOME = ${'$'}env:CODEX_HOME
Remove-Item Env:CODEX_API_KEY, Env:CODEX_ACCESS_TOKEN, Env:OPENAI_API_KEY -ErrorAction SilentlyContinue
"""
            } else ""
        }.orEmpty()
        val restartFile = ps(spec.stateDirectory.resolve(RESTART_FILE).toString())
        val waitForServer = if (spec.useSystemAppServer) """while (-not ${'$'}launcher.HasExited -and (Test-Path -LiteralPath $appToken)) {
      if (Test-Path -LiteralPath $restartFile) {
        Stop-AppServer
        ${'$'}server = ${'$'}null
        if (${'$'}launcher.HasExited -or -not (Test-Path -LiteralPath $appToken)) { break }
        try { ${'$'}server = Start-AppServer } catch { Write-Output "Could not restart Codex App Server: ${'$'}_" }
        Remove-Item -LiteralPath $restartFile -ErrorAction SilentlyContinue
      }
      Start-Sleep -Milliseconds 200
    }""" else """Remove-Item Env:$MCP_TOKEN_ENV -ErrorAction SilentlyContinue
    while (-not ${'$'}server.HasExited -and -not ${'$'}launcher.HasExited -and (Test-Path -LiteralPath $appToken)) {
      Start-Sleep -Milliseconds 200
    }"""
        val foreground = if (protocolProbe) {
            """[IO.File]::WriteAllText((Join-Path ${'$'}bridgeDir 'probe.ready'), '')
  for (${'$'}attempt = 0; ${'$'}attempt -lt 250 -and -not ${'$'}supervisor.HasExited; ${'$'}attempt++) {
    if (Test-Path -LiteralPath (Join-Path ${'$'}bridgeDir 'probe.done')) { exit 0 }
    Start-Sleep -Milliseconds 100
  }
  Unavailable"""
        } else if (startupProbe) {
            """${'$'}connection = [Net.WebSockets.ClientWebSocket]::new()
  ${'$'}timeout = [Threading.CancellationTokenSource]::new(3000)
  try {
    ${'$'}connection.Options.Proxy = [Net.GlobalProxySelection]::GetEmptyWebProxy()
    ${'$'}connection.Options.SetRequestHeader('Authorization', 'Bearer ' + (Get-Content -LiteralPath $appToken -Raw))
    ${'$'}connection.ConnectAsync([Uri]${ps(spec.appServerEndpoint)}, ${'$'}timeout.Token).GetAwaiter().GetResult()
  } finally {
    ${'$'}connection.Dispose()
    ${'$'}timeout.Dispose()
  }
  exit 0"""
        } else {
            """${'$'}env:CODEX_JETBRAINS_RELAY_TOKEN = Get-Content -LiteralPath $relayToken -Raw
  ${backend.clientPrefix}& $clientProgram -c ${ps(KEEP_CURRENT_CWD)} --cd (Get-Location).Path --remote $relay --remote-auth-token-env CODEX_JETBRAINS_RELAY_TOKEN${inlineTerminalOption(spec)}${resumeArgument(spec, ::ps)}
  ${'$'}remoteStatus = ${'$'}LASTEXITCODE
  if (Test-Path -LiteralPath $relayFailure) { Unavailable }
  exit ${'$'}remoteStatus"""
        }
        return """param([int]${'$'}LauncherPid, [long]${'$'}LauncherStarted, [string]${'$'}CodexPath)
${'$'}ErrorActionPreference = 'Stop'
Remove-Item ${backend.resetEnvironment}, Env:$MCP_TOKEN_ENV -ErrorAction SilentlyContinue
${profileEnvironment}${'$'}bridgeDir = $state
function Unavailable {
  Write-Host $unavailable
  exit 1
}

# The terminal or IDE can kill its launcher without running finally. The hidden
# supervisor owns the server and observes the launcher through its process handle.
if (${'$'}LauncherPid) {
  ${'$'}launcher = Get-Process -Id ${'$'}LauncherPid -ErrorAction SilentlyContinue
  if (-not ${'$'}launcher -or ${'$'}launcher.StartTime.Ticks -ne ${'$'}LauncherStarted -or
      -not (Test-Path -LiteralPath $appToken)) { exit 1 }
  ${'$'}server = ${'$'}null
  ${'$'}quotedToken = '"' + $appToken + '"'
  ${'$'}serverArgs = @('app-server', '-c', 'sandbox_mode=read-only', '-c', 'approval_policy=never', '-c', '$DEFAULT_MODE_QUESTIONS'$mcpArgs$statusLineArgs, '--listen', $appServer, '--ws-auth', 'capability-token', '--ws-token-file', ${'$'}quotedToken)
  ${'$'}serverExecutable = ${'$'}CodexPath
  ${'$'}serverUsesCmd = [IO.Path]::GetExtension(${'$'}serverExecutable) -ieq '.cmd'
  if (${'$'}serverUsesCmd) {
    ${'$'}serverArgs = '/d /s /c ""' + ${'$'}serverExecutable + '" ' + (${'$'}serverArgs -join ' ') + '"'
    ${'$'}serverExecutable = ${'$'}env:ComSpec
  }
  function Start-AppServer {
    Start-Process -FilePath ${'$'}serverExecutable -ArgumentList ${'$'}serverArgs -PassThru -WindowStyle Hidden -WorkingDirectory (Get-Location).Path -RedirectStandardOutput (Join-Path ${'$'}bridgeDir 'app-server.log') -RedirectStandardError (Join-Path ${'$'}bridgeDir 'app-server.err')
  }
  function Stop-AppServer {
    if (${'$'}server -and -not ${'$'}server.HasExited) {
      if (${'$'}serverUsesCmd) {
        try { & taskkill.exe /PID ${'$'}server.Id /T /F 2>${'$'}null | Out-Null } catch { }
      }
      if (-not ${'$'}server.HasExited) { Stop-Process -InputObject ${'$'}server -Force -ErrorAction SilentlyContinue }
      ${'$'}server.WaitForExit(3000) | Out-Null
    }
  }
  ${serverEnvironment}try {
    ${'$'}server = Start-AppServer
    $waitForServer
  } finally {
    Stop-AppServer
  }
  exit
}

${'$'}supervisor = ${'$'}null
try {
  $selectServer
  ${'$'}appHelp = & ${'$'}serverPath app-server --help
  if (-not (${'$'}appHelp -match '--listen') -or
      -not (${'$'}appHelp -match '--ws-auth') -or
      -not (${'$'}appHelp -match '--ws-token-file') -or
      -not ((& $clientProgram --help) -match '--remote-auth-token-env')) { Unavailable }
  ${'$'}schemaDir = Join-Path ${'$'}bridgeDir 'protocol-schema'
  & ${'$'}serverPath app-server generate-json-schema --experimental --out ${'$'}schemaDir | Out-Null
  if (${'$'}LASTEXITCODE -ne 0) { Unavailable }
  ${'$'}schemaFiles = @(Get-ChildItem -LiteralPath ${'$'}schemaDir -File -Recurse -ErrorAction SilentlyContinue)
  if (${'$'}schemaFiles.Count -eq 0 -or
      -not (Select-String -LiteralPath ${'$'}schemaFiles.FullName -Pattern '"dynamicTools"' -Quiet) -or
      -not (Select-String -LiteralPath ${'$'}schemaFiles.FullName -Pattern '"experimentalApi"' -Quiet) -or
      -not (Select-String -LiteralPath ${'$'}schemaFiles.FullName -Pattern 'item/tool/call' -Quiet)) { Unavailable }
  ${'$'}turnSchema = Join-Path ${'$'}schemaDir 'v2\TurnStartParams.json'
  if (-not (Test-Path -LiteralPath ${'$'}turnSchema -PathType Leaf)) { Unavailable }
  foreach (${'$'}field in @('"approvalPolicy"', '"approvalsReviewer"', '"sandboxPolicy"', '"collaborationMode"', '"auto_review"')) {
    if (-not (Select-String -LiteralPath ${'$'}turnSchema -Pattern ${'$'}field -SimpleMatch -Quiet)) { Unavailable }
  }
  ${'$'}started = (Get-Process -Id ${'$'}PID).StartTime.Ticks
  ${'$'}supervisorArgs = @('-NoLogo', '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', ('"' + ${'$'}PSCommandPath + '"'), '-LauncherPid', ${'$'}PID, '-LauncherStarted', ${'$'}started, '-CodexPath', ('"' + ${'$'}serverPath + '"'))
  ${'$'}supervisor = Start-Process -FilePath 'powershell.exe' -ArgumentList ${'$'}supervisorArgs -PassThru -WindowStyle Hidden -WorkingDirectory (Get-Location).Path
  ${'$'}ready = ${'$'}false
  for (${'$'}attempt = 0; ${'$'}attempt -lt 100 -and -not ${'$'}supervisor.HasExited; ${'$'}attempt++) {
    try { Invoke-WebRequest -UseBasicParsing -TimeoutSec 1 $ready | Out-Null; ${'$'}ready = ${'$'}true; break } catch { Start-Sleep -Milliseconds 100 }
  }
  if (-not ${'$'}ready -or ${'$'}supervisor.HasExited) { Unavailable }
  $foreground
} catch {
  Unavailable
} finally {
  Remove-Item Env:CODEX_JETBRAINS_RELAY_TOKEN -ErrorAction SilentlyContinue
  ${backend.cleanupClient}try {
    Remove-Item -LiteralPath $appToken -ErrorAction SilentlyContinue
    if (${'$'}supervisor -and -not ${'$'}supervisor.HasExited) {
      ${'$'}supervisor.WaitForExit(3500) | Out-Null
    }
  } finally {
    ${'$'}resolvedBridge = Resolve-Path -LiteralPath ${'$'}bridgeDir -ErrorAction SilentlyContinue
    if (${'$'}resolvedBridge -and ${'$'}resolvedBridge.ProviderPath -eq $state) {
      Remove-Item -LiteralPath ${'$'}resolvedBridge.ProviderPath -Recurse -Force -ErrorAction SilentlyContinue
    }
  }
}"""
    }

    private fun quote(value: String): String = "'${value.replace("'", "'\"'\"'")}'"

    private fun windowsQuote(value: String): String = "\"${value.replace("\"", "\"\"")}\""
}
