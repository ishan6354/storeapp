#requires -Version 5.1
<#
.SYNOPSIS
    Exercises CorruptReplicaCleanupWorker in two separate StoreApp coordinator JVMs.

.DESCRIPTION
    Supply a disposable, one-chunk object which currently has exactly two AVAILABLE
    replicas, one on TargetNode and one on AlternateNode. The script:
      1. Stops the current coordinator processes.
      2. Backs up and corrupts the target replica, then marks it CORRUPT in PostgreSQL.
      3. Locks the alternate replica row in a separate PostgreSQL session.
      4. Starts coordinators on ports 8080 and 8084 with a short cleanup interval,
         disables ReplicaRepairWorker only in these test JVMs, and sets distinct
         PostgreSQL application_name values.
      5. Waits until BOTH coordinator JVMs have lock-waiting database sessions in
         a blocker chain rooted at the same alternate-replica row lock. One worker
         may be blocked directly by the gate while the other waits behind it.
      6. Releases the lock and verifies that one cleanup success was logged.
      7. Stops the test JVMs, restores the target's original bytes and AVAILABLE
         state, removes the temporary backup, then restarts both coordinators with
         the normal 60-second cleanup interval.

    The script intentionally retains the disposable object. After reviewing the
    result, delete it through the normal authenticated StoreApp API.

.NOTES
    Run from E:\storeapp in Windows PowerShell 5.1.
    The script expects Docker containers: postgres, redis,
    storeapp-storage-node-1/2/3; and target\application-0.0.1-SNAPSHOT.jar.
    It supports node columns such as storage_node_id or node_id whose stored
    values are the storage-node names used in -TargetNode/-AlternateNode.
#>

[CmdletBinding()]
param(
    [Parameter(Mandatory = $false)]
    [string]$ObjectId,

    [Parameter(Mandatory = $false)]
    [ValidateSet('storage-node-1', 'storage-node-2', 'storage-node-3')]
    [string]$TargetNode = 'storage-node-1',

    [Parameter(Mandatory = $false)]
    [ValidateSet('storage-node-1', 'storage-node-2', 'storage-node-3')]
    [string]$AlternateNode = 'storage-node-2',

    [Parameter(Mandatory = $false)]
    [ValidateRange(15, 180)]
    [int]$OverlapTimeoutSeconds = 60,

    [Parameter(Mandatory = $false)]
    [ValidateRange(15, 180)]
    [int]$CleanupTimeoutSeconds = 60
)

$ErrorActionPreference = 'Stop'

$Root = 'E:\storeapp'
$Jar = Join-Path $Root 'target\application-0.0.1-SNAPSHOT.jar'
$LogDirectory = Join-Path $Root 'logs\cleanup-coordinator-overlap'
$TestIntervalMs = 2000
$NormalIntervalMs = 60000
$GateSleepSeconds = 300
$RunTag = [Guid]::NewGuid().ToString('N').Substring(0, 10)
$GateApplicationName = "cleanup-overlap-gate-$RunTag"
$AppName8080 = "storeapp-cleanup-overlap-8080-$RunTag"
$AppName8084 = "storeapp-cleanup-overlap-8084-$RunTag"
$NodeContainers = @{
    'storage-node-1' = 'storeapp-storage-node-1'
    'storage-node-2' = 'storeapp-storage-node-2'
    'storage-node-3' = 'storeapp-storage-node-3'
}

$CoordinatorProcesses = @()
$GateJob = $null
$GatePid = $null
$GateReleased = $false
$CoordinatorsStoppedForTest = $false
$OverlapConfirmed = $false
$CleanupSuccessCount = 0
$TestError = $null
$BackupPathInContainer = $null
$TargetContainer = $null
$TargetFilePath = $null
$BackupCreated = $false
$TargetMarkedCorrupt = $false
$FixtureWasModified = $false
$SourceHash = $null
$ReplicaNodeColumn = $null

function Write-Section {
    param([string]$Title)
    Write-Host "`n========== $Title ==========" -ForegroundColor Cyan
}

function Invoke-DbText {
    param([Parameter(Mandatory = $true)][string]$Sql)

    $output = & docker exec postgres psql -U ishan -d storeapp -X -q -t -A -v ON_ERROR_STOP=1 -c $Sql 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "PostgreSQL command failed: $($output | Out-String)"
    }

    return (($output | Out-String).Trim())
}

function Test-DockerContainer {
    param([string]$Container)

    $result = & docker inspect -f '{{.State.Running}}' $Container 2>$null
    if ($LASTEXITCODE -ne 0 -or (($result | Out-String).Trim() -ne 'true')) {
        throw "Required Docker container '$Container' is not running."
    }
}

