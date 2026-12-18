# DEMX lab connection helper (W1.0).
# Reads the rotating SSH endpoint from the non-synchronised ntfy topic file and uses the
# non-synchronised private key. No secret/topic/key literal lives in the repository.
# Every endpoint is ASCII (ssh -p <port> -L ... demxdev@<host>).

function Get-DemxEndpoint {
    [CmdletBinding()]
    param()

    $keyPath = if ($env:DEMX_SSH_KEY) { $env:DEMX_SSH_KEY } else { Join-Path $env:USERPROFILE '.dem-lab\ssh\demx_laptop' }
    $topicFile = if ($env:DEMX_NTFY_TOPIC_FILE) { $env:DEMX_NTFY_TOPIC_FILE } else { Join-Path $env:USERPROFILE '.dem-lab\tunnel-topic.txt' }
    if (-not (Test-Path -LiteralPath $keyPath)) { throw "SSH key not found (set DEMX_SSH_KEY): $keyPath" }
    if (-not (Test-Path -LiteralPath $topicFile)) { throw "ntfy topic file not found (set DEMX_NTFY_TOPIC_FILE): $topicFile" }
    $topic = ([System.IO.File]::ReadAllText($topicFile, [System.Text.Encoding]::ASCII)).Trim()
    if ($topic -notmatch '^[A-Za-z0-9_-]{6,80}$') { throw "ntfy topic file has an unexpected value: $topicFile" }

    # The 2026-12-18 regression used curl.exe and hit Schannel TLS failures on this host.
    # Python's urllib uses its own CA bundle and is already required by the test scripts;
    # fall back to .NET TLS 1.2 if python is unavailable.
    $url = 'https://ntfy.sh/' + $topic + '/raw?poll=1'
    $raw = $null
    $python = Get-Command python -ErrorAction SilentlyContinue
    if ($python) {
        $fetcher = "import sys,urllib.request;sys.stdout.write(urllib.request.urlopen(sys.argv[1],timeout=40).read().decode('utf-8','replace'))"
        $raw = (& $python.Source -c $fetcher $url) -join "`n"
        if ($LASTEXITCODE -ne 0 -or -not $raw) { throw "ntfy fetch failed via python (exit $LASTEXITCODE)" }
    } else {
        [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
        $raw = (Invoke-WebRequest -Uri $url -UseBasicParsing -TimeoutSec 40).Content
    }

    $line = ($raw -split "`n" | Where-Object { $_ -match '^ssh -p (\d+) ' } | Select-Object -Last 1)
    if (-not $line) { throw "no endpoint line from ntfy topic" }
    $line = $line.Trim()
    if ($line -notmatch '^ssh -p (\d+) -L \d+:127\.0\.0\.1:\d+ demxdev@([A-Za-z0-9.-]+)$') {
        throw "unexpected endpoint format: $line"
    }
    return [pscustomobject]@{ Port = $Matches[1]; HostName = $Matches[2]; Key = $keyPath }
}

function Get-DemxSshArgs {
    param([Parameter(Mandatory = $true)]$Endpoint)
    return @('-i', $Endpoint.Key, '-p', $Endpoint.Port, '-o', 'IdentitiesOnly=yes',
        '-o', 'StrictHostKeyChecking=no', '-o', 'UserKnownHostsFile=NUL', '-o', 'ConnectTimeout=20',
        '-o', 'BatchMode=yes', '-o', 'ServerAliveInterval=30', '-o', 'ServerAliveCountMax=3')
}
