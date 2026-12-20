#Requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [ValidateSet('backup', 'restore-empty', 'restore-cleanup')]
    [string]$Action,
    [string]$Path,
    [string]$Project = 'bank-reconciliation-release',
    [string]$EnvFile,
    [switch]$AllowUnverified
)

$ErrorActionPreference = 'Stop'
$composeArgs = @('compose')
if ($EnvFile) {
    $composeArgs += @('--env-file', (Resolve-Path -LiteralPath $EnvFile).ProviderPath)
}
$composeArgs += @('-p', $Project, '-f', (Join-Path $PSScriptRoot 'compose.yaml'))
if ($AllowUnverified -and $Action -ne 'restore-empty') {
    throw '-AllowUnverified is only available for restore-empty.'
}
if ($Action -ne 'restore-cleanup') {
    if (!$Path) { throw '-Path is required for backup and restore-empty.' }
    $file = [IO.Path]::GetFullPath($Path, (Get-Location).ProviderPath)
    $checksum = "$file.sha256"
} elseif ($Path) {
    throw 'restore-cleanup does not take a SQL path.'
}

function Assert-RecoveryStopped {
    $running = & docker @composeArgs ps --status running --quiet app migrate
    if ($LASTEXITCODE -ne 0) { throw 'Could not determine whether the recovery app or migration is running.' }
    if ($running) { throw 'Stop the recovery app and wait for its migration to finish before restoring.' }
}

function New-PrivateStagingDirectory {
    param([string]$Parent)
    $directory = Join-Path $Parent ('.reconciliation-' + [guid]::NewGuid().ToString('N'))
    if ($IsWindows) {
        [IO.Directory]::CreateDirectory($directory) | Out-Null
    } else {
        & mkdir -m 700 -- $directory
        if ($LASTEXITCODE -ne 0) { throw 'Could not create a private staging directory.' }
    }
    $directory
}

function Confirm-BackupChecksum {
    param([IO.Stream]$Stream, [string]$ChecksumPath)
    try {
        $attributes = [IO.File]::GetAttributes($ChecksumPath)
    } catch [IO.FileNotFoundException], [IO.DirectoryNotFoundException] {
        if ($AllowUnverified) {
            Write-Warning 'Restoring a legacy backup without a checksum.'
            return
        }
        throw 'Backup checksum file is missing. Use -AllowUnverified only for a trusted legacy backup.'
    }
    if ($attributes -band [IO.FileAttributes]::Directory) { throw 'Backup checksum must be a regular file.' }
    $lines = [IO.File]::ReadAllLines($ChecksumPath)
    if ($lines.Length -ne 1 -or $lines[0] -notmatch '^\\?([0-9A-Fa-f]{64})([ \t]|$)') {
        throw 'Backup checksum file must contain exactly one valid SHA-256 record.'
    }
    $expected = $Matches[1]
    $actual = (Get-FileHash -Algorithm SHA256 -InputStream $Stream).Hash
    if ($actual -ine $expected) { throw 'Backup checksum does not match the selected SQL file.' }
    $Stream.Position = 0
}

function Invoke-MysqlTransfer {
    param([string]$Command, [IO.Stream]$Stream, [bool]$ReadFromDatabase, [string]$Shell = 'sh')

    $start = [Diagnostics.ProcessStartInfo]::new('docker')
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardOutput = $ReadFromDatabase
    $start.RedirectStandardInput = !$ReadFromDatabase
    foreach ($argument in ($composeArgs + @('exec', '-T', 'db', $Shell, '-ec', $Command))) {
        $start.ArgumentList.Add($argument)
    }
    $process = [Diagnostics.Process]::Start($start)
    try {
        if ($ReadFromDatabase) {
            $process.StandardOutput.BaseStream.CopyTo($Stream)
        } else {
            try { $Stream.CopyTo($process.StandardInput.BaseStream) }
            finally { $process.StandardInput.Close() }
        }
        $process.WaitForExit()
        if ($process.ExitCode -ne 0) {
            throw "MySQL transfer exited with code $($process.ExitCode)."
        }
    } finally {
        $process.Dispose()
    }
}