function Import-LocalDotEnv {
    $envFile = Join-Path $Root '.env'
    if (-not (Test-Path $envFile)) {
        throw "Missing $envFile. The coordinator environment cannot be loaded."
    }

    foreach ($line in Get-Content $envFile) {
        $trimmed = $line.Trim()
        if (-not $trimmed -or $trimmed.StartsWith('#')) { continue }
        if ($trimmed -match '^export\s+') {
            $trimmed = $trimmed -replace '^export\s+', ''
        }
        if ($trimmed -match '^([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
            $name = $Matches[1]
            $value = $Matches[2].Trim()
            if ($value.Length -ge 2) {
                if (($value.StartsWith('"') -and $value.EndsWith('"')) -or
                    ($value.StartsWith("'") -and $value.EndsWith("'"))) {
                    $value = $value.Substring(1, $value.Length - 2)
                }
            }
            Set-Item -Path ("Env:" + $name) -Value $value
        }
    }
}

function Get-PortOwnerPids {
    param([int]$Port)

    try {
        return @(Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction Stop |
            Select-Object -ExpandProperty OwningProcess -Unique)
    }
    catch {
        return @()
    }
}

function Stop-CoordinatorOnPort {
    param([int]$Port)

    $owners = Get-PortOwnerPids -Port $Port
    foreach ($owner in $owners) {
        $processInfo = Get-CimInstance Win32_Process -Filter "ProcessId = $owner" -ErrorAction SilentlyContinue
        if (-not $processInfo) { continue }
        if ($processInfo.CommandLine -notmatch 'application-0\.0\.1-SNAPSHOT\.jar') {
            throw "Port $Port is owned by PID $owner, but it is not the StoreApp application JAR. Refusing to stop it."
        }
        Write-Host "Stopping StoreApp coordinator on port $Port (PID $owner)..." -ForegroundColor Yellow
        Stop-Process -Id $owner -Force -ErrorAction Stop
    }

    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline) {
        if ((Get-PortOwnerPids -Port $Port).Count -eq 0) { return }
        Start-Sleep -Milliseconds 300
    }
    throw "Port $Port did not become free after stopping the coordinator."
}

