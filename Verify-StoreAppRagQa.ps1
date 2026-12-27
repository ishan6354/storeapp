<#
StoreApp RAG Q&A verification script (Windows PowerShell 5.1)

Tasks:
  Python             Run the complete Python RAG pytest suite.
  Live               Create a real RAG_QUESTION job and verify answer + sources.
  NoEvidence         Create a job with an empty object scope and verify no-evidence response.
  InsufficientEvidence Ask an unanswerable question about a selected published document; verify abstention.
  MultiCoordinator   Verify coordinators 8080/8084 share one job and it is claimed once.
  Recovery           Stop the only coordinator after a job becomes RUNNING, then verify 8084
                     recovers the expired lease and completes the job.

Authentication:
  For API tasks, the script securely prompts for the browser Cookie header.
  Do not paste session cookies or CSRF tokens into chat or commit them to files.

Recovery mode is intentionally disruptive: it force-stops the Java process listening on
-CoordinatorPortToStop after checking the process identity. Use only in local development.
#>

[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("Python", "Live", "NoEvidence", "InsufficientEvidence", "MultiCoordinator", "Recovery")]
    [string]$Task,

    [string]$RepoRoot = "E:\storeapp",
    [string]$BaseUrl = "http://localhost:8080",
    [string]$SecondBaseUrl = "http://localhost:8084",

    [string]$ObjectId,
    [string]$Question,
    [ValidateRange(1, 100)]
    [int]$TopK = 5,

    [ValidateRange(30, 1800)]
    [int]$TimeoutSeconds = 600,
    [ValidateRange(5, 120)]
    [int]$QueueTimeoutSeconds = 30,
    [ValidateRange(1, 10)]
    [int]$PollSeconds = 2,

    [string]$CsrfHeaderName = "X-XSRF-TOKEN",
    [ValidateRange(1, 65535)]
    [int]$CoordinatorPortToStop = 8080
)

$ErrorActionPreference = "Stop"

function Write-Section {
    param([string]$Message)
    Write-Host "`n============================================================" -ForegroundColor Cyan
    Write-Host $Message -ForegroundColor Cyan
    Write-Host "============================================================" -ForegroundColor Cyan
}

function Get-RepoRoot {
    param([string]$Path)
    if (-not (Test-Path -LiteralPath $Path -PathType Container)) {
        throw "Repository folder not found: $Path"
    }
    return (Resolve-Path -LiteralPath $Path).Path
}

function ConvertFrom-SecureText {
    param([System.Security.SecureString]$SecureValue)
    $pointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($SecureValue)
    try {
        return [Runtime.InteropServices.Marshal]::PtrToStringBSTR($pointer)
    }
    finally {
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($pointer)
    }
}

function New-AuthenticatedApiSession {
    param(
        [string]$Url,
        [string]$CsrfHeader
    )

    $uri = [Uri]$Url
    $secureCookieHeader = Read-Host -Prompt "Paste the browser Cookie header for the logged-in StoreApp session" -AsSecureString
    $cookieHeader = ConvertFrom-SecureText -SecureValue $secureCookieHeader
    if ([string]::IsNullOrWhiteSpace($cookieHeader)) {
        throw "A logged-in session Cookie header is required for API verification."
    }

    $cookieValues = @{}
    foreach ($part in ($cookieHeader -split ';')) {
        $pair = $part.Trim()
        if ([string]::IsNullOrWhiteSpace($pair)) { continue }
        $separator = $pair.IndexOf('=')
        if ($separator -le 0) { continue }
        $name = $pair.Substring(0, $separator).Trim()
        $value = $pair.Substring($separator + 1).Trim()
        $cookieValues[$name] = $value
    }

    if ($cookieValues.Count -eq 0) {
        throw "The supplied Cookie header did not contain any name=value pairs."
    }

    $webSession = New-Object Microsoft.PowerShell.Commands.WebRequestSession
    foreach ($name in $cookieValues.Keys) {
        $value = [Uri]::UnescapeDataString([string]$cookieValues[$name])
        $cookie = New-Object System.Net.Cookie($name, $value, "/", $uri.Host)
        $webSession.Cookies.Add($uri, $cookie)
    }

    $headers = @{}
    $csrfValue = $null
    foreach ($possibleName in @("XSRF-TOKEN", "CSRF-TOKEN", "_csrf")) {
        if ($cookieValues.ContainsKey($possibleName)) {
            $csrfValue = [Uri]::UnescapeDataString([string]$cookieValues[$possibleName])
            break
        }
    }

    if (-not [string]::IsNullOrWhiteSpace($csrfValue)) {
        $headers[$CsrfHeader] = $csrfValue
    }
    else {
        $secureCsrf = Read-Host -Prompt "CSRF token value (press Enter if your API does not require one)" -AsSecureString
        if ($secureCsrf.Length -gt 0) {
            $headers[$CsrfHeader] = ConvertFrom-SecureText -SecureValue $secureCsrf
        }
    }

    return [pscustomobject]@{
        WebSession = $webSession
        Headers = $headers
    }
}

