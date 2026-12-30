package com.stranger.application.ai.rag.service;

import com.stranger.application.ai.dto.response.ImageSearchResponse;
import com.stranger.application.ai.rag.client.RagRetrievedChunk;
import com.stranger.application.ai.rag.client.RagRetrievalResponse;
import com.stranger.application.ai.rag.domain.DocumentSourceType;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;

import com.stranger.application.repository.StoredObjectRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;


@ExtendWith(MockitoExtension.class)
class ImageSearchServiceTest {

    private static final UUID OWNER_ID = UUID.randomUUID();

    private static final UUID OTHER_OWNER_ID = UUID.randomUUID();

    private static final String CHECKSUM = "a".repeat(64);

    private static final String INTERNAL_DESCRIPTION =
            "INTERNAL VLM DESCRIPTION: A cat sitting beside a window.";

    @Mock
    private RagRetrievalService retrievalService;

    @Mock
    private StoredObjectRepository objectRepository;

    private ImageSearchService imageSearchService;

    private StoredObject firstImage;

    private StoredObject secondImage;


    @BeforeEach
    void setUp() {

        imageSearchService = new ImageSearchService(
                retrievalService,
                objectRepository
        );

        firstImage = createActiveImage("cat.png", OWNER_ID);

        secondImage = createActiveImage("window-cat.jpg", OWNER_ID);
    }


    private StoredObject createActiveImage(
            String filename,
            UUID ownerId
    ) {

        StoredObject image = new StoredObject(
                filename,
                "image/png",
                2048,
                ownerId
        );

        image.markActive(CHECKSUM);

        return image;
    }


    private RagRetrievedChunk createChunk(
            UUID objectId,
            double score,
            String text
    ) {

        return new RagRetrievedChunk(
                UUID.randomUUID(),
                score,
                OWNER_ID,
                objectId,
                UUID.randomUUID(),
                1,
                CHECKSUM,
                "image",
                "internal-image-description.txt",
                0,
                text,
                List.of()
        );
    }


    // ============================================================
    // TEST 1: SUCCESSFUL IMAGE SEARCH
    // ============================================================

    @Test
    void shouldReturnUniqueImagesOrderedByHighestSimilarity() {

        RagRetrievalResponse retrievalResponse =
                new RagRetrievalResponse(
                        List.of(
                                createChunk(
                                        firstImage.getId(),
                                        0.80,
                                        INTERNAL_DESCRIPTION
                                ),
                                createChunk(
                                        secondImage.getId(),
                                        0.93,
                                        "Another internal description."
                                ),
                                createChunk(
                                        firstImage.getId(),
                                        0.97,
                                        "Another chunk of the same image."
                                )
                        ),
                        false
                );

        when(retrievalService.retrieve(
                eq(OWNER_ID),
                eq("cats near windows"),
                isNull(),
                eq(10),
                eq(DocumentSourceType.IMAGE)
        )).thenReturn(retrievalResponse);

        when(objectRepository.findAllByIdsAndOwnerIdAndStatus(
                anyList(),
                eq(OWNER_ID),
                eq(ObjectStatus.ACTIVE)
        )).thenReturn(List.of(secondImage, firstImage));

        ImageSearchResponse response =
                imageSearchService.search(
                        OWNER_ID,
                        " cats near windows ",
                        2
                );

        assertEquals(2, response.results().size());

        // Duplicate chunks must produce one image result.
        assertEquals(
                firstImage.getId(),
                response.results().get(0).objectId()
        );

        assertEquals(
                secondImage.getId(),
                response.results().get(1).objectId()
        );

        // Keep the highest score for the first image.
        assertEquals(
                0.97,
                response.results().get(0).similarityScore(),
                0.0001
        );

        assertEquals(
                0.93,
                response.results().get(1).similarityScore(),
                0.0001
        );

        assertEquals(
                "cat.png",
                response.results().get(0).originalFilename()
        );

        assertEquals(
                "image/png",
                response.results().get(0).contentType()
        );

        assertEquals(
                2048,
                response.results().get(0).sizeBytes()
        );

        assertEquals(
                "/api/objects/" + firstImage.getId(),
                response.results().get(0).downloadUrl()
        );

        verify(retrievalService).retrieve(
                OWNER_ID,
                "cats near windows",
                null,
                10,
                DocumentSourceType.IMAGE
        );

        verify(objectRepository).findAllByIdsAndOwnerIdAndStatus(
                anyList(),
                eq(OWNER_ID),
                eq(ObjectStatus.ACTIVE)
        );
    }


    // ============================================================
    // TEST 2: DESCRIPTION PRIVACY
    // ============================================================

