$ErrorActionPreference = 'Stop'
[Console]::InputEncoding = [Text.UTF8Encoding]::new($false)
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$uri = 'ui://aicode-status-line/footer'
$mime = 'application/json'
$tool = @{
    name = 'clock_and_quotas'
    title = 'AI Code Clock and Quotas'
    description = 'Show the local day, time, and available Codex quotas in the terminal status line.'
    inputSchema = @{ type = 'object'; properties = @{}; additionalProperties = $false }
    annotations = @{ readOnlyHint = $true }
    _meta = @{ 'openai/ui' = @{ entrypoints = @(@{ type = 'statusline'; resourceUri = $uri }) } }
}

function Format-Quota($windows, [int]$minutes, [string]$label, [DateTimeOffset]$now) {
    foreach ($window in $windows) {
        if ($window.window_minutes -ne $minutes -or $null -eq $window.used_percent -or $window.used_percent -lt 0) {
            continue
        }
        $percent = [Math]::Round($window.used_percent, [MidpointRounding]::AwayFromZero)
        $usage = "$label $percent% used"
        if ($window.resets_at -gt 0) {
            try {
                $reset = [DateTimeOffset]::FromUnixTimeSeconds($window.resets_at).ToLocalTime()
                $format = if ($reset.Date -eq $now.Date) { 'HH:mm' } else { 'd MMM HH:mm' }
                $usage += ' (resets ' + $reset.ToString($format) + ')'
            } catch [ArgumentOutOfRangeException] { }
        }
        return $usage
    }
}

function Read-Footer($params) {
    $now = [DateTimeOffset]::Now
    $clock = $now.ToString("ddd HH:mm:ss 'UTC'zzz")
    $state = $params._meta.'com.openai/codex-statusline-state'
    $limit = $state.account.rate_limits | Where-Object { $_.limit_id -eq 'codex' } | Select-Object -First 1
    $parts = @($clock)
    if ($limit) {
        $windows = @($limit.primary_limit, $limit.secondary_limit)
        $parts += Format-Quota $windows 300 '5h' $now
        $parts += Format-Quota $windows 10080 'Week' $now
    }
    $text = ($parts | Where-Object { $_ }) -join (' ' + [char]0x00b7 + ' ')
    @{
        contents = @(@{ uri = $uri; mimeType = $mime; text = (ConvertTo-Json -InputObject $text -Compress) })
    }
}

$versions = @('2025-03-26', '2025-06-18', '2025-11-25')
while ($null -ne ($line = [Console]::ReadLine())) {
    $reply = @{ jsonrpc = '2.0'; id = $null }
    try { $message = ConvertFrom-Json -InputObject $line } catch {
        $reply.error = @{ code = -32700; message = 'Invalid JSON.' }
        [Console]::WriteLine((ConvertTo-Json -InputObject $reply -Depth 16 -Compress))
        continue
    }
    if ($null -eq $message.id) { continue }
    $reply.id = $message.id
    $params = $message.params
    try {
        switch -CaseSensitive ($message.method) {
            'initialize' {
                $version = if ($params.protocolVersion -in $versions) { $params.protocolVersion } else { $versions[-1] }
                $reply.result = @{
                    protocolVersion = $version
                    capabilities = @{ tools = @{}; resources = @{} }
                    serverInfo = @{ name = 'AI Code Clock and Quotas'; version = '1' }
                }
            }
            'ping' { $reply.result = @{} }
            'tools/list' { $reply.result = @{ tools = @($tool) } }
            'tools/call' {
                if ($params.name -ceq $tool.name) {
                    $reply.result = @{ content = @(@{ type = 'text'; text = 'Select AI Code Clock and Quotas in /statusline.' }) }
                } else { $reply.error = @{ code = -32602; message = 'Unknown tool.' } }
            }
            'resources/list' { $reply.result = @{ resources = @(@{ name = 'footer'; uri = $uri; mimeType = $mime }) } }
            'resources/templates/list' { $reply.result = @{ resourceTemplates = @() } }
            'resources/read' {
                if ($params.uri -ceq $uri) { $reply.result = Read-Footer $params }
                else { $reply.error = @{ code = -32602; message = 'Unknown resource URI.' } }
            }
            default { $reply.error = @{ code = -32601; message = 'Method not found.' } }
        }
    } catch { $reply.error = @{ code = -32602; message = 'Invalid request parameters.' } }
    [Console]::WriteLine((ConvertTo-Json -InputObject $reply -Depth 16 -Compress))
}