function Invoke-StoreAppApi {
    param(
        [ValidateSet("GET", "POST")]
        [string]$Method,
        [string]$Uri,
        [object]$Session,
        [string]$Body
    )

    $arguments = @{
        Method = $Method
        Uri = $Uri
        WebSession = $Session.WebSession
        Headers = $Session.Headers
        UseBasicParsing = $true
        ErrorAction = "Stop"
    }

    if ($PSBoundParameters.ContainsKey("Body") -and $null -ne $Body) {
        $arguments["ContentType"] = "application/json"
        $arguments["Body"] = $Body
    }

    return Invoke-RestMethod @arguments
}

function Test-CoordinatorHealth {
    param(
        [string]$Url,
        [string]$Label
    )

    $healthUrl = $Url.TrimEnd('/') + "/actuator/health"
    try {
        $health = Invoke-RestMethod -Method Get -Uri $healthUrl -UseBasicParsing -ErrorAction Stop
    }
    catch {
        throw "$Label is not healthy at $healthUrl. Details: $($_.Exception.Message)"
    }

    if ([string]$health.status -ne "UP") {
        throw "$Label returned health status '$($health.status)' instead of UP."
    }

    Write-Host "$Label health: UP ($healthUrl)" -ForegroundColor Green
}

function New-RagQuestionJob {
    param(
        [string]$Url,
        [object]$Session,
        [string]$QuestionText,
        [string]$SelectedObjectId,
        [switch]$EmptyObjectSelection
    )

    $parameters = [ordered]@{
        question = $QuestionText
        topK = $TopK
    }

    if ($EmptyObjectSelection) {
        # An explicit empty selection forces the no-retrieved-evidence path.
        $parameters["objectIds"] = @()
    }
    elseif (-not [string]::IsNullOrWhiteSpace($SelectedObjectId)) {
        $parameters["objectIds"] = @($SelectedObjectId)
    }

    $request = [ordered]@{
        jobType = "RAG_QUESTION"
        inputObjectId = $null
        parameters = $parameters
    }

    $json = $request | ConvertTo-Json -Depth 12
    $createUrl = $Url.TrimEnd('/') + "/api/ai/jobs"
    $job = Invoke-StoreAppApi -Method POST -Uri $createUrl -Session $Session -Body $json

    if ([string]::IsNullOrWhiteSpace([string]$job.id)) {
        throw "The create-job API did not return an id. Response: $($job | ConvertTo-Json -Depth 8)"
    }

    Write-Host "Created RAG_QUESTION job: $($job.id) (status=$($job.status))" -ForegroundColor Green
    return $job
}

function Get-RagQuestionJob {
    param(
        [string]$Url,
        [object]$Session,
        [string]$JobId
    )

    $getUrl = $Url.TrimEnd('/') + "/api/ai/jobs/$JobId"
    return Invoke-StoreAppApi -Method GET -Uri $getUrl -Session $Session
}

function Wait-RagQuestionJob {
    param(
        [string]$Url,
        [object]$Session,
        [string]$JobId,
        [int]$WaitSeconds,
        [int]$DelaySeconds = 2
    )

    $stopwatch = [Diagnostics.Stopwatch]::StartNew()
    $lastStatus = "UNKNOWN"

    while ($stopwatch.Elapsed.TotalSeconds -lt $WaitSeconds) {
        $job = Get-RagQuestionJob -Url $Url -Session $Session -JobId $JobId
        $status = ([string]$job.status).ToUpperInvariant()

        if ($status -ne $lastStatus) {
            Write-Host "Job $JobId status: $status | attemptCount=$($job.attemptCount) | progress=$($job.progressPercent)%"
            $lastStatus = $status
        }

        if ($status -in @("COMPLETED", "FAILED", "CANCELLED")) {
            return $job
        }

        Start-Sleep -Seconds $DelaySeconds
    }

    throw "Timed out after $WaitSeconds seconds waiting for job $JobId. Last status: $lastStatus"
}