function Start-Coordinator {
    param(
        [int]$Port,
        [int]$CleanupIntervalMs,
        [string]$ApplicationName = '',
        [switch]$DisableRepairWorker
    )

    $stamp = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
    $stdout = Join-Path $LogDirectory "coordinator-$Port-$stamp.out.log"
    $stderr = Join-Path $LogDirectory "coordinator-$Port-$stamp.err.log"

    $arguments = @(
        '-jar', $Jar,
        "--server.port=$Port",
        "--storeapp.replica-cleanup.interval-ms=$CleanupIntervalMs"
    )
    if ($ApplicationName) {
        $arguments += "--spring.datasource.hikari.data-source-properties.ApplicationName=$ApplicationName"
    }
    if ($DisableRepairWorker) {
        # The repair worker runs immediately at application startup. Disable it
        # for the isolated cleanup-overlap JVMs; normal restarts omit this flag.
        $arguments += '--storeapp.repair.enabled=false'
    }

    $process = Start-Process -FilePath 'java.exe' `
        -ArgumentList $arguments `
        -WorkingDirectory $Root `
        -RedirectStandardOutput $stdout `
        -RedirectStandardError $stderr `
        -PassThru

    Write-Host "Started coordinator port $Port (PID $($process.Id)); logs: $stdout" -ForegroundColor Green
    return [PSCustomObject]@{
        Port = $Port
        Process = $process
        Stdout = $stdout
        Stderr = $stderr
        ApplicationName = $ApplicationName
    }
}

function Wait-CoordinatorHealthy {
    param([int]$Port, [int]$TimeoutSeconds = 120)

    $url = "http://localhost:$Port/actuator/health"
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $health = Invoke-RestMethod -Uri $url -Method Get -TimeoutSec 3 -ErrorAction Stop
            if ($health.status -eq 'UP') {
                Write-Host "Coordinator $Port health: UP" -ForegroundColor Green
                return
            }
        }
        catch { }
        Start-Sleep -Seconds 2
    }
    throw "Coordinator on port $Port did not become healthy. Check its logs."
}

function Get-CoordinatorWaitChainRows {
    param([int]$BlockerPid)

    # Follow PostgreSQL's lock-wait graph from each coordinator session.
    # This handles both cases:
    #   coordinator A -> overlap gate
    #   coordinator B -> coordinator A -> overlap gate
    # The second coordinator may be blocked on an object row held by the
    # first coordinator, rather than directly on the gate's alternate row.
    $sql = @"
WITH RECURSIVE lock_walk AS (
    SELECT
        a.pid AS origin_pid,
        a.application_name AS origin_name,
        a.pid AS current_pid,
        ARRAY[a.pid]::integer[] AS pid_path,
        0 AS depth
    FROM pg_stat_activity a
    WHERE a.application_name IN ('$AppName8080', '$AppName8084')
      AND a.wait_event_type = 'Lock'
      AND a.state = 'active'

    UNION ALL

    SELECT
        w.origin_pid,
        w.origin_name,
        blocker.pid AS current_pid,
        w.pid_path || blocker.pid,
        w.depth + 1
    FROM lock_walk w
    CROSS JOIN LATERAL unnest(pg_blocking_pids(w.current_pid)) AS blocker(pid)
    WHERE w.depth < 6
      AND NOT (blocker.pid = ANY(w.pid_path))
)
SELECT DISTINCT
    origin_name || '|' || origin_pid::text || '|' || array_to_string(pid_path, '->')
FROM lock_walk
WHERE current_pid = $BlockerPid
ORDER BY 1;
"@

    $result = Invoke-DbText -Sql $sql
    if (-not $result) { return @() }

    $rows = @()
    foreach ($line in ($result -split "`r?`n")) {
        $parts = $line.Trim() -split '\|', 3
        if ($parts.Count -eq 3) {
            $rows += [PSCustomObject]@{
                ApplicationName = $parts[0]
                ProcessId = [int]$parts[1]
                WaitChain = $parts[2]
            }
        }
    }
    return $rows
}

function Release-Gate {
    if ($script:GateReleased) { return }

    try {
        # Target by unique application_name as a fallback if the gate PID was
        # not captured before an earlier error interrupted the test.
        $result = Invoke-DbText -Sql "SELECT pid::text || '|' || pg_terminate_backend(pid)::text FROM pg_stat_activity WHERE application_name = '$GateApplicationName' AND pid <> pg_backend_pid();"
        if ($result) {
            Write-Host "Released PostgreSQL overlap gate: $result" -ForegroundColor Yellow
        }
    }
    catch {
        Write-Warning "Could not terminate the PostgreSQL overlap gate directly: $_"
    }

    if ($script:GateJob) {
        try {
            if ($script:GateJob.State -eq 'Running') {
                Stop-Job -Job $script:GateJob -ErrorAction SilentlyContinue
            }
            Remove-Job -Job $script:GateJob -Force -ErrorAction SilentlyContinue
        }
        catch { }
    }

    $script:GateReleased = $true
}

function Get-ReplicaStatus {
    param([string]$NodeName)
    $sql = "SELECT status::text FROM object_chunk_replicas WHERE object_id = '$ObjectId' AND $ReplicaNodeColumn = '$NodeName';"
    return Invoke-DbText -Sql $sql
}

function Get-ObjectCounts {
    $sql = @"
SELECT
  (SELECT COUNT(*) FROM object_chunks WHERE object_id = '$ObjectId')::text || '|' ||
  (SELECT COUNT(*) FROM object_chunk_replicas WHERE object_id = '$ObjectId')::text;
"@
    return Invoke-DbText -Sql $sql
}

function Clear-TestReplicaLeases {
    # The test workers are stopped before this runs. Clear any operation leases
    # they may have left on the two disposable replica rows after an interrupted
    # overlap attempt. Only columns that actually exist in this schema are used.
    $leaseColumnNames = @(
        'repair_lease_token', 'repair_lease_until',
        'verification_lease_token', 'verification_lease_until',
        'cleanup_lease_token', 'cleanup_lease_until'
    )

    $columnsText = Invoke-DbText -Sql @"
SELECT column_name
FROM information_schema.columns
WHERE table_schema = 'public'
  AND table_name = 'object_chunk_replicas'
  AND column_name IN ('$($leaseColumnNames -join "','")')
ORDER BY column_name;
"@

    $presentColumns = @($columnsText -split "`r?`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    if ($presentColumns.Count -eq 0) {
        Write-Warning 'No recognized operation-lease columns were found; lease cleanup was skipped.'
        return
    }

    $assignments = @($presentColumns | ForEach-Object { "$_ = NULL" })
    $sql = @"
UPDATE object_chunk_replicas
SET $($assignments -join ', ')
WHERE object_id = '$ObjectId'
  AND $ReplicaNodeColumn IN ('$TargetNode', '$AlternateNode');
SELECT 'LEASES_CLEARED';
"@
    $result = Invoke-DbText -Sql $sql
    if ($result -notmatch 'LEASES_CLEARED') {
        throw "Could not confirm operation-lease cleanup. Result: $result"
    }
    Write-Host ("Cleared disposable replica operation-lease fields: " + ($presentColumns -join ', ')) -ForegroundColor Yellow
}

function Get-LogCleanupSuccessCount {
    $allFiles = @()
    foreach ($entry in $CoordinatorProcesses) {
        if (Test-Path $entry.Stdout) { $allFiles += $entry.Stdout }
        if (Test-Path $entry.Stderr) { $allFiles += $entry.Stderr }
    }
    if (-not $allFiles) { return 0 }

    $matches = Select-String -Path $allFiles `
        -SimpleMatch 'Successfully cleaned corrupted replica using verified alternate node' `
        -ErrorAction SilentlyContinue
    if ($matches) { return @($matches).Count }
    return 0
}

function Show-TestLogTail {
    foreach ($entry in $CoordinatorProcesses) {
        Write-Host "`n--- Coordinator $($entry.Port) stdout (last 35 lines) ---" -ForegroundColor DarkCyan
        if (Test-Path $entry.Stdout) { Get-Content $entry.Stdout -Tail 35 }
        Write-Host "--- Coordinator $($entry.Port) stderr (last 20 lines) ---" -ForegroundColor DarkCyan
        if (Test-Path $entry.Stderr) { Get-Content $entry.Stderr -Tail 20 }
    }
}

