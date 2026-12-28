#Requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [ValidatePattern('^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$')]
    [string]$Version,
    [string]$MysqlImage = 'mysql:8.4',
    [string]$NginxImage = 'nginx:stable-alpine',
    [string]$OutputDirectory
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$revision = git -C $repo rev-parse HEAD
if ($LASTEXITCODE -ne 0) { throw 'A Git checkout is required to identify the release source.' }
$sourceChanges = @(git -C $repo status --porcelain)
if ($LASTEXITCODE -ne 0 -or $sourceChanges.Count -ne 0) {
    throw 'Export from a clean Git worktree so the archive identifies the packaged source.'
}
if (!$OutputDirectory) { $OutputDirectory = Join-Path $repo 'target/release' }
$output = (New-Item -ItemType Directory -Force $OutputDirectory).FullName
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
$appRevision = docker image inspect --platform $platform --format '{{ index .Config.Labels "org.opencontainers.image.revision" }}' $app
if ($LASTEXITCODE -ne 0 -or $appRevision -cne $revision) {
    throw "Build $app with org.opencontainers.image.revision=$revision before export."
}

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
$temporaryChecksum = "$temporaryArchive.sha256"
$checksumPublished = $false
$archivePublished = $false
try {
    $materials = @(
        'deploy/README.md', 'deploy/LAUNCH_CHECKLIST.md', 'deploy/LOCAL_ACCEPTANCE.md', 'deploy/compose.yaml',
        'deploy/db.ps1', 'deploy/db.sh', 'deploy/preflight.sh',
        'deploy/mysql/provision-accounts.sh', 'deploy/mysql/apply-runtime-grants.sh',
        'deploy/mysql/restore-backup.sh', 'deploy/nginx/default.conf',
        'scripts/test-production-deployment.sh', 'scripts/test-restore-stress.sh'
    )
    foreach ($file in $materials) {
        $target = Join-Path $staging $file
        New-Item -ItemType Directory -Force (Split-Path -Parent $target) | Out-Null
        Copy-Item -LiteralPath (Join-Path $repo $file) -Destination $target
    }

    # The Linux acceptance commands source this file with Bash.
    $environment = @("RECON_IMAGE_TAG=$Version", "MYSQL_IMAGE=$mysql", "NGINX_IMAGE=$nginx")
    [IO.File]::WriteAllText((Join-Path $staging 'release.env'), (($environment -join "`n") + "`n"))
    [ordered]@{ version = $Version; platform = $platform; sourceCommit = $revision; images = $imageIds } |
        ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $staging 'manifest.json') -Encoding utf8

    docker image save --platform $platform --output (Join-Path $staging 'images.tar') $app $mysql $nginx
    if ($LASTEXITCODE -ne 0) { throw 'Could not save the release images.' }
    $checksums = foreach ($file in ($materials + @('release.env', 'manifest.json', 'images.tar'))) {
        $fileHash = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $staging $file)).Hash.ToLowerInvariant()
        "$fileHash  $file"
    }
    [IO.File]::WriteAllText((Join-Path $staging 'files.sha256'), (($checksums -join "`n") + "`n"))
    tar -czf $temporaryArchive -C $staging .
    if ($LASTEXITCODE -ne 0) { throw 'Could not compress the release package.' }
    $hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $temporaryArchive).Hash.ToLowerInvariant()
    [IO.File]::WriteAllText($temporaryChecksum, "$hash  $name`n")
    [IO.File]::Move($temporaryChecksum, $checksumPath)
    $checksumPublished = $true
    [IO.File]::Move($temporaryArchive, $destination)
    $archivePublished = $true
    $destination
} finally {
    if ($checksumPublished -and !$archivePublished) { [IO.File]::Delete($checksumPath) }
    if (Test-Path -LiteralPath $temporaryArchive) { Remove-Item -LiteralPath $temporaryArchive }
    if (Test-Path -LiteralPath $temporaryChecksum) { Remove-Item -LiteralPath $temporaryChecksum }
    $resolvedStaging = (Resolve-Path -LiteralPath $staging).ProviderPath
    if ((Split-Path -Parent $resolvedStaging) -eq $output -and (Split-Path -Leaf $resolvedStaging) -eq ".stage-$suffix") {
        Remove-Item -LiteralPath $resolvedStaging -Recurse -Force
    }
}
