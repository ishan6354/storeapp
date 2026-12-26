package com.stranger.application.tinylink;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;

import com.stranger.application.exception.InvalidRequestException;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.ObjectStateConflictException;
import com.stranger.application.exception.SharedLinkNotFoundException;

import com.stranger.application.repository.StoredObjectRepository;

import com.stranger.application.tinylink.cache.SharedLinkCacheEntry;
import com.stranger.application.tinylink.cache.SharedLinkCacheService;
import com.stranger.application.tinylink.domain.SharedLink;
import com.stranger.application.tinylink.repository.SharedLinkRepository;

import com.stranger.application.tinylink.service.SharedLinkService;
import com.stranger.application.tinylink.service.ShortCodeGeneratorService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.InOrder;
import org.springframework.dao.DataIntegrityViolationException;

import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


/**
 * Tests the business logic responsible for creating and managing
 * TinyLink sharing links.
 *
 * PostgreSQL repositories and Redis caching are mocked here.
 *
 * These tests focus on the decisions made by SharedLinkService,
 * rather than testing actual database or Redis behaviour.
 */
@ExtendWith(MockitoExtension.class)
class SharedLinkServiceTest {

    // Mock the existing StoreApp object repository.
    @Mock
    private StoredObjectRepository objectRepository;

    // Mock the TinyLink sharing-link repository.
    @Mock
    private SharedLinkRepository sharedLinkRepository;

    // Mock the Base62 code generator.
    @Mock
    private ShortCodeGeneratorService shortCodeGeneratorService;

    // Mock Redis caching for public-link resolution.
    @Mock
    private SharedLinkCacheService sharedLinkCacheService;


    // Service being tested.
    private SharedLinkService sharedLinkService;


    // Use consistent IDs throughout the tests.
    private final UUID objectId = UUID.randomUUID();

    private final UUID ownerId = UUID.randomUUID();


    @BeforeEach
    void setUp() {

        // Construct the service using all four dependencies.
        sharedLinkService = new SharedLinkService(
                objectRepository,
                sharedLinkRepository,
                shortCodeGeneratorService,
                sharedLinkCacheService
        );
    }


    // ============================================================
    // 1. SUCCESSFUL LINK CREATION
    // ============================================================

    @Test
    void shouldCreateSharingLinkSuccessfully() {

        Instant expiresAt = Instant.now().plusSeconds(3600);

        String shortCode = "aB72xK9pQ4";


        // The requested object exists, belongs to the user and is ACTIVE.
        when(objectRepository.findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(mock(StoredObject.class)));


        // Generate a new short code.
        when(shortCodeGeneratorService.generate())
                .thenReturn(shortCode);


        // The generated code is not already in use.
        when(sharedLinkRepository.findByShortCode(shortCode))
                .thenReturn(Optional.empty());


        // Simulate a successful database insertion.
        when(sharedLinkRepository.saveAndFlush(
                ArgumentMatchers.any(SharedLink.class)
        )).thenAnswer(invocation -> invocation.getArgument(0));


        // Execute the operation.
        SharedLink result = sharedLinkService.createLink(
                objectId,
                ownerId,
                expiresAt
        );


        // Verify the returned entity.
        assertNotNull(result);

        assertNotNull(result.getId());

        assertEquals(objectId, result.getObjectId());

        assertEquals(ownerId, result.getCreatedBy());

        assertEquals(shortCode, result.getShortCode());

        assertEquals(expiresAt, result.getExpiresAt());

        assertNull(result.getRevokedAt());

        assertTrue(result.isUsableAt(Instant.now()));


        // Verify that ownership was checked.
        verify(objectRepository).findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        );


        // Verify that the sharing link was persisted.
        verify(sharedLinkRepository).saveAndFlush(
                ArgumentMatchers.any(SharedLink.class)
        );

