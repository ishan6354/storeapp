$ErrorActionPreference = 'Stop'

$testPath = Join-Path (Get-Location) 'src\test\java\com\stranger\application\ai\repository\AiJobRepositoryClaimIntegrationTest.java'
$repositoryPath = Join-Path (Get-Location) 'src\main\java\com\stranger\application\repository\StoredObjectRepository.java'
$entityPath = Join-Path (Get-Location) 'src\main\java\com\stranger\application\domain\StoredObject.java'

foreach ($path in @($testPath, $repositoryPath, $entityPath)) {
    if (-not (Test-Path $path)) {
        throw "Required source file not found: $path. Run this script from the StoreApp repository root."
    }
}

$test = [System.IO.File]::ReadAllText($testPath)
$repository = [System.IO.File]::ReadAllText($repositoryPath)
$entity = [System.IO.File]::ReadAllText($entityPath)

# Validate the local source APIs before modifying the test.
if ($repository -notmatch 'findForAiJobCreation\s*\(') {
    throw 'StoredObjectRepository does not contain findForAiJobCreation(). No changes saved.'
}
if ($repository -notmatch 'findForDeletion\s*\(') {
    throw 'StoredObjectRepository does not contain findForDeletion(). No changes saved.'
}
if ($entity -notmatch 'void\s+markActive\s*\(') {
    throw 'StoredObject does not contain markActive(). No changes saved.'
}

if ($test -match 'shouldSerializeAiJobCreationAgainstObjectDeletion') {
    throw 'The locking integration test already exists. No changes saved.'
}

$updated = $test

# Add imports only when they are not already present.
$importAnchor = 'import com.stranger.application.ai.service.AiJobService;'
if (-not $updated.Contains($importAnchor)) {
    throw 'Could not locate AiJobService import. No changes saved.'
}
$importsToAdd = @(
    'import com.stranger.application.domain.ObjectStatus;',
    'import com.stranger.application.domain.StoredObject;',
    'import com.stranger.application.exception.ObjectNotFoundException;'
)
foreach ($import in $importsToAdd) {
    if (-not $updated.Contains($import)) {
        $updated = $updated.Replace($importAnchor, $importAnchor + "`r`n" + $import)
        $importAnchor = $import
    }
}

# Inject the real object repository into this integration-test class.
$fieldPattern = '(?s)(@Autowired\s+private AiJobRepository aiJobRepository;\s*)'
$fieldMatches = [regex]::Matches($updated, $fieldPattern)
if ($fieldMatches.Count -ne 1) {
    throw "Expected exactly one AiJobRepository field; found $($fieldMatches.Count). No changes saved."
}
if ($updated -notmatch 'private StoredObjectRepository storedObjectRepository;') {
    $updated = [regex]::Replace(
        $updated,
        $fieldPattern,
        ('$1' + "`r`n    @Autowired`r`n    private StoredObjectRepository storedObjectRepository;`r`n"),
        1
    )
}

# Existing repository-claim tests do not need object lookups, but using the
# real repository here allows the new test to exercise PostgreSQL row locks.
$mockText = 'mock(StoredObjectRepository.class),'
if (-not $updated.Contains($mockText)) {
    throw 'Could not find the existing mocked StoredObjectRepository constructor argument. No changes saved.'
}
if (([regex]::Matches($updated, [regex]::Escape($mockText))).Count -ne 1) {
    throw 'Expected exactly one mocked StoredObjectRepository constructor argument. No changes saved.'
}
$updated = $updated.Replace($mockText, 'storedObjectRepository,')