# ------------------------------ PRE-FLIGHT ------------------------------

try {
if (-not (Test-Path $Root)) { throw "StoreApp root not found: $Root" }
Set-Location $Root
if (-not (Test-Path $Jar)) { throw "Coordinator JAR not found: $Jar" }
if ($TargetNode -eq $AlternateNode) { throw 'TargetNode and AlternateNode must be different.' }
if (-not $ObjectId) { $ObjectId = Read-Host 'Disposable one-chunk StoreApp object UUID' }
if ($ObjectId -notmatch '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$') {
    throw 'ObjectId must be a valid UUID.'
}

New-Item -ItemType Directory -Path $LogDirectory -Force | Out-Null
Import-LocalDotEnv

Write-Section 'PRE-FLIGHT CHECKS'
foreach ($container in @('postgres', 'redis', $NodeContainers['storage-node-1'], $NodeContainers['storage-node-2'], $NodeContainers['storage-node-3'])) {
    Test-DockerContainer -Container $container
    Write-Host "$container is running." -ForegroundColor Green
}

$columnsText = Invoke-DbText -Sql @"
SELECT column_name
FROM information_schema.columns
WHERE table_schema = 'public'
  AND table_name = 'object_chunk_replicas'
ORDER BY ordinal_position;
"@
$columns = @($columnsText -split "`r?`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ })
$ReplicaNodeColumn = @('storage_node_id', 'node_id', 'storage_node', 'node_name', 'storage_node_name') |
    Where-Object { $columns -contains $_ } |
    Select-Object -First 1
if (-not $ReplicaNodeColumn) {
    throw "Could not identify the node column in object_chunk_replicas. Columns found: $($columns -join ', ')"
}
Write-Host "Replica node column: $ReplicaNodeColumn"

$existingCorruptCount = Invoke-DbText -Sql "SELECT COUNT(*)::text FROM object_chunk_replicas WHERE status = 'CORRUPT';"
if ($existingCorruptCount -ne '0') {
    throw "Found $existingCorruptCount pre-existing CORRUPT replica row(s). Resolve them first so this run can attribute cleanup logs unambiguously. No fixture changes were made."
}

$objectSummarySql = @"
SELECT o.status::text || '|' ||
       (SELECT COUNT(*) FROM object_chunks c WHERE c.object_id = o.id)::text || '|' ||
       (SELECT COUNT(*) FROM object_chunk_replicas r WHERE r.object_id = o.id)::text || '|' ||
       (SELECT COUNT(*) FROM object_chunk_replicas r WHERE r.object_id = o.id AND r.status = 'AVAILABLE')::text
FROM objects o
WHERE o.id = '$ObjectId';
"@
$objectSummary = Invoke-DbText -Sql $objectSummarySql
if ($objectSummary -ne 'ACTIVE|1|2|2') {
    throw "Expected a disposable ACTIVE object with exactly one chunk and two AVAILABLE replicas. Found: '$objectSummary'. No fixture changes were made."
}

$replicaRowsSql = "SELECT ${ReplicaNodeColumn}::text || '|' || status::text FROM object_chunk_replicas WHERE object_id = '$ObjectId' ORDER BY $ReplicaNodeColumn;"
$replicaRows = Invoke-DbText -Sql $replicaRowsSql
$expectedTarget = "$TargetNode|AVAILABLE"
$expectedAlternate = "$AlternateNode|AVAILABLE"
$replicaLineArray = @($replicaRows -split "`r?`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ })
if ($replicaLineArray.Count -ne 2 -or $replicaLineArray -notcontains $expectedTarget -or $replicaLineArray -notcontains $expectedAlternate) {
    throw "Replica placement must be exactly TargetNode=$expectedTarget and AlternateNode=$expectedAlternate. Found: $($replicaLineArray -join '; '). No fixture changes were made."
}

$TargetContainer = $NodeContainers[$TargetNode]
$AlternateContainer = $NodeContainers[$AlternateNode]
$TargetFilePath = "/storage/$ObjectId/chunk-1.bin"
$BackupPathInContainer = "/storage/.cleanup-overlap-backup-$ObjectId-$RunTag.bin"

$targetExists = & docker exec $TargetContainer sh -c "test -f '$TargetFilePath' && echo PRESENT || echo ABSENT"
if (($targetExists | Out-String).Trim() -ne 'PRESENT') { throw "Target replica file is missing on $TargetNode." }
$alternateExists = & docker exec $AlternateContainer sh -c "test -f '$TargetFilePath' && echo PRESENT || echo ABSENT"
if (($alternateExists | Out-String).Trim() -ne 'PRESENT') { throw "Alternate replica file is missing on $AlternateNode." }

$sourceTemp = Join-Path $env:TEMP "storeapp-cleanup-source-$RunTag.bin"
try {
    & docker cp "${AlternateContainer}:$TargetFilePath" $sourceTemp | Out-Null
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path $sourceTemp)) { throw 'Could not copy the alternate replica for its baseline checksum.' }
    $SourceHash = (Get-FileHash -Path $sourceTemp -Algorithm SHA256).Hash
}
finally {
    Remove-Item $sourceTemp -Force -ErrorAction SilentlyContinue
}

$targetBaselineTemp = Join-Path $env:TEMP "storeapp-cleanup-target-baseline-$RunTag.bin"
try {
    & docker cp "${TargetContainer}:$TargetFilePath" $targetBaselineTemp | Out-Null
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path $targetBaselineTemp)) { throw 'Could not copy the target replica for its baseline checksum.' }
    $targetBaselineHash = (Get-FileHash -Path $targetBaselineTemp -Algorithm SHA256).Hash
}
finally {
    Remove-Item $targetBaselineTemp -Force -ErrorAction SilentlyContinue
}
if ($targetBaselineHash -ne $SourceHash) {
    throw "Target and alternate replicas do not match before the test. Target=$targetBaselineHash Alternate=$SourceHash. Use a fresh, healthy disposable object."
}
Write-Host "Preconditions passed. Both replicas have SHA256: $SourceHash" -ForegroundColor Green