function Get-ParsedAnswer {
    param([object]$Job)

    if ([string]::IsNullOrWhiteSpace([string]$Job.resultPayload)) {
        throw "Job $($Job.id) completed without a resultPayload."
    }

    try {
        return ([string]$Job.resultPayload | ConvertFrom-Json -ErrorAction Stop)
    }
    catch {
        throw "Job $($Job.id) resultPayload was not valid JSON: $($_.Exception.Message)"
    }
}

function Assert-AnswerWithEvidence {
    param([object]$Job)

    if ([string]$Job.status -ne "COMPLETED") {
        throw "Q&A job did not complete. status=$($Job.status), errorCode=$($Job.errorCode), errorMessage=$($Job.errorMessage)"
    }

    $answer = Get-ParsedAnswer -Job $Job
    $sourceCount = 0
    if ($null -ne $answer.sources) { $sourceCount = @($answer.sources).Count }

    if ($answer.hasSufficientEvidence -ne $true) {
        throw "The Q&A job completed, but hasSufficientEvidence was not true. Try a question directly answered by the selected published document."
    }
    if ([string]::IsNullOrWhiteSpace([string]$answer.answer)) {
        throw "The Q&A response contained an empty answer."
    }
    if ($sourceCount -lt 1) {
        throw "The Q&A response claimed sufficient evidence but returned no sources."
    }

    Write-Host "Verified answer length: $(([string]$answer.answer).Length) characters" -ForegroundColor Green
    Write-Host "Verified evidence flag: true; sources returned: $sourceCount" -ForegroundColor Green
    Write-Host "Answer preview: $(([string]$answer.answer).Substring(0, [Math]::Min(300, ([string]$answer.answer).Length)))"
    return $answer
}

function Test-TcpPortListening {
    param([int]$Port)
    $connections = @(Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)
    return ($connections.Count -gt 0)
}

function Get-JavaListenerProcess {
    param([int]$Port)

    $connection = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($null -eq $connection) {
        throw "No process is listening on port $Port."
    }

    $process = Get-CimInstance Win32_Process -Filter "ProcessId = $($connection.OwningProcess)"
    if ($null -eq $process) {
        throw "Could not inspect process $($connection.OwningProcess) on port $Port."
    }
    if ($process.Name -notmatch '^javaw?\.exe$') {
        throw "Refusing to stop PID $($process.ProcessId): port $Port is owned by $($process.Name), not a Java process."
    }
    if ([string]$process.CommandLine -notmatch '(?i)(-jar|JarLauncher|org\.springframework\.boot|com\.stranger\.application|spring-boot)') {
        throw "Refusing to stop PID $($process.ProcessId): command line does not look like a Spring Boot Java process. Command line: $($process.CommandLine)"
    }

    return $process
}

# -----------------------------------------------------------------------------
# Task 1: complete Python RAG test suite
# -----------------------------------------------------------------------------
if ($Task -eq "Python") {
    Write-Section "FULL PYTHON RAG TEST SUITE"

    $root = Get-RepoRoot -Path $RepoRoot
    $ragRoot = Join-Path $root "ai\retrieval-augmented-generation"
    if (-not (Test-Path -LiteralPath $ragRoot -PathType Container)) {
        throw "Python RAG project folder not found: $ragRoot"
    }

    $localPython = Join-Path $ragRoot ".venv\Scripts\python.exe"
    $rootPython = Join-Path $root ".venv\Scripts\python.exe"
    if (Test-Path -LiteralPath $localPython) {
        $pythonExe = $localPython
    }
    elseif (Test-Path -LiteralPath $rootPython) {
        $pythonExe = $rootPython
    }
    else {
        $pythonCommand = Get-Command python -ErrorAction SilentlyContinue
        if ($null -eq $pythonCommand) {
            throw "Python was not found. Activate the RAG virtual environment or install Python."
        }
        $pythonExe = $pythonCommand.Source
    }

    if (-not (Test-Path -LiteralPath (Join-Path $ragRoot "tests") -PathType Container)) {
        throw "Expected Python tests folder was not found under $ragRoot"
    }

    Write-Host "Python executable: $pythonExe"
    Write-Host "Test directory: $ragRoot\tests"
    Push-Location $ragRoot
    try {
        & $pythonExe -m pytest -q
        $testExitCode = $LASTEXITCODE
    }
    finally {
        Pop-Location
    }

    if ($testExitCode -ne 0) {
        throw "Python RAG pytest suite failed with exit code $testExitCode."
    }
    Write-Host "PASS: Full Python RAG test suite completed successfully." -ForegroundColor Green
    return
}