$testBlock = @'
    // ============================================================
    // TEST: AI JOB CREATION AND OBJECT DELETION USE THE SAME ROW LOCK
    // ============================================================

    @Test
    void shouldSerializeAiJobCreationAgainstObjectDeletion() throws Exception {

        UUID ownerId = insertUser();

        // Create a real ACTIVE image object in PostgreSQL.
        StoredObject object = new StoredObject(
                "locking-test.png",
                "image/png",
                1024L,
                ownerId
        );
        object.markActive("a".repeat(64));

        UUID objectId = transactionTemplate.execute(
                transaction -> storedObjectRepository
                        .saveAndFlush(object)
                        .getId()
        );
        assertNotNull(objectId);

        CountDownLatch jobCreatedWhileLockHeld = new CountDownLatch(1);
        CountDownLatch allowJobTransactionToCommit = new CountDownLatch(1);
        CountDownLatch deletionAttemptStarted = new CountDownLatch(1);
        CountDownLatch deletionLockAcquired = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            // Transaction A creates the AI job and deliberately keeps its
            // transaction open, so the input object's write lock remains held.
            Future<UUID> createJobFuture = executor.submit(() ->
                    transactionTemplate.execute(transaction -> {
                        AiJob job = aiJobService.createJob(
                                ownerId,
                                AiJobType.IMAGE_ANALYSIS,
                                objectId,
                                "{}"
                        );

                        jobCreatedWhileLockHeld.countDown();

                        try {
                            if (!allowJobTransactionToCommit.await(10, TimeUnit.SECONDS)) {
                                throw new IllegalStateException(
                                        "Timed out waiting to release the AI job transaction."
                                );
                            }
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(
                                    "AI job transaction was interrupted.",
                                    exception
                            );
                        }

                        return job.getId();
                    })
            );

            assertTrue(
                    jobCreatedWhileLockHeld.await(10, TimeUnit.SECONDS),
                    "AI job creation did not reach the point where it holds the object lock."
            );

            // Transaction B follows the same row-locking lookup used by
            // ObjectDeletionCoordinatorService.beginDeletion().
            Future<Void> deletionFuture = executor.submit(() ->
                    transactionTemplate.execute(transaction -> {
                        deletionAttemptStarted.countDown();

                        StoredObject lockedObject = storedObjectRepository
                                .findForDeletion(objectId)
                                .orElseThrow();

                        deletionLockAcquired.countDown();
                        lockedObject.markDeleting();
                        storedObjectRepository.saveAndFlush(lockedObject);
                        return null;
                    })
            );

            assertTrue(
                    deletionAttemptStarted.await(10, TimeUnit.SECONDS),
                    "Deletion transaction did not start."
            );

            assertFalse(
                    deletionLockAcquired.await(500, TimeUnit.MILLISECONDS),
                    "Deletion acquired the object lock while AI job creation still held it."
            );

            // Let transaction A commit. Transaction B should then acquire
            // the lock and transition the object to DELETING.
            allowJobTransactionToCommit.countDown();

            UUID createdJobId = createJobFuture.get(10, TimeUnit.SECONDS);
            assertNotNull(createdJobId);

            deletionFuture.get(10, TimeUnit.SECONDS);

            assertEquals(
                    0L,
                    deletionLockAcquired.getCount(),
                    "Deletion should acquire the row lock after AI job creation commits."
            );

        } finally {
            // Prevent a failed assertion from leaving the first test thread blocked.
            allowJobTransactionToCommit.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }

        ObjectStatus finalStatus = transactionTemplate.execute(
                transaction -> storedObjectRepository
                        .findById(objectId)
                        .orElseThrow()
                        .getStatus()
        );

        assertEquals(ObjectStatus.DELETING, finalStatus);

        // Once deletion has committed the DELETING state, another AI job
        // request for the same object must be rejected.
        assertThrows(
                ObjectNotFoundException.class,
                () -> transactionTemplate.execute(
                        transaction -> aiJobService.createJob(
                                ownerId,
                                AiJobType.IMAGE_ANALYSIS,
                                objectId,
                                "{}"
                        )
                )
        );
    }


'@

$testAnchor = '    // TEST 1: CLAIM AN AVAILABLE JOB'
if (-not $updated.Contains($testAnchor)) {
    throw 'Could not find the first integration-test section anchor. No changes saved.'
}
$updated = $updated.Replace($testAnchor, $testBlock + $testAnchor)

# Confirm the patch is present exactly once before creating a backup.
if (([regex]::Matches($updated, 'shouldSerializeAiJobCreationAgainstObjectDeletion')).Count -ne 1) {
    throw 'Post-patch validation failed. No changes saved.'
}
if ($updated -notmatch 'private StoredObjectRepository storedObjectRepository;') {
    throw 'Post-patch validation failed: real repository field missing. No changes saved.'
}
if ($updated -match 'mock\(StoredObjectRepository\.class\)') {
    throw 'Post-patch validation failed: mocked repository argument remains. No changes saved.'
}

$backupPath = "$testPath.bak-$(Get-Date -Format 'yyyyMMdd-HHmmss')"
[System.IO.File]::Copy($testPath, $backupPath, $false)
[System.IO.File]::WriteAllText(
    $testPath,
    $updated,
    (New-Object System.Text.UTF8Encoding($false))
)

Write-Host ''
Write-Host 'Integration test added successfully.' -ForegroundColor Green
Write-Host "Updated file: $testPath"
Write-Host "Backup file:  $backupPath"
Write-Host ''
Write-Host 'The added PostgreSQL test verifies that object deletion waits for an AI job-creation transaction holding the same row lock.'