# Stop both existing coordinators before introducing the corrupt candidate.
Write-Section 'STOP EXISTING COORDINATORS'
$CoordinatorsStoppedForTest = $true
Stop-CoordinatorOnPort -Port 8080
Stop-CoordinatorOnPort -Port 8084

# Backup the original target file, then deliberately make its checksum invalid.
Write-Section 'PREPARE DISPOSABLE CORRUPT-REPLICA CANDIDATE'
$backupCheck = & docker exec $TargetContainer sh -c "test -e '$BackupPathInContainer' && echo EXISTS || echo ABSENT"
if (($backupCheck | Out-String).Trim() -ne 'ABSENT') { throw 'Unexpected backup path collision.' }

$backupCommand = "cp '$TargetFilePath' '$BackupPathInContainer'"
& docker exec $TargetContainer sh -c $backupCommand
if ($LASTEXITCODE -ne 0) { throw "Failed to back up the target file on $TargetNode." }
$BackupCreated = $true

$corruptCommand = "printf '\nSTOREAPP-CLEANUP-OVERLAP-TEST-CORRUPTION-$RunTag\n' >> '$TargetFilePath'"
& docker exec $TargetContainer sh -c $corruptCommand
if ($LASTEXITCODE -ne 0) { throw "Failed to corrupt the target file on $TargetNode. Original backup was retained." }
$FixtureWasModified = $true

$markCorruptSql = @"
WITH changed AS (
    UPDATE object_chunk_replicas
       SET status = 'CORRUPT'
     WHERE object_id = '$ObjectId'
       AND $ReplicaNodeColumn = '$TargetNode'
       AND status = 'AVAILABLE'
    RETURNING 1
)
SELECT COUNT(*)::text FROM changed;
"@
$changedCount = Invoke-DbText -Sql $markCorruptSql
if ($changedCount -ne '1') {
    throw "Expected to mark exactly one target replica CORRUPT; database updated $changedCount rows."
}
$TargetMarkedCorrupt = $true
Write-Host "Prepared candidate: object=$ObjectId, corrupt=$TargetNode, verified alternate candidate=$AlternateNode" -ForegroundColor Green

# -------------------------- DATABASE LOCK GATE --------------------------

Write-Section 'ARM OVERLAP GATE'
$gateSql = @"
SET application_name = '$GateApplicationName';
BEGIN;
SELECT 1
  FROM object_chunk_replicas
 WHERE object_id = '$ObjectId'
   AND $ReplicaNodeColumn = '$AlternateNode'
   AND status = 'AVAILABLE'
 FOR UPDATE;
