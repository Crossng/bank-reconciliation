#Requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [ValidatePattern('^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$')]
    [string]$Version,
    [string]$MysqlImage = 'mysql:8.4',
    [string]$NginxImage = 'nginx:stable-alpine'
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$output = (New-Item -ItemType Directory -Force (Join-Path $repo 'target/release')).FullName
$name = "bank-reconciliation-$Version-linux-amd64.tar.gz"
$destination = Join-Path $output $name
$checksumPath = "$destination.sha256"
if ((Test-Path -LiteralPath $destination) -or (Test-Path -LiteralPath $checksumPath)) {
    throw "Release $Version already exists at $output."
}

$platform = 'linux/amd64'
$app = "bank-reconciliation:${Version}"
$mysql = "bank-reconciliation-mysql:${Version}"
$nginx = "bank-reconciliation-nginx:${Version}"

function Get-LocalImageId([string]$Image) {
    $id = docker image inspect --platform $platform --format '{{.Id}}' $Image 2>$null
    if ($LASTEXITCODE -eq 0) { return $id }
}

$imageIds = [ordered]@{}
foreach ($image in @(
    @{ Source = $app; Target = $app },
    @{ Source = $MysqlImage; Target = $mysql },
    @{ Source = $NginxImage; Target = $nginx }
)) {
    $id = Get-LocalImageId $image.Source
    if (!$id) { throw "Missing local ${platform} image $($image.Source)." }
    $targetId = Get-LocalImageId $image.Target
    if ($targetId -and $targetId -ne $id) { throw "Image tag $($image.Target) already refers to another image." }
    if (!$targetId) {
        docker image tag $image.Source $image.Target
        if ($LASTEXITCODE -ne 0) { throw "Could not tag $($image.Source)." }
    }
    $imageIds[$image.Target] = $id
}

$suffix = [guid]::NewGuid().ToString('N')
$staging = (New-Item -ItemType Directory (Join-Path $output ".stage-$suffix")).FullName
$temporaryArchive = Join-Path $output ".archive-$suffix.tar.gz"
try {
    foreach ($file in @(
        'deploy/README.md', 'deploy/LAUNCH_CHECKLIST.md', 'deploy/compose.yaml',
        'deploy/db.ps1', 'deploy/db.sh', 'deploy/preflight.sh',
        'deploy/mysql/provision-accounts.sh', 'deploy/mysql/apply-runtime-grants.sh',
        'deploy/mysql/restore-backup.sh', 'deploy/nginx/default.conf'
    )) {
        $target = Join-Path $staging $file
        New-Item -ItemType Directory -Force (Split-Path -Parent $target) | Out-Null
        Copy-Item -LiteralPath (Join-Path $repo $file) -Destination $target
    }

    @("RECON_IMAGE_TAG=$Version", "MYSQL_IMAGE=$mysql", "NGINX_IMAGE=$nginx") |
        Set-Content -LiteralPath (Join-Path $staging 'release.env') -Encoding utf8
    [ordered]@{ version = $Version; platform = $platform; images = $imageIds } |
        ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $staging 'manifest.json') -Encoding utf8

    docker image save --platform $platform --output (Join-Path $staging 'images.tar') $app $mysql $nginx
    if ($LASTEXITCODE -ne 0) { throw 'Could not save the release images.' }
    tar -czf $temporaryArchive -C $staging .
    if ($LASTEXITCODE -ne 0) { throw 'Could not compress the release package.' }
    $hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $temporaryArchive).Hash.ToLowerInvariant()
    [IO.File]::Move($temporaryArchive, $destination)
    [IO.File]::WriteAllText($checksumPath, "$hash  $name`n")
    $destination
} finally {
    if (Test-Path -LiteralPath $temporaryArchive) { Remove-Item -LiteralPath $temporaryArchive }
    $resolvedStaging = (Resolve-Path -LiteralPath $staging).ProviderPath
    if ((Split-Path -Parent $resolvedStaging) -eq $output -and (Split-Path -Leaf $resolvedStaging) -eq ".stage-$suffix") {
        Remove-Item -LiteralPath $resolvedStaging -Recurse -Force
    }
}