        // Link creation should not interact with the Redis cache.
        verifyNoInteractions(sharedLinkCacheService);
    }


    // ============================================================
    // 2. OBJECT DOES NOT EXIST OR IS NOT ACCESSIBLE
    // ============================================================

    @Test
    void shouldRejectLinkCreationWhenObjectIsNotAccessible() {

        // Return an empty result to simulate an unknown object,
        // an object owned by another user or a non-ACTIVE object.
        when(objectRepository.findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.empty());


        // The service must not create a link.
        assertThrows(
                ObjectNotFoundException.class,
                () -> sharedLinkService.createLink(
                        objectId,
                        ownerId,
                        null
                )
        );


        // No short code should be generated.
        verifyNoInteractions(shortCodeGeneratorService);

        // No database insertion should happen.
        verify(sharedLinkRepository, never()).saveAndFlush(
                ArgumentMatchers.any(SharedLink.class)
        );

        // Redis is not involved in link creation.
        verifyNoInteractions(sharedLinkCacheService);
    }


    // ============================================================
    // 3. INVALID EXPIRATION
    // ============================================================

    @Test
    void shouldRejectExpirationInThePast() {

        Instant expiredTime = Instant.now().minusSeconds(60);


        assertThrows(
                InvalidRequestException.class,
                () -> sharedLinkService.createLink(
                        objectId,
                        ownerId,
                        expiredTime
                )
        );


        // Invalid expiration must be rejected before database access.
        verifyNoInteractions(
                objectRepository,
                sharedLinkRepository,
                shortCodeGeneratorService,
                sharedLinkCacheService
        );
    }


    // ============================================================
    // 4. HANDLE AN EXISTING SHORT CODE
    // ============================================================

    @Test
    void shouldGenerateAnotherCodeWhenFirstCodeAlreadyExists() {

        String firstCode = "existing1";

        String secondCode = "newCode01";


        when(objectRepository.findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(mock(StoredObject.class)));


        // The generator first produces an existing code,
        // followed by a code that is available.
        when(shortCodeGeneratorService.generate())
                .thenReturn(firstCode, secondCode);


        // Simulate the first code already being assigned.
        when(sharedLinkRepository.findByShortCode(firstCode))
                .thenReturn(Optional.of(mock(SharedLink.class)));


        // The second code is available.
        when(sharedLinkRepository.findByShortCode(secondCode))
                .thenReturn(Optional.empty());


        // Persist the new sharing link successfully.
        when(sharedLinkRepository.saveAndFlush(
                ArgumentMatchers.any(SharedLink.class)
        )).thenAnswer(invocation -> invocation.getArgument(0));


        SharedLink result = sharedLinkService.createLink(
                objectId,
                ownerId,
                null
        );


        assertEquals(secondCode, result.getShortCode());


        // Two codes should have been generated.
        verify(shortCodeGeneratorService, times(2)).generate();


        // Only one insertion should have been attempted.
        verify(sharedLinkRepository, times(1)).saveAndFlush(
                ArgumentMatchers.any(SharedLink.class)
        );

        // Creating a link should not access Redis.
        verifyNoInteractions(sharedLinkCacheService);
    }


    // ============================================================
    // 5. HANDLE A CONCURRENT UNIQUE-CONSTRAINT COLLISION
    // ============================================================

    @Test
    void shouldRetryWhenAnotherRequestInsertsSameCode() {

        String conflictingCode = "collision1";

        String replacementCode = "replacement1";


        when(objectRepository.findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(mock(StoredObject.class)));


        when(shortCodeGeneratorService.generate())
                .thenReturn(conflictingCode, replacementCode);


        /*
         * The preliminary check finds no conflict.
         *
         * However, another request inserts the same code
         * immediately before our INSERT.
         *
         * The database therefore rejects our insertion.
         *
         * The subsequent lookup discovers the competing record.
         */
        when(sharedLinkRepository.findByShortCode(conflictingCode))
                .thenReturn(
                        Optional.empty(),
                        Optional.of(mock(SharedLink.class))
                );


        when(sharedLinkRepository.findByShortCode(replacementCode))
                .thenReturn(Optional.empty());


        // First INSERT fails due to the unique constraint.
        // Second INSERT succeeds.
        when(sharedLinkRepository.saveAndFlush(
                ArgumentMatchers.any(SharedLink.class)
        ))
                .thenThrow(
                        new DataIntegrityViolationException(
                                "Duplicate short code."
                        )
                )
                .thenAnswer(invocation -> invocation.getArgument(0));


        SharedLink result = sharedLinkService.createLink(
                objectId,
                ownerId,
                null
        );


        assertEquals(replacementCode, result.getShortCode());


        // Verify that the generator was called again.
        verify(shortCodeGeneratorService, times(2)).generate();


        // Verify that the service attempted two database inserts.
        verify(sharedLinkRepository, times(2)).saveAndFlush(
                ArgumentMatchers.any(SharedLink.class)
        );

        verifyNoInteractions(sharedLinkCacheService);
    }


    // ============================================================
    // 6. DO NOT RETRY UNRELATED DATABASE ERRORS
    // ============================================================

    @Test
    void shouldPropagateUnrelatedDatabaseConstraintViolation() {

        String shortCode = "validCode1";

        DataIntegrityViolationException databaseException =
                new DataIntegrityViolationException(
                        "Unexpected database constraint violation."
                );


        when(objectRepository.findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(mock(StoredObject.class)));


        when(shortCodeGeneratorService.generate())
                .thenReturn(shortCode);


        // The code is available before the INSERT.
        // It is still unavailable afterwards, so the failure
        // cannot be identified as a short-code collision.
        when(sharedLinkRepository.findByShortCode(shortCode))
                .thenReturn(
                        Optional.empty(),
                        Optional.empty()
                );


        when(sharedLinkRepository.saveAndFlush(
                ArgumentMatchers.any(SharedLink.class)
        )).thenThrow(databaseException);


        DataIntegrityViolationException thrown = assertThrows(
                DataIntegrityViolationException.class,
                () -> sharedLinkService.createLink(
                        objectId,
                        ownerId,
                        null
                )
        );


        // The original database exception must be preserved.
        assertSame(databaseException, thrown);

        verifyNoInteractions(sharedLinkCacheService);
    }


    // ============================================================
    // 7. STOP AFTER MAXIMUM COLLISION ATTEMPTS
    // ============================================================

    @Test
    void shouldStopAfterMaximumCodeGenerationAttempts() {

        String existingCode = "alwaysTaken";


        when(objectRepository.findByIdAndOwnerIdAndStatus(
                objectId,
                ownerId,
                ObjectStatus.ACTIVE
        )).thenReturn(Optional.of(mock(StoredObject.class)));


        // Every generated code is already assigned.
        when(shortCodeGeneratorService.generate())
                .thenReturn(existingCode);


        when(sharedLinkRepository.findByShortCode(existingCode))
                .thenReturn(Optional.of(mock(SharedLink.class)));


        assertThrows(
                ObjectStateConflictException.class,
                () -> sharedLinkService.createLink(
                        objectId,
                        ownerId,
                        null
                )
        );


        // The service must stop after five attempts.
        verify(shortCodeGeneratorService, times(5)).generate();


        // No INSERT should be attempted.
        verify(sharedLinkRepository, never()).saveAndFlush(
                ArgumentMatchers.any(SharedLink.class)
        );

        verifyNoInteractions(sharedLinkCacheService);
    }


    // ============================================================
    // 8. RESOLVE A VALID LINK FROM POSTGRESQL AND POPULATE REDIS
    // ============================================================

    @Test
    void shouldResolveLinkFromDatabaseAndPopulateCache() {

        String shortCode = "validCode01";

        // Create a link that has no expiration and has not been revoked.
        SharedLink sharedLink = new SharedLink(
                objectId,
                ownerId,
                shortCode,
                null
        );


        // Redis does not contain this sharing link.
        when(sharedLinkCacheService.get(shortCode))
                .thenReturn(Optional.empty());


        // PostgreSQL contains a valid sharing link.
        when(sharedLinkRepository.findByShortCode(shortCode))
                .thenReturn(Optional.of(sharedLink));


        // Resolve the public link.
        UUID result = sharedLinkService.getUsableObjectId(shortCode);


        // The correct object ID must be returned.
        assertEquals(objectId, result);


        // PostgreSQL must have been queried.
        verify(sharedLinkRepository).findByShortCode(shortCode);


        // The resolved link must be added to Redis.
        verify(sharedLinkCacheService).put(
                eq(shortCode),
                eq(new SharedLinkCacheEntry(objectId, null))
        );
    }


    // ============================================================
    // 9. RESOLVE A VALID LINK FROM REDIS
    // ============================================================

    @Test
    void shouldReturnCachedObjectIdWithoutQueryingDatabase() {

        String shortCode = "cachedCode01";


        // Simulate a Redis cache hit.
        SharedLinkCacheEntry cachedEntry =
                new SharedLinkCacheEntry(objectId, null);


        when(sharedLinkCacheService.get(shortCode))
                .thenReturn(Optional.of(cachedEntry));


        UUID result = sharedLinkService.getUsableObjectId(shortCode);


        assertEquals(objectId, result);


        // A cache hit must avoid PostgreSQL.
        verifyNoInteractions(sharedLinkRepository);


        // We should not rewrite an existing cache entry.
        verify(sharedLinkCacheService, never())
                .put(
                        anyString(),
                        any(SharedLinkCacheEntry.class)
                );
    }


    // ============================================================
    // 10. REJECT AN EXPIRED CACHED LINK
    // ============================================================

    @Test
    void shouldRejectExpiredCachedLink() {

        String shortCode = "expiredCache01";


        // Simulate a cached entry that has already expired.
        SharedLinkCacheEntry expiredEntry =
                new SharedLinkCacheEntry(
                        objectId,
                        Instant.now().minusSeconds(60)
                );


        when(sharedLinkCacheService.get(shortCode))
                .thenReturn(Optional.of(expiredEntry));


        assertThrows(
                SharedLinkNotFoundException.class,
                () -> sharedLinkService.getUsableObjectId(shortCode)
        );


        // Remove the expired cache entry.
        verify(sharedLinkCacheService).evict(shortCode);


        // An expired cache hit must not trigger a database lookup.
        verifyNoInteractions(sharedLinkRepository);
    }


    // ============================================================
    // 11. REJECT A NONEXISTENT PUBLIC SHARING LINK
    // ============================================================

    @Test
    void shouldRejectWhenShortCodeDoesNotExist() {

        String shortCode = "unknownCode";


        // Redis does not contain this code.
        when(sharedLinkCacheService.get(shortCode))
                .thenReturn(Optional.empty());


        // The code does not exist in PostgreSQL either.
        when(sharedLinkRepository.findByShortCode(shortCode))
                .thenReturn(Optional.empty());


        assertThrows(
                SharedLinkNotFoundException.class,
                () -> sharedLinkService.getUsableObjectId(shortCode)
        );


        verify(sharedLinkRepository).findByShortCode(shortCode);


        // Nothing should be cached for a nonexistent link.
        verify(sharedLinkCacheService, never())
                .put(
                        anyString(),
                        any(SharedLinkCacheEntry.class)
                );
    }


    // ============================================================
    // 12. REJECT AN EXPIRED DATABASE LINK
    // ============================================================

    @Test
    void shouldRejectExpiredSharingLinkFromDatabase() {

        String shortCode = "expiredCode";


        // Create a link whose expiration time is in the past.
        SharedLink expiredLink = new SharedLink(
                objectId,
                ownerId,
                shortCode,
                Instant.now().minusSeconds(60)
        );


        // Redis does not contain this code.
        when(sharedLinkCacheService.get(shortCode))
                .thenReturn(Optional.empty());


        when(sharedLinkRepository.findByShortCode(shortCode))
                .thenReturn(Optional.of(expiredLink));


        assertThrows(
                SharedLinkNotFoundException.class,
                () -> sharedLinkService.getUsableObjectId(shortCode)
        );


        // An expired database entry must never be cached.
        verify(sharedLinkCacheService, never())
                .put(
                        anyString(),
                        any(SharedLinkCacheEntry.class)
                );


        // Remove any stale cache entry.
        verify(sharedLinkCacheService).evict(shortCode);
    }


    // ============================================================
    // 13. REJECT A REVOKED DATABASE LINK
    // ============================================================

    @Test
    void shouldRejectRevokedSharingLinkFromDatabase() {

        String shortCode = "revokedCode";


        // Create a link that would otherwise be valid.
        SharedLink revokedLink = new SharedLink(
                objectId,
                ownerId,
                shortCode,
                null
        );


        // Revoke the link before attempting public access.
        revokedLink.revoke();


        // Redis does not contain this code.
        when(sharedLinkCacheService.get(shortCode))
                .thenReturn(Optional.empty());


        when(sharedLinkRepository.findByShortCode(shortCode))
                .thenReturn(Optional.of(revokedLink));


        assertThrows(
                SharedLinkNotFoundException.class,
                () -> sharedLinkService.getUsableObjectId(shortCode)
        );


        // Revoked links must never be inserted into Redis.
        verify(sharedLinkCacheService, never())
                .put(
                        anyString(),
                        any(SharedLinkCacheEntry.class)
                );


        // Remove any stale cache entry.
        verify(sharedLinkCacheService).evict(shortCode);
    }


    // ============================================================
    // 14. REJECT A BLANK SHORT CODE
    // ============================================================

    @Test
    void shouldRejectBlankShortCode() {

        // A blank code cannot identify a sharing link.
        assertThrows(
                SharedLinkNotFoundException.class,
                () -> sharedLinkService.getUsableObjectId(" ")
        );


        // Neither Redis nor PostgreSQL should be queried.
        verifyNoInteractions(
                sharedLinkCacheService,
                sharedLinkRepository
        );
    }


    // ============================================================