SELECT pg_sleep($GateSleepSeconds);
COMMIT;
"@

$GateJob = Start-Job -ScriptBlock {
    param($SqlText)
    & docker exec postgres psql -U ishan -d storeapp -X -q -v ON_ERROR_STOP=1 -c $SqlText
    if ($LASTEXITCODE -ne 0) { throw 'PostgreSQL overlap-gate session failed.' }
} -ArgumentList $gateSql

$gateDeadline = (Get-Date).AddSeconds(20)
while ((Get-Date) -lt $gateDeadline) {
    $gatePidText = Invoke-DbText -Sql "SELECT pid::text FROM pg_stat_activity WHERE application_name = '$GateApplicationName' AND state = 'active' ORDER BY backend_start DESC LIMIT 1;"
    if ($gatePidText -match '^\d+$') {
        $GatePid = [int]$gatePidText
        break
    }
    if ($GateJob.State -eq 'Failed' -or $GateJob.State -eq 'Completed') {
        Receive-Job -Job $GateJob -ErrorAction SilentlyContinue | Out-Host
        throw 'The PostgreSQL overlap gate exited before acquiring the alternate replica row lock.'
    }
    Start-Sleep -Milliseconds 300
}
if (-not $GatePid) { throw 'Could not confirm the PostgreSQL gate session.' }
Write-Host "Gate backend PID: $GatePid. Alternate replica row is held until the test releases the gate." -ForegroundColor Green

# ----------------------------- RUN WORKERS ------------------------------

Write-Section 'START TWO COORDINATOR JVMs'
$CoordinatorProcesses += Start-Coordinator -Port 8080 -CleanupIntervalMs $TestIntervalMs -ApplicationName $AppName8080 -DisableRepairWorker
$CoordinatorProcesses += Start-Coordinator -Port 8084 -CleanupIntervalMs $TestIntervalMs -ApplicationName $AppName8084 -DisableRepairWorker
Wait-CoordinatorHealthy -Port 8080
Wait-CoordinatorHealthy -Port 8084

Write-Section 'WAIT FOR BOTH SCHEDULED WORKERS IN THE SAME LOCK-WAIT CHAIN'
Write-Host 'Waiting for lock-waiting sessions from BOTH coordinators whose blocker chain reaches the alternate-replica gate...' -ForegroundColor Yellow
$overlapDeadline = (Get-Date).AddSeconds($OverlapTimeoutSeconds)
$waitChainRows = @()
while ((Get-Date) -lt $overlapDeadline) {
    $waitChainRows = @(Get-CoordinatorWaitChainRows -BlockerPid $GatePid)
    $waitingNames = @($waitChainRows | Select-Object -ExpandProperty ApplicationName -Unique)
    $has8080 = $waitingNames -contains $AppName8080
    $has8084 = $waitingNames -contains $AppName8084
    if ($has8080 -and $has8084) {
        $OverlapConfirmed = $true
        break
    }
    Start-Sleep -Milliseconds 500
}

if ($OverlapConfirmed) {
    Write-Host 'OVERLAP CONFIRMED: both coordinator JVMs had simultaneous lock-waiting sessions connected to the same alternate-replica gate.' -ForegroundColor Green
    foreach ($row in $waitChainRows) {
        Write-Host ("{0} PID={1} wait chain: {2}" -f $row.ApplicationName, $row.ProcessId, $row.WaitChain)
    }
}
else {
    Write-Warning 'Could not confirm both coordinator JVMs in the same lock-wait chain.'
    foreach ($row in $waitChainRows) {
        Write-Host ("{0} PID={1} wait chain: {2}" -f $row.ApplicationName, $row.ProcessId, $row.WaitChain)
    }
    $diagnosticSql = @"
SELECT application_name || '|' || pid::text || '|' ||
       COALESCE(wait_event_type, '') || '|' || COALESCE(wait_event, '') || '|' ||
       COALESCE(array_to_string(pg_blocking_pids(pid), ','), '')
FROM pg_stat_activity
WHERE application_name IN ('$AppName8080', '$AppName8084')
ORDER BY application_name;
"@
    $diagnostic = Invoke-DbText -Sql $diagnosticSql
    Write-Host 'Coordinator PostgreSQL session diagnostics:'
    Write-Host $diagnostic
    Write-Warning 'The gate will be released; cleanup may still run, but the scheduled-worker overlap result will be INCONCLUSIVE.'
}

# Releasing this row lock lets the two real scheduler transactions serialize.
Release-Gate

