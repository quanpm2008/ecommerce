param(
    [ValidateSet('catalog', 'customer', 'checkout', 'admin', 'mixed')]
    [string]$Flow = 'catalog',
    [int[]]$Levels = @(1, 2, 10, 20, 50, 100, 200),
    [string]$Duration = '60s',
    [ValidateRange(0, 3600)][double]$ThinkSeconds = 1,
    [ValidateRange(0, 3600)][int]$CooldownSeconds = 65,
    [string]$BaseUrl = 'http://127.0.0.1:8081',
    [switch]$LiveDashboard,
    [string]$OutputDirectory = (Join-Path $env:TEMP ('k6-local-' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff')))
)

$ErrorActionPreference = 'Stop'
if ($Levels.Count -eq 0 -or @($Levels | Where-Object { $_ -lt 1 -or $_ -gt 200 }).Count) {
    throw 'Levels must contain VU counts from 1 to 200.'
}
if ($BaseUrl -notmatch '^http://(localhost|127\.0\.0\.1):\d{1,5}/?$') {
    throw 'This runner is for a local HTTP Gateway.'
}
Get-Command k6 -ErrorAction Stop | Out-Null
New-Item -ItemType Directory -Path $OutputDirectory -Force | Out-Null
$OutputDirectory = (Resolve-Path -LiteralPath $OutputDirectory).Path
$scriptPath = Join-Path $PSScriptRoot 'performance.js'
$dashboardVariables = @('K6_WEB_DASHBOARD', 'K6_WEB_DASHBOARD_OPEN', 'K6_WEB_DASHBOARD_PORT', 'K6_WEB_DASHBOARD_PERIOD', 'K6_WEB_DASHBOARD_EXPORT')
$saved = @{}
foreach ($name in $dashboardVariables) { $saved[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }
$rows = @()
$apiRows = @()

function MetricValues($summary, [string]$name) {
    $metric = $summary.metrics.PSObject.Properties[$name].Value
    if ($null -ne $metric.values) { return $metric.values }
    return $metric
}

function FailureRate($summary, [string]$name) {
    $values = MetricValues $summary $name
    if ($null -ne $values.rate) { return $values.rate }
    return $values.value
}

try {
    $env:K6_WEB_DASHBOARD = 'true'
    $env:K6_WEB_DASHBOARD_OPEN = 'false'
    $env:K6_WEB_DASHBOARD_PORT = if ($LiveDashboard) { '5665' } else { '-1' }
    $env:K6_WEB_DASHBOARD_PERIOD = '1s'
    for ($index = 0; $index -lt $Levels.Count; $index++) {
        $vus = $Levels[$index]
        $profile = if ($vus -le 2) { 'smoke' } elseif ($vus -le 50) { 'load' } else { 'stress' }
        $prefix = Join-Path $OutputDirectory ('{0:D2}-{1}-{2}vus' -f ($index + 1), $profile, $vus)
        $json = "$prefix.json"
        $env:K6_WEB_DASHBOARD_EXPORT = "$prefix.html"
        Write-Host "`n$profile / $vus VUs / $Duration"
        if ($LiveDashboard) { Write-Host 'Dashboard: http://localhost:5665' }
        try {
            $ErrorActionPreference = 'Continue'
            & k6 run --summary-export $json -e "PERF_BASE_URL=$BaseUrl" -e "PERF_FLOW=$Flow" `
                -e "PERF_PROFILE=$profile" -e "PERF_VUS=$vus" -e "PERF_DURATION=$Duration" `
                -e "PERF_THINK_SECONDS=$($ThinkSeconds.ToString([Globalization.CultureInfo]::InvariantCulture))" `
                $scriptPath 2>&1 | ForEach-Object { $_.ToString() } | Tee-Object -FilePath "$prefix.log" | Out-Host
            $code = $LASTEXITCODE
        } finally { $ErrorActionPreference = 'Stop' }
        if (-not (Test-Path -LiteralPath $json)) { throw "k6 did not export a summary (exit $code). See $prefix.log" }
        $summary = Get-Content -LiteralPath $json -Raw | ConvertFrom-Json
        $valid = MetricValues $summary 'api_valid_duration'
        $validCount = (MetricValues $summary 'api_valid_samples').count
        if (-not $validCount) { $valid = $null }
        $requests = MetricValues $summary 'http_reqs'
        $rows += [pscustomobject]@{
            Profile = $profile; VUs = $vus; ExitCode = $code
            Requests = $requests.count; RequestsPerSecond = $requests.rate
            ValidResponses = $validCount
            ValidResponsesPerSecond = (MetricValues $summary 'api_valid_samples').rate
            P50Ms = $valid.med; P95Ms = $valid.'p(95)'; P99Ms = $valid.'p(99)'
            FailureRate = FailureRate $summary 'api_failed'
            HTTP429 = (MetricValues $summary 'api_429').count
            HTTP5xx = (MetricValues $summary 'api_5xx').count
            TransportErrors = (MetricValues $summary 'api_transport_errors').count
            InvalidBodies = (MetricValues $summary 'api_invalid_body').count
        }
        foreach ($metric in $summary.metrics.PSObject.Properties) {
            if ($metric.Name -match '^api_valid_duration\{name:([^}]+)\}$') {
                $api = $Matches[1]
                $values = MetricValues $summary $metric.Name
                $sampleCount = (MetricValues $summary "api_valid_samples{name:$api}").count
                if (-not $sampleCount) { $values = $null }
                $apiRows += [pscustomobject]@{
                    Profile = $profile; VUs = $vus; API = $api
                    ValidSamples = $sampleCount
                    P50Ms = $values.med; P95Ms = $values.'p(95)'; P99Ms = $values.'p(99)'
                    FailureRate = FailureRate $summary "api_failed{name:$api}"
                }
            }
        }
        $rows | Export-Csv -LiteralPath (Join-Path $OutputDirectory 'comparison.csv') -NoTypeInformation -Encoding UTF8
        $apiRows | Export-Csv -LiteralPath (Join-Path $OutputDirectory 'comparison-by-api.csv') -NoTypeInformation -Encoding UTF8
        if ($code -ne 0 -and $code -ne 99) { throw "k6 execution failed (exit $code). See $prefix.log" }
        if ($index -lt $Levels.Count - 1) { Start-Sleep -Seconds $CooldownSeconds }
    }
    $rows | Format-Table Profile, VUs, RequestsPerSecond, P95Ms, P99Ms, FailureRate, HTTP429, HTTP5xx, ExitCode -AutoSize
    Write-Host "Reports: $OutputDirectory"
    if (@($rows | Where-Object { $_.ExitCode -ne 0 }).Count) { exit 99 }
} finally {
    foreach ($name in $dashboardVariables) { [Environment]::SetEnvironmentVariable($name, $saved[$name], 'Process') }
}
