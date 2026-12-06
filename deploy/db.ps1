#Requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [ValidateSet('backup', 'restore-empty')]
    [string]$Action,
    [Parameter(Mandatory)]
    [string]$Path,
    [string]$Project = 'bank-reconciliation-release',
    [string]$EnvFile
)

$ErrorActionPreference = 'Stop'
$composeArgs = @('compose')
if ($EnvFile) {
    $composeArgs += @('--env-file', (Resolve-Path -LiteralPath $EnvFile).ProviderPath)
}
$composeArgs += @('-p', $Project, '-f', (Join-Path $PSScriptRoot 'compose.yaml'))
$file = [IO.Path]::GetFullPath($Path, (Get-Location).ProviderPath)

function Invoke-MysqlTransfer {
    param([string]$Command, [IO.Stream]$Stream, [bool]$ReadFromDatabase)

    $start = [Diagnostics.ProcessStartInfo]::new('docker')
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardOutput = $ReadFromDatabase
    $start.RedirectStandardInput = !$ReadFromDatabase
    foreach ($argument in ($composeArgs + @('exec', '-T', 'db', 'sh', '-ec', $Command))) {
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
    if ([IO.File]::Exists($file)) { throw 'Backup destination already exists.' }
    $temporary = Join-Path ([IO.Path]::GetDirectoryName($file)) ('.reconciliation-' + [guid]::NewGuid() + '.tmp')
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
        [IO.File]::Move($temporary, $file)
        Write-Output "Backup saved to $file"
    } finally {
        if ([IO.File]::Exists($temporary)) { [IO.File]::Delete($temporary) }
    }
} else {
    $running = & docker @composeArgs ps --status running --quiet app migrate
    if ($LASTEXITCODE -ne 0) { throw 'Could not determine whether the recovery app or migration is running.' }
    if ($running) { throw 'Stop the recovery app and wait for its migration to finish before restoring.' }
    $stream = [IO.File]::OpenRead($file)
    try {
        if ($stream.Length -eq 0) { throw 'The backup file is empty.' }
        Invoke-MysqlTransfer -Stream $stream -ReadFromDatabase $false -Command @'
export MYSQL_PWD="$(cat /run/secrets/mysql-root)"
tables=$(mysql --protocol=socket -uroot -NBe "SHOW TABLES" bank_reconciliation)
if [ -n "$tables" ]; then
    echo "Recovery database must be empty." >&2
    exit 2
fi
exec mysql --protocol=socket -uroot --default-character-set=utf8mb4 bank_reconciliation
'@
        Write-Output "Restored $file into the empty recovery database."
    } finally {
        $stream.Dispose()
    }
}