// 15. REVOKE LINK AND EVICT REDIS CACHE
// ============================================================

    @Test
    void shouldRevokeLinkAndEvictCacheAfterDatabaseSave() {

        UUID linkId = UUID.randomUUID();

        String shortCode = "revokeCode01";

        SharedLink sharedLink = new SharedLink(
                objectId,
                ownerId,
                shortCode,
                null
        );

        when(sharedLinkRepository.findByIdAndCreatedBy(linkId, ownerId))
                .thenReturn(Optional.of(sharedLink));

        sharedLinkService.revokeLink(linkId, ownerId);

        // The link must now be revoked.
        assertNotNull(sharedLink.getRevokedAt());

        // Verify database persistence happens before Redis eviction.
        InOrder order = inOrder(
                sharedLinkRepository,
                sharedLinkCacheService
        );

        order.verify(sharedLinkRepository).save(sharedLink);

        order.verify(sharedLinkCacheService).evict(shortCode);
    }


    // ============================================================
// 16. DO NOT EVICT CACHE WHEN LINK IS NOT OWNED BY USER
// ============================================================

    @Test
    void shouldNotEvictCacheWhenLinkDoesNotBelongToUser() {

        UUID linkId = UUID.randomUUID();

        when(sharedLinkRepository.findByIdAndCreatedBy(linkId, ownerId))
                .thenReturn(Optional.empty());

        assertThrows(
                SharedLinkNotFoundException.class,
                () -> sharedLinkService.revokeLink(linkId, ownerId)
        );

        // No database update should happen.
        verify(sharedLinkRepository, never())
                .save(any(SharedLink.class));

        // No Redis eviction should happen.
        verifyNoInteractions(sharedLinkCacheService);
    }
}