# All remaining tasks need the authenticated StoreApp API.
Write-Section "STOREAPP RAG Q&A API VERIFICATION: $Task"

if ($Task -in @("Live", "InsufficientEvidence", "MultiCoordinator", "Recovery")) {
    if ([string]::IsNullOrWhiteSpace($Question)) {
        throw "Provide -Question with a question that should be answerable from an already-published document."
    }
    if ([string]::IsNullOrWhiteSpace($ObjectId)) {
        throw "Provide -ObjectId for a known active object with a PUBLISHED RAG index."
    }
    try { [void][Guid]::Parse($ObjectId) }
    catch { throw "ObjectId must be a valid UUID: $ObjectId" }
}

if ($Task -eq "NoEvidence" -and [string]::IsNullOrWhiteSpace($Question)) {
    $Question = "What is the officially documented policy for a fictional underwater city?"
}

$session = New-AuthenticatedApiSession -Url $BaseUrl -CsrfHeader $CsrfHeaderName

# -----------------------------------------------------------------------------
# Task 2: live end-to-end Q&A job
# -----------------------------------------------------------------------------
if ($Task -eq "Live") {
    Test-CoordinatorHealth -Url $BaseUrl -Label "Coordinator"
    $created = New-RagQuestionJob -Url $BaseUrl -Session $session -QuestionText $Question -SelectedObjectId $ObjectId
    $finished = Wait-RagQuestionJob -Url $BaseUrl -Session $session -JobId ([string]$created.id) -WaitSeconds $TimeoutSeconds -DelaySeconds $PollSeconds
    [void](Assert-AnswerWithEvidence -Job $finished)
    Write-Host "PASS: API -> AI job -> Java worker -> Python RAG -> LLM -> persisted result." -ForegroundColor Green
    return
}

# -----------------------------------------------------------------------------
# Task 3: no-evidence response
# -----------------------------------------------------------------------------
if ($Task -eq "NoEvidence") {
    Test-CoordinatorHealth -Url $BaseUrl -Label "Coordinator"
    $created = New-RagQuestionJob -Url $BaseUrl -Session $session -QuestionText $Question -SelectedObjectId $null -EmptyObjectSelection
    $finished = Wait-RagQuestionJob -Url $BaseUrl -Session $session -JobId ([string]$created.id) -WaitSeconds $TimeoutSeconds -DelaySeconds $PollSeconds

    if ([string]$finished.status -ne "COMPLETED") {
        throw "No-evidence job did not complete successfully. status=$($finished.status), errorCode=$($finished.errorCode), errorMessage=$($finished.errorMessage)"
    }

    $answer = Get-ParsedAnswer -Job $finished
    $sourceCount = 0
    if ($null -ne $answer.sources) { $sourceCount = @($answer.sources).Count }
    if ($answer.hasSufficientEvidence -ne $false) {
        throw "Expected hasSufficientEvidence=false for an explicit empty object selection."
    }
    if ($sourceCount -ne 0) {
        throw "Expected zero sources for an explicit empty object selection, got $sourceCount."
    }

    Write-Host "PASS: No-evidence response completed with hasSufficientEvidence=false and zero sources." -ForegroundColor Green
    Write-Host "Answer: $($answer.answer)"
    return
}

