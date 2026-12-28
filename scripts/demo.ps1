#Requires -Version 7.0
param(
    [ValidatePattern('^\d{4}-\d{2}-\d{2}$')]
    [string]$BusinessDate = (Get-Date -Format 'yyyy-MM-dd'),

    [string]$BaseUrl = 'http://127.0.0.1:8080'
)

$ErrorActionPreference = 'Stop'
$BaseUrl = $BaseUrl.TrimEnd('/')
$examples = Join-Path (Split-Path -Parent $PSScriptRoot) 'examples'

function New-AuthHeaders {
    param([string]$Username, [string]$Password)

    if ([string]::IsNullOrWhiteSpace($Password)) {
        throw "Set the password environment variable for $Username."
    }
    $credentials = [Text.Encoding]::UTF8.GetBytes("${Username}:$Password")
    @{ Authorization = 'Basic ' + [Convert]::ToBase64String($credentials) }
}

function Invoke-ApiPost {
    param([string]$Uri, [hashtable]$AuthHeaders, [hashtable]$Payload = @{})

    $headers = $AuthHeaders.Clone()
    $csrf = Invoke-RestMethod "$BaseUrl/api/csrf" -Headers $headers -SessionVariable session
    $headers[$csrf.headerName] = $csrf.token
    Invoke-RestMethod $Uri -Headers $headers -WebSession $session -Method Post @Payload
}

$operator = New-AuthHeaders 'operator' $env:OPERATOR_PASSWORD
$reviewer = New-AuthHeaders 'reviewer' $env:REVIEWER_PASSWORD
$batchUrl = "$BaseUrl/api/batches/$BusinessDate"
$internalPayload = @{ Form = @{ file = Get-Item -LiteralPath (Join-Path $examples 'internal.csv') } }
$channelPayload = @{ Form = @{ file = Get-Item -LiteralPath (Join-Path $examples 'channel.csv') } }

$internal = Invoke-ApiPost "$batchUrl/imports/INTERNAL" $operator $internalPayload
$channel = Invoke-ApiPost "$batchUrl/imports/CHANNEL" $operator $channelPayload
$duplicate = Invoke-ApiPost "$batchUrl/imports/INTERNAL" $operator $internalPayload
$conflict = Invoke-ApiPost "$batchUrl/imports/CHANNEL" $operator @{
    Form = $internalPayload.Form
    SkipHttpErrorCheck = $true
}
if ($conflict.status -ne 409 -or $conflict.code -ne 'STATEMENT_CONFLICT' -or
    $conflict.differences.added -ne 1 -or $conflict.differences.missing -ne 1 -or
    $conflict.differences.changed -ne 2) {
    throw 'Expected the original channel statement to be preserved with a conflict summary.'
}
$batch = Invoke-ApiPost "$batchUrl/run" $operator
if (!$duplicate.duplicate -or $batch.status -ne 'SUCCEEDED' -or $batch.differenceCount -ne 4) {
    throw 'Expected a duplicate import and four reconciled discrepancies.'
}

$discrepancies = Invoke-RestMethod "$batchUrl/discrepancies" -Headers $operator
$amountDifference = $discrepancies.items | Where-Object kind -eq 'AMOUNT_MISMATCH'
$caseUrl = "$BaseUrl/api/discrepancies/$($amountDifference.id)"
if ($amountDifference.status -eq 'OPEN') {
    $null = Invoke-ApiPost "$caseUrl/submit" $operator @{
        ContentType = 'application/json'
        Body = @{ note = '已核对原始渠道账单，差额为 0.01 元。' } | ConvertTo-Json -Compress
    }
}
$details = Invoke-RestMethod $caseUrl -Headers $reviewer
if ($details.discrepancy.status -eq 'IN_REVIEW') {
    $details = Invoke-ApiPost "$caseUrl/review" $reviewer @{
        ContentType = 'application/json'
        Body = @{ note = '复核差额和经办备注，演示差错单关闭。' } | ConvertTo-Json -Compress
    }
}
if ($details.discrepancy.status -ne 'CLOSED' -or $details.audit.Count -ne 2) {
    throw 'Expected a closed discrepancy with two audit events.'
}

@{
    newInternalImport = !$internal.duplicate
    newChannelImport = !$channel.duplicate
    duplicateImport = $duplicate.duplicate
    conflictDifferences = $conflict.differences
    batch = $batch
    discrepancyKinds = @($discrepancies.items.kind)
    reviewedCase = $details
} | ConvertTo-Json -Depth 8