Write-Section 'VERIFY CLEANUP RESULT'
$cleanupDeadline = (Get-Date).AddSeconds($CleanupTimeoutSeconds)
while ((Get-Date) -lt $cleanupDeadline) {
    $CleanupSuccessCount = Get-LogCleanupSuccessCount
    if ($CleanupSuccessCount -ge 1) { break }
    Start-Sleep -Seconds 1
}

$targetFinalStatus = Get-ReplicaStatus -NodeName $TargetNode
$alternateFinalStatus = Get-ReplicaStatus -NodeName $AlternateNode
$finalCounts = Get-ObjectCounts

Write-Host "Cleanup success log count: $CleanupSuccessCount"
Write-Host "Target replica status: $targetFinalStatus"
Write-Host "Alternate replica status: $alternateFinalStatus"
Write-Host "Object chunks|replica rows: $finalCounts"

$targetPhysical = & docker exec $TargetContainer sh -c "test -f '$TargetFilePath' && echo PRESENT || echo ABSENT"
$targetPhysical = ($targetPhysical | Out-String).Trim()
$targetHash = $null
if ($targetPhysical -eq 'PRESENT') {
    $targetTemp = Join-Path $env:TEMP "storeapp-cleanup-target-$RunTag.bin"
    try {
        & docker cp "${TargetContainer}:$TargetFilePath" $targetTemp | Out-Null
        if ($LASTEXITCODE -eq 0 -and (Test-Path $targetTemp)) {
            $targetHash = (Get-FileHash -Path $targetTemp -Algorithm SHA256).Hash
        }
    }
    finally {
        Remove-Item $targetTemp -Force -ErrorAction SilentlyContinue
    }
}
Write-Host "Target physical file: $targetPhysical"
if ($targetHash) { Write-Host "Target SHA256: $targetHash" }

$cleanupLoggedExactlyOnce = ($CleanupSuccessCount -eq 1)
$targetTransitioned = ($targetFinalStatus -match '^(MISSING|AVAILABLE)$')
$alternateUnchanged = ($alternateFinalStatus -eq 'AVAILABLE')
$physicalStateAcceptable = (($targetFinalStatus -eq 'MISSING' -and $targetPhysical -eq 'ABSENT') -or ($targetPhysical -eq 'PRESENT' -and $targetHash -eq $SourceHash))

if ($OverlapConfirmed -and $cleanupLoggedExactlyOnce -and $targetTransitioned -and $alternateUnchanged -and $physicalStateAcceptable) {
    Write-Host "`nRESULT: PASS — both scheduled workers overlapped on the same replica row, and exactly one cleanup operation succeeded." -ForegroundColor Green
}
else {
    Write-Warning "`nRESULT: INCONCLUSIVE/FAILED — review the log tails and database state below."
    Write-Host "Overlap confirmed: $OverlapConfirmed"
    Write-Host "Exactly one cleanup-success log: $cleanupLoggedExactlyOnce"
    Write-Host "Target transitioned from CORRUPT: $targetTransitioned"
    Write-Host "Alternate remained AVAILABLE: $alternateUnchanged"
    Write-Host "Target physical state acceptable: $physicalStateAcceptable"
}

Show-TestLogTail

}

# ---------------------------- FINAL RESTORE -----------------------------