    @Test
    void shouldNeverExposeInternalVlmDescriptions() {

        RagRetrievalResponse retrievalResponse =
                new RagRetrievalResponse(
                        List.of(
                                createChunk(
                                        firstImage.getId(),
                                        0.95,
                                        INTERNAL_DESCRIPTION
                                )
                        ),
                        false
                );

        when(retrievalService.retrieve(
                OWNER_ID,
                "find cats",
                null,
                5,
                DocumentSourceType.IMAGE
        )).thenReturn(retrievalResponse);

        when(objectRepository.findAllByIdsAndOwnerIdAndStatus(
                anyList(),
                eq(OWNER_ID),
                eq(ObjectStatus.ACTIVE)
        )).thenReturn(List.of(firstImage));

        ImageSearchResponse response =
                imageSearchService.search(
                        OWNER_ID,
                        "find cats",
                        1
                );

        String publicJson = JsonMapper.builder()
                .build()
                .writeValueAsString(response);

        assertFalse(
                publicJson.contains(INTERNAL_DESCRIPTION),
                "Internal VLM description must never appear in the response."
        );

        assertFalse(
                publicJson.contains("\"text\""),
                "Public image results must not contain retrieved chunk text."
        );

        assertFalse(
                publicJson.contains("indexVersionId"),
                "Public image results must not expose indexing versions."
        );

        assertFalse(
                publicJson.contains("attemptNumber"),
                "Public image results must not expose indexing attempts."
        );

        assertTrue(
                publicJson.contains(firstImage.getId().toString())
        );
    }


    // ============================================================
    // TEST 3: OWNER AND IMAGE-TYPE VALIDATION
    // ============================================================

    @Test
    void shouldExcludeForeignOwnerAndNonImageObjects() {

        StoredObject foreignImage =
                createActiveImage("foreign.png", OTHER_OWNER_ID);

        StoredObject document = new StoredObject(
                "notes.txt",
                "text/plain",
                1024,
                OWNER_ID
        );

        document.markActive(CHECKSUM);

        RagRetrievalResponse retrievalResponse =
                new RagRetrievalResponse(
                        List.of(
                                createChunk(
                                        foreignImage.getId(),
                                        0.99,
                                        "Foreign image description."
                                ),
                                createChunk(
                                        document.getId(),
                                        0.95,
                                        "Document content."
                                )
                        ),
                        false
                );

        when(retrievalService.retrieve(
                OWNER_ID,
                "search images",
                null,
                10,
                DocumentSourceType.IMAGE
        )).thenReturn(retrievalResponse);

        // Simulate unexpected repository results. The service
        // must independently enforce owner and image-type checks.
        when(objectRepository.findAllByIdsAndOwnerIdAndStatus(
                anyList(),
                eq(OWNER_ID),
                eq(ObjectStatus.ACTIVE)
        )).thenReturn(List.of(foreignImage, document));

        ImageSearchResponse response =
                imageSearchService.search(
                        OWNER_ID,
                        "search images",
                        2
                );

        assertTrue(response.results().isEmpty());
    }


    // ============================================================
    // TEST 4: EMPTY RETRIEVAL RESULTS
    // ============================================================

    @Test
    void shouldReturnEmptyWhenNoImagesMatch() {

        when(retrievalService.retrieve(
                OWNER_ID,
                "unmatched image",
                null,
                10,
                DocumentSourceType.IMAGE
        )).thenReturn(
                new RagRetrievalResponse(
                        List.of(),
                        false
                )
        );

        ImageSearchResponse response =
                imageSearchService.search(
                        OWNER_ID,
                        "unmatched image",
                        2
                );

        assertNotNull(response);
        assertTrue(response.results().isEmpty());

        verifyNoInteractions(objectRepository);
    }


    // ============================================================
    // TEST 5: EMPTY ACTIVE OBJECT LOOKUP
    // ============================================================

    @Test
    void shouldExcludeImagesThatAreNoLongerAvailable() {

        when(retrievalService.retrieve(
                OWNER_ID,
                "cats",
                null,
                5,
                DocumentSourceType.IMAGE
        )).thenReturn(
                new RagRetrievalResponse(
                        List.of(
                                createChunk(
                                        firstImage.getId(),
                                        0.95,
                                        INTERNAL_DESCRIPTION
                                )
                        ),
                        false
                )
        );

        when(objectRepository.findAllByIdsAndOwnerIdAndStatus(
                anyList(),
                eq(OWNER_ID),
                eq(ObjectStatus.ACTIVE)
        )).thenReturn(List.of());

        ImageSearchResponse response =
                imageSearchService.search(
                        OWNER_ID,
                        "cats",
                        1
                );

        assertTrue(response.results().isEmpty());
    }


    // ============================================================
    // TEST 6: REJECT MISSING OWNER
    // ============================================================

    @Test
    void shouldRejectMissingOwner() {

        assertThrows(
                IllegalArgumentException.class,
                () -> imageSearchService.search(
                        null,
                        "cats",
                        5
                )
        );

        verifyNoInteractions(
                retrievalService,
                objectRepository
        );
    }


    // ============================================================
    // TEST 7: REJECT BLANK QUERY
    // ============================================================

    @Test
    void shouldRejectBlankQuery() {

        assertThrows(
                IllegalArgumentException.class,
                () -> imageSearchService.search(
                        OWNER_ID,
                        "   ",
                        5
                )
        );

        verifyNoInteractions(
                retrievalService,
                objectRepository
        );
    }


    // ============================================================
    // TEST 8: REJECT INVALID TOP K
    // ============================================================

    @Test
    void shouldRejectInvalidTopK() {

        assertThrows(
                IllegalArgumentException.class,
                () -> imageSearchService.search(
                        OWNER_ID,
                        "cats",
                        101
                )
        );

        verifyNoInteractions(
                retrievalService,
                objectRepository
        );
    }
}