# -----------------------------------------------------------------------------
# Additional safety test: retrieved document does not answer the question
# -----------------------------------------------------------------------------
if ($Task -eq "InsufficientEvidence") {
    Test-CoordinatorHealth -Url $BaseUrl -Label "Coordinator"
    $created = New-RagQuestionJob -Url $BaseUrl -Session $session -QuestionText $Question -SelectedObjectId $ObjectId
    $finished = Wait-RagQuestionJob -Url $BaseUrl -Session $session -JobId ([string]$created.id) -WaitSeconds $TimeoutSeconds -DelaySeconds $PollSeconds

    if ([string]$finished.status -ne "COMPLETED") {
        throw "Insufficient-evidence job did not complete successfully. status=$($finished.status), errorCode=$($finished.errorCode), errorMessage=$($finished.errorMessage)"
    }

    $answer = Get-ParsedAnswer -Job $finished
    $sourceCount = 0
    if ($null -ne $answer.sources) { $sourceCount = @($answer.sources).Count }
    if ($answer.hasSufficientEvidence -ne $false) {
        throw "The model did not abstain. Choose a question that the selected document definitely does not answer."
    }

    Write-Host "PASS: Model abstained for an unanswerable question. Sources retrieved: $sourceCount" -ForegroundColor Green
    Write-Host "Answer: $($answer.answer)"
    return
}

# -----------------------------------------------------------------------------
# Task 4: verify both coordinators share the same job and a single claim
# -----------------------------------------------------------------------------
if ($Task -eq "MultiCoordinator") {
    Test-CoordinatorHealth -Url $BaseUrl -Label "Coordinator A"
    Test-CoordinatorHealth -Url $SecondBaseUrl -Label "Coordinator B"

    $created = New-RagQuestionJob -Url $BaseUrl -Session $session -QuestionText $Question -SelectedObjectId $ObjectId
    $jobId = [string]$created.id
    $stopwatch = [Diagnostics.Stopwatch]::StartNew()
    $lastStatus = "UNKNOWN"

    while ($stopwatch.Elapsed.TotalSeconds -lt $TimeoutSeconds) {
        $jobA = Get-RagQuestionJob -Url $BaseUrl -Session $session -JobId $jobId
        $jobB = Get-RagQuestionJob -Url $SecondBaseUrl -Session $session -JobId $jobId

        if ([string]$jobA.id -ne [string]$jobB.id) {
            throw "Coordinators returned different job IDs for the same request."
        }
        # The job can transition between the two sequential GET requests.
        # Re-poll on a transient mismatch; compare again once the state settles.
        if ([string]$jobA.status -ne [string]$jobB.status -or [int]$jobA.attemptCount -ne [int]$jobB.attemptCount) {
            Start-Sleep -Milliseconds 300
            continue
        }

        $status = ([string]$jobA.status).ToUpperInvariant()
        if ($status -ne $lastStatus) {
            Write-Host "Shared job state: $status | attemptCount=$($jobA.attemptCount)"
            $lastStatus = $status
        }
        if ($status -in @("COMPLETED", "FAILED", "CANCELLED")) {
            $finalJob = $jobA
            break
        }
        Start-Sleep -Seconds $PollSeconds
    }

    if ($null -eq $finalJob) {
        throw "Timed out waiting for shared job $jobId to finish."
    }
    if ([string]$finalJob.status -ne "COMPLETED") {
        throw "Multi-coordinator Q&A job did not complete. status=$($finalJob.status), error=$($finalJob.errorMessage)"
    }
    if ([int]$finalJob.attemptCount -ne 1) {
        throw "Expected exactly one claim attempt for this clean test job, got attemptCount=$($finalJob.attemptCount). Review worker logs for retry/duplicate-claim cause."
    }

    [void](Assert-AnswerWithEvidence -Job $finalJob)
    Write-Host "PASS: Both coordinators saw the same job/result; attemptCount=1." -ForegroundColor Green
    return
}