finally {
    # Always release the DB lock before stopping/restarting services.
    Release-Gate

    # Stop only the test JVMs we started, using their exact process IDs.
    foreach ($entry in $CoordinatorProcesses) {
        if ($entry.Process -and -not $entry.Process.HasExited) {
            try { Stop-Process -Id $entry.Process.Id -Force -ErrorAction SilentlyContinue } catch { }
        }
    }

    # Once the two test JVMs are stopped, no worker can still own these
    # disposable rows. Remove any lease metadata left by a timed-out attempt.
    if ($ObjectId -and $ReplicaNodeColumn) {
        try { Clear-TestReplicaLeases }
        catch { Write-Warning "Could not clear all disposable replica leases: $_" }
    }

    # Restore the disposable target to its original healthy state before
    # restarting coordinators. This handles cleanup deletion, repair recreation,
    # and a cleanup attempt that did not complete.
    if ($BackupCreated -and $TargetContainer -and $TargetFilePath) {
        $restoreTemp = Join-Path $env:TEMP "storeapp-cleanup-restore-$RunTag.bin"
        try {
            $backupExists = & docker exec $TargetContainer sh -c "test -f '$BackupPathInContainer' && echo PRESENT || echo ABSENT"
            if (($backupExists | Out-String).Trim() -ne 'PRESENT') {
                throw "Original replica backup is missing at $TargetContainer`:$BackupPathInContainer"
            }

            $currentTargetExists = & docker exec $TargetContainer sh -c "test -f '$TargetFilePath' && echo PRESENT || echo ABSENT"
            $currentTargetExists = ($currentTargetExists | Out-String).Trim()
            $currentTargetHash = $null

            if ($currentTargetExists -eq 'PRESENT') {
                & docker cp "${TargetContainer}:$TargetFilePath" $restoreTemp | Out-Null
                if ($LASTEXITCODE -eq 0 -and (Test-Path $restoreTemp)) {
                    $currentTargetHash = (Get-FileHash -Path $restoreTemp -Algorithm SHA256).Hash
                }
            }

            if ($currentTargetHash -ne $SourceHash) {
                $restoreCommand = "cp '$BackupPathInContainer' '$TargetFilePath'"
                & docker exec $TargetContainer sh -c $restoreCommand
                if ($LASTEXITCODE -ne 0) {
                    throw 'Could not restore the original target bytes from the container backup.'
                }
            }

            Remove-Item $restoreTemp -Force -ErrorAction SilentlyContinue
            & docker cp "${TargetContainer}:$TargetFilePath" $restoreTemp | Out-Null
            if ($LASTEXITCODE -ne 0 -or -not (Test-Path $restoreTemp)) {
                throw 'Could not verify the restored target replica.'
            }

            $restoredHash = (Get-FileHash -Path $restoreTemp -Algorithm SHA256).Hash
            if ($restoredHash -ne $SourceHash) {
                throw "Restored target checksum mismatch. Expected $SourceHash, received $restoredHash."
            }

            $restoreStatusSql = @"
WITH updated AS (
    UPDATE object_chunk_replicas
       SET status = 'AVAILABLE'
     WHERE object_id = '$ObjectId'
       AND $ReplicaNodeColumn = '$TargetNode'
       AND status IN ('CORRUPT', 'MISSING')
    RETURNING status
)
SELECT status::text FROM updated
UNION ALL
SELECT status::text
  FROM object_chunk_replicas
 WHERE object_id = '$ObjectId'
   AND $ReplicaNodeColumn = '$TargetNode'
   AND NOT EXISTS (SELECT 1 FROM updated);
"@
            $restoredStatus = Invoke-DbText -Sql $restoreStatusSql
            if ($restoredStatus -ne 'AVAILABLE') {
                throw "Could not return the target replica metadata to AVAILABLE. Current result: $restoredStatus"
            }

            & docker exec $TargetContainer sh -c "rm -f '$BackupPathInContainer'"
            if ($LASTEXITCODE -ne 0) {
                throw 'Target is healthy, but the temporary backup file could not be removed.'
            }

            $BackupCreated = $false
            Write-Host 'Original target bytes and AVAILABLE metadata restored; temporary backup removed.' -ForegroundColor Green
        }
        catch {
            Write-Warning "Could not fully restore the disposable target automatically: $_"
            Write-Warning ("Retain and do not delete the object until the backup is handled: " + $TargetContainer + ":" + $BackupPathInContainer)
        }
        finally {
            Remove-Item $restoreTemp -Force -ErrorAction SilentlyContinue
        }
    }

    if ($CoordinatorsStoppedForTest) {
        try {
            $deadline = (Get-Date).AddSeconds(30)
            while ((Get-Date) -lt $deadline) {
                $p8080 = Get-PortOwnerPids -Port 8080
                $p8084 = Get-PortOwnerPids -Port 8084
                if ($p8080.Count -eq 0 -and $p8084.Count -eq 0) { break }
                Start-Sleep -Milliseconds 300
            }

            Write-Section 'RESTART COORDINATORS WITH NORMAL SETTINGS'
            $normal8080 = Start-Coordinator -Port 8080 -CleanupIntervalMs $NormalIntervalMs
            $normal8084 = Start-Coordinator -Port 8084 -CleanupIntervalMs $NormalIntervalMs
            Wait-CoordinatorHealthy -Port 8080
            Wait-CoordinatorHealthy -Port 8084
            Write-Host 'Both coordinators are running again with the normal 60-second cleanup interval.' -ForegroundColor Green
        }
        catch {
            Write-Warning "Could not fully restart the coordinator pair automatically: $_"
            Write-Warning 'Use the normal StoreApp startup procedure to restore coordinator ports 8080 and 8084.'
        }
    }

    if ($BackupCreated) {
        $backupExists = & docker exec $TargetContainer sh -c "test -f '$BackupPathInContainer' && echo PRESENT || echo ABSENT" 2>$null
        if (($backupExists | Out-String).Trim() -eq 'PRESENT') {
            Write-Warning ("Original target file backup retained at " + $TargetContainer + ":" + $BackupPathInContainer)
            Write-Warning 'Keep this backup until the disposable object has been verified and deleted through the normal API.'
        }
    }

    if ($GateJob) {
        Remove-Job -Job $GateJob -Force -ErrorAction SilentlyContinue
    }
}