if ($Action -eq 'backup') {
    if ((Test-Path -LiteralPath $file) -or (Test-Path -LiteralPath $checksum)) {
        throw 'Backup destination already exists.'
    }
    $parent = [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($file)).FullName
    $directory = New-PrivateStagingDirectory $parent
    $temporary = Join-Path $directory 'backup.sql'
    $temporaryChecksum = Join-Path $directory 'backup.sha256'
    $checksumPublished = $false
    $backupPublished = $false
    try {
        $stream = [IO.File]::Open($temporary, [IO.FileMode]::CreateNew)
        try {
            Invoke-MysqlTransfer -Stream $stream -ReadFromDatabase $true -Command @'
export MYSQL_PWD="$(cat /run/secrets/mysql-root)"
exec mysqldump --protocol=socket -uroot --single-transaction --quick --no-tablespaces --set-gtid-purged=OFF --skip-add-drop-table --default-character-set=utf8mb4 bank_reconciliation
'@
            if ($stream.Length -eq 0) { throw 'MySQL returned an empty backup.' }
        } finally {
            $stream.Dispose()
        }
        $digest = (Get-FileHash -Algorithm SHA256 -LiteralPath $temporary).Hash.ToLowerInvariant()
        $filename = [IO.Path]::GetFileName($file)
        $label = $filename.Replace('\', '\\').Replace("`n", '\n').Replace("`r", '\r')
        $record = "$digest  $label"
        if ($label -cne $filename) { $record = '\' + $record }
        [IO.File]::WriteAllText($temporaryChecksum, "$record`n")
        [IO.File]::Move($temporaryChecksum, $checksum)
        $checksumPublished = $true
        [IO.File]::Move($temporary, $file)
        $backupPublished = $true
        Write-Output "Backup and SHA-256 saved to $file"
    } finally {
        if ($checksumPublished -and !$backupPublished) { [IO.File]::Delete($checksum) }
        [IO.File]::Delete($temporary)
        [IO.File]::Delete($temporaryChecksum)
        [IO.Directory]::Delete($directory)
    }
} elseif ($Action -eq 'restore-empty') {
    $directory = New-PrivateStagingDirectory ([IO.Path]::GetTempPath())
    $snapshot = Join-Path $directory 'backup.sql'
    try {
        $stream = [IO.FileStream]::new($snapshot, [IO.FileMode]::CreateNew, [IO.FileAccess]::ReadWrite,
            [IO.FileShare]::None, 1MB, [IO.FileOptions]::DeleteOnClose)
        try {
            $source = [IO.File]::OpenRead($file)
            try { $source.CopyTo($stream) }
            finally { $source.Dispose() }
            if ($stream.Length -eq 0) { throw 'The backup file is empty.' }
            $stream.Position = 0
            Confirm-BackupChecksum -Stream $stream -ChecksumPath $checksum
            Assert-RecoveryStopped
            $command = [IO.File]::ReadAllText((Join-Path $PSScriptRoot 'mysql/restore-backup.sh')).Replace("`r`n", "`n")
            Invoke-MysqlTransfer -Stream $stream -ReadFromDatabase $false -Command $command -Shell 'bash'
            Write-Output "Restored $file into the empty recovery database."
        } finally {
            $stream.Dispose()
        }
    } finally {
        [IO.Directory]::Delete($directory)
    }
} else {
    Assert-RecoveryStopped
    $command = [IO.File]::ReadAllText((Join-Path $PSScriptRoot 'mysql/restore-backup.sh')).Replace("`r`n", "`n")
    & docker @composeArgs exec -T db bash -ec $command -- cleanup
    if ($LASTEXITCODE -ne 0) { throw "MySQL recovery cleanup exited with code $LASTEXITCODE." }
}