# -----------------------------------------------------------------------------
# Task 5: simulate coordinator crash and verify lease recovery on the other node
# -----------------------------------------------------------------------------
if ($Task -eq "Recovery") {
    $primaryPort = $CoordinatorPortToStop
    $primaryUri = [Uri]$BaseUrl
    $secondUri = [Uri]$SecondBaseUrl
    $secondPort = $secondUri.Port

    if ($primaryUri.Port -ne $primaryPort) {
        throw "BaseUrl port ($($primaryUri.Port)) must match CoordinatorPortToStop ($primaryPort). Refusing to risk stopping the wrong process."
    }
    if ($primaryPort -eq $secondPort) {
        throw "Primary and recovery coordinator ports must be different."
    }
    if (Test-TcpPortListening -Port $secondPort) {
        throw "Recovery test requires the recovery coordinator on port $secondPort to be STOPPED initially. Start only the primary coordinator, then rerun this test."
    }

    Test-CoordinatorHealth -Url $BaseUrl -Label "Primary coordinator"
    $primaryProcess = Get-JavaListenerProcess -Port $primaryPort
    Write-Host "Primary coordinator PID: $($primaryProcess.ProcessId)" -ForegroundColor Yellow
    Write-Host "This recovery test will force-stop this Java process as soon as its Q&A job enters RUNNING." -ForegroundColor Yellow
    Write-Host "The recovery coordinator on port $secondPort must remain stopped until the script prompts you to start it." -ForegroundColor Yellow
    $confirmation = Read-Host "Type STOP to arm the coordinator-crash test"
    if ($confirmation -cne "STOP") {
        throw "Recovery test cancelled. No job was created and the coordinator was not stopped."
    }

    $created = New-RagQuestionJob -Url $BaseUrl -Session $session -QuestionText $Question -SelectedObjectId $ObjectId
    $jobId = [string]$created.id
    $queueWatch = [Diagnostics.Stopwatch]::StartNew()
    $runningJob = $null

    Write-Host "Waiting for the primary coordinator to claim the job..."
    while ($queueWatch.Elapsed.TotalSeconds -lt $QueueTimeoutSeconds) {
        $current = Get-RagQuestionJob -Url $BaseUrl -Session $session -JobId $jobId
        $status = ([string]$current.status).ToUpperInvariant()
        if ($status -eq "RUNNING") {
            $runningJob = $current
            break
        }
        if ($status -in @("COMPLETED", "FAILED", "CANCELLED")) {
            throw "Job reached terminal state '$status' before a coordinator crash could be simulated. Use a slower, answerable question and retry."
        }
        Start-Sleep -Milliseconds 250
    }

    if ($null -eq $runningJob) {
        throw "The job was not claimed within $QueueTimeoutSeconds seconds. Primary worker may be disabled or unavailable."
    }

    # Re-check the listener PID immediately before stopping it. The user armed
    # this destructive test above, so stop immediately after observing RUNNING.
    $primaryProcess = Get-JavaListenerProcess -Port $primaryPort
    Write-Host "Job is RUNNING. Force-stopping Java PID $($primaryProcess.ProcessId) on port $primaryPort now." -ForegroundColor Yellow
    Stop-Process -Id ([int]$primaryProcess.ProcessId) -Force

    $stopWatch = [Diagnostics.Stopwatch]::StartNew()
    while ((Test-TcpPortListening -Port $primaryPort) -and $stopWatch.Elapsed.TotalSeconds -lt 15) {
        Start-Sleep -Milliseconds 250
    }
    if (Test-TcpPortListening -Port $primaryPort) {
        throw "Port $primaryPort is still listening after stopping PID $($primaryProcess.ProcessId)."
    }

    Write-Host "Primary coordinator stopped." -ForegroundColor Green
    Write-Host "Now open another PowerShell window and start the recovery coordinator at $SecondBaseUrl." -ForegroundColor Yellow
    Write-Host "Ensure AI job lease recovery and the RAG question worker are enabled (both default to enabled when their properties are absent)." -ForegroundColor Yellow
    [void](Read-Host "After the second coordinator starts, wait until /actuator/health is UP, then press Enter here")

    Test-CoordinatorHealth -Url $SecondBaseUrl -Label "Recovery coordinator"
    Write-Host "Waiting for expired lease recovery and Q&A retry. The default lease duration is 120 seconds; recovery polls every 10 seconds." -ForegroundColor Yellow

    $recovered = Wait-RagQuestionJob -Url $SecondBaseUrl -Session $session -JobId $jobId -WaitSeconds $TimeoutSeconds -DelaySeconds $PollSeconds
    if ([int]$recovered.attemptCount -lt 2) {
        throw "The job finished without a second claim (attemptCount=$($recovered.attemptCount)). It may have completed before the crash, so lease recovery was not demonstrated."
    }
    if ([string]$recovered.status -ne "COMPLETED") {
        throw "The abandoned job was reclaimed (attemptCount=$($recovered.attemptCount)) but did not complete. status=$($recovered.status), errorCode=$($recovered.errorCode), errorMessage=$($recovered.errorMessage)"
    }

    [void](Assert-AnswerWithEvidence -Job $recovered)
    Write-Host "PASS: The replacement coordinator recovered the abandoned lease, reclaimed the job, and persisted a successful answer." -ForegroundColor Green
    return
}
