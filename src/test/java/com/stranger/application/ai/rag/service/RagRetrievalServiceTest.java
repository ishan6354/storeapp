package com.stranger.application.ai.rag.service;

import com.stranger.application.ai.rag.client.RagAnswerResponse;
import com.stranger.application.ai.rag.client.RagClient;
import com.stranger.application.ai.rag.client.RagRetrievalResponse;
import com.stranger.application.ai.rag.client.RagPublishedVersion;

import com.stranger.application.ai.rag.domain.DocumentIndexStatus;
import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.DocumentSourceType;

import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;
import com.stranger.application.domain.ObjectStatus;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


@ExtendWith(MockitoExtension.class)
class RagRetrievalServiceTest {

    private static final UUID OWNER_ID = UUID.randomUUID();

    private static final UUID OBJECT_ID = UUID.randomUUID();

    private static final int TOP_K = 5;

    @Mock
    private DocumentIndexVersionRepository indexVersionRepository;

    @Mock
    private RagClient ragClient;

    @InjectMocks
    private RagRetrievalService retrievalService;

    private RagRetrievalResponse expectedResponse;

    private DocumentIndexVersion publishedVersion;

    @BeforeEach
    void setUp() {

        expectedResponse = new RagRetrievalResponse(
                List.of(),
                false
        );

        publishedVersion = createPublishedVersion(
                OWNER_ID,
                OBJECT_ID,
                DocumentSourceType.DOCUMENT
        );
    }

    private DocumentIndexVersion createPublishedVersion(
            UUID ownerId,
            UUID objectId,
            DocumentSourceType sourceType
    ) {

        DocumentIndexVersion version =
                new DocumentIndexVersion(
                        ownerId,
                        objectId,
                        UUID.randomUUID(),
                        "a".repeat(64),
                        sourceType
                );

        version.recordIndexedChunks(1);
        version.publish(Instant.now(), 1);

        return version;
    }

    // ============================================================
    // RETRIEVAL
    // ============================================================

    @Test
    void shouldRetrieveUsingPublishedVersionsForActiveObjects() {

        when(indexVersionRepository
                .findAllPublishedForActiveObjects(
                        OWNER_ID,
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                ))
                .thenReturn(List.of(publishedVersion));

        when(ragClient.retrieve(
                OWNER_ID,
                "summarize my documents",
                List.of(new RagPublishedVersion(publishedVersion.getId(), 1)),
                null,
                TOP_K,
                null
        )).thenReturn(expectedResponse);

        RagRetrievalResponse response =
                retrievalService.retrieve(
                        OWNER_ID,
                        "summarize my documents",
                        null,
                        TOP_K,
                        null
                );

        assertSame(expectedResponse, response);

        verify(indexVersionRepository)
                .findAllPublishedForActiveObjects(
                        OWNER_ID,
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                );

        verify(ragClient).retrieve(
                OWNER_ID,
                "summarize my documents",
                List.of(new RagPublishedVersion(publishedVersion.getId(), 1)),
                null,
                TOP_K,
                null
        );
    }

    @Test
    void shouldFilterPublishedVersionsBySelectedObjectsAndSource() {

        when(indexVersionRepository
                .findAllPublishedForActiveObjectsByObjectIdsAndSourceType(
                        OWNER_ID,
                        List.of(OBJECT_ID),
                        DocumentSourceType.DOCUMENT,
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                ))
                .thenReturn(List.of(publishedVersion));

        when(ragClient.retrieve(
                OWNER_ID,
                "find the report",
                List.of(new RagPublishedVersion(publishedVersion.getId(), 1)),
                List.of(OBJECT_ID),
                TOP_K,
                "document"
        )).thenReturn(expectedResponse);

        RagRetrievalResponse response =
                retrievalService.retrieve(
                        OWNER_ID,
                        "find the report",
                        List.of(OBJECT_ID),
                        TOP_K,
                        DocumentSourceType.DOCUMENT
                );

        assertSame(expectedResponse, response);

        verify(indexVersionRepository)
                .findAllPublishedForActiveObjectsByObjectIdsAndSourceType(
                        OWNER_ID,
                        List.of(OBJECT_ID),
                        DocumentSourceType.DOCUMENT,
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                );
    }

    @Test
    void shouldFilterPublishedVersionsBySelectedObjects() {

        when(indexVersionRepository
                .findAllPublishedForActiveObjectsByObjectIds(
                        OWNER_ID,
                        List.of(OBJECT_ID),
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                ))
                .thenReturn(List.of(publishedVersion));

        when(ragClient.retrieve(
                OWNER_ID,
                "find the report",
                List.of(new RagPublishedVersion(publishedVersion.getId(), 1)),
                List.of(OBJECT_ID),
                TOP_K,
                null
        )).thenReturn(expectedResponse);

        RagRetrievalResponse response =
                retrievalService.retrieve(
                        OWNER_ID,
                        "find the report",
                        List.of(OBJECT_ID),
                        TOP_K,
                        null
                );

        assertSame(expectedResponse, response);

        verify(indexVersionRepository)
                .findAllPublishedForActiveObjectsByObjectIds(
                        OWNER_ID,
                        List.of(OBJECT_ID),
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                );
    }

    @Test
    void shouldFilterPublishedVersionsBySourceType() {

        when(indexVersionRepository
                .findAllPublishedForActiveObjectsBySourceType(
                        OWNER_ID,
                        DocumentSourceType.DOCUMENT,
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                ))
                .thenReturn(List.of(publishedVersion));

        when(ragClient.retrieve(
                OWNER_ID,
                "find the report",
                List.of(new RagPublishedVersion(publishedVersion.getId(), 1)),
                null,
                TOP_K,
                "document"
        )).thenReturn(expectedResponse);

        RagRetrievalResponse response =
                retrievalService.retrieve(
                        OWNER_ID,
                        "find the report",
                        null,
                        TOP_K,
                        DocumentSourceType.DOCUMENT
                );

        assertSame(expectedResponse, response);

        verify(indexVersionRepository)
                .findAllPublishedForActiveObjectsBySourceType(
                        OWNER_ID,
                        DocumentSourceType.DOCUMENT,
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                );
    }

    // ============================================================
    // EMPTY RESULTS AND FILTERS
    // ============================================================

    @Test
    void shouldReturnEmptyWhenNoPublishedVersionsExist() {

        when(indexVersionRepository
                .findAllPublishedForActiveObjects(
                        OWNER_ID,
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                ))
                .thenReturn(List.of());

        RagRetrievalResponse response =
                retrievalService.retrieve(
                        OWNER_ID,
                        "find something",
                        null,
                        TOP_K,
                        null
                );

        assertNotNull(response);
        assertTrue(response.results().isEmpty());
        assertFalse(response.cacheHit());

        verifyNoInteractions(ragClient);
    }

    @Test
    void shouldNotQueryWhenObjectSelectionIsEmpty() {

        RagRetrievalResponse response =
                retrievalService.retrieve(
                        OWNER_ID,
                        "find something",
                        List.of(),
                        TOP_K,
                        null
                );

        assertNotNull(response);
        assertTrue(response.results().isEmpty());
        assertFalse(response.cacheHit());

        verifyNoInteractions(indexVersionRepository);
        verifyNoInteractions(ragClient);
    }

    // ============================================================
    // OBJECT FILTER VALIDATION
    // ============================================================

    @Test
    void shouldDeduplicateObjectIds() {

        when(indexVersionRepository
                .findAllPublishedForActiveObjectsByObjectIds(
                        OWNER_ID,
                        List.of(OBJECT_ID),
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                ))
                .thenReturn(List.of(publishedVersion));

        when(ragClient.retrieve(
                OWNER_ID,
                "find something",
                List.of(new RagPublishedVersion(publishedVersion.getId(), 1)),
                List.of(OBJECT_ID),
                TOP_K,
                null
        )).thenReturn(expectedResponse);

        retrievalService.retrieve(
                OWNER_ID,
                "find something",
                List.of(OBJECT_ID, OBJECT_ID),
                TOP_K,
                null
        );

        verify(ragClient).retrieve(
                OWNER_ID,
                "find something",
                List.of(new RagPublishedVersion(publishedVersion.getId(), 1)),
                List.of(OBJECT_ID),
                TOP_K,
                null
        );
    }

    @Test
    void shouldRejectNullObjectIds() {

        assertThrows(
                IllegalArgumentException.class,
                () -> retrievalService.retrieve(
                        OWNER_ID,
                        "find something",
                        java.util.Arrays.asList(OBJECT_ID, null),
                        TOP_K,
                        null
                )
        );

        verifyNoInteractions(indexVersionRepository);
        verifyNoInteractions(ragClient);
    }

    // ============================================================
    // REQUEST VALIDATION
    // ============================================================

    @Test
    void shouldRejectInvalidTopK() {

        assertThrows(
                IllegalArgumentException.class,
                () -> retrievalService.retrieve(
                        OWNER_ID,
                        "find something",
                        null,
                        101,
                        null
                )
        );

        verifyNoInteractions(indexVersionRepository);
        verifyNoInteractions(ragClient);
    }

    @Test
    void shouldRejectMissingOwner() {

        assertThrows(
                IllegalArgumentException.class,
                () -> retrievalService.retrieve(
                        null,
                        "find something",
                        null,
                        TOP_K,
                        null
                )
        );

        verifyNoInteractions(indexVersionRepository);
        verifyNoInteractions(ragClient);
    }

    @Test
    void shouldRejectBlankQuery() {

        assertThrows(
                IllegalArgumentException.class,
                () -> retrievalService.retrieve(
                        OWNER_ID,
                        "   ",
                        null,
                        TOP_K,
                        null
                )
        );

        verifyNoInteractions(indexVersionRepository);
        verifyNoInteractions(ragClient);
    }

    // ============================================================
// QUESTION ANSWERING
// ============================================================

    @Test
    void shouldAnswerUsingPublishedVersionsForActiveObjects() {

        RagAnswerResponse expectedAnswer = new RagAnswerResponse(
                "The document contains the requested information.",
                true,
                List.of(),
                false
        );

        when(indexVersionRepository.findAllPublishedForActiveObjects(
                OWNER_ID,
                DocumentIndexStatus.PUBLISHED,
                ObjectStatus.ACTIVE
        )).thenReturn(List.of(publishedVersion));

        when(ragClient.answer(
                OWNER_ID,
                "summarize my documents",
                List.of(new RagPublishedVersion(publishedVersion.getId(), 1)),
                null,
                TOP_K,
                null
        )).thenReturn(expectedAnswer);

        RagAnswerResponse response = retrievalService.answer(
                OWNER_ID,
                " summarize my documents ",
                null,
                TOP_K,
                null
        );

        assertSame(expectedAnswer, response);

        verify(indexVersionRepository).findAllPublishedForActiveObjects(
                OWNER_ID,
                DocumentIndexStatus.PUBLISHED,
                ObjectStatus.ACTIVE
        );

        verify(ragClient).answer(
                OWNER_ID,
                "summarize my documents",
                List.of(new RagPublishedVersion(publishedVersion.getId(), 1)),
                null,
                TOP_K,
                null
        );
    }


    @Test
    void shouldFilterAnswerVersionsBySelectedObjectsAndSourceType() {

        RagAnswerResponse expectedAnswer = new RagAnswerResponse(
                "The report contains the requested information.",
                true,
                List.of(),
                false
        );

        when(indexVersionRepository
                .findAllPublishedForActiveObjectsByObjectIdsAndSourceType(
                        OWNER_ID,
                        List.of(OBJECT_ID),
                        DocumentSourceType.DOCUMENT,
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                ))
                .thenReturn(List.of(publishedVersion));

        when(ragClient.answer(
                OWNER_ID,
                "find the report",
                List.of(new RagPublishedVersion(publishedVersion.getId(), 1)),
                List.of(OBJECT_ID),
                TOP_K,
                "document"
        )).thenReturn(expectedAnswer);

        RagAnswerResponse response = retrievalService.answer(
                OWNER_ID,
                "find the report",
                List.of(OBJECT_ID),
                TOP_K,
                DocumentSourceType.DOCUMENT
        );

        assertSame(expectedAnswer, response);

        verify(indexVersionRepository)
                .findAllPublishedForActiveObjectsByObjectIdsAndSourceType(
                        OWNER_ID,
                        List.of(OBJECT_ID),
                        DocumentSourceType.DOCUMENT,
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                );

        verify(ragClient).answer(
                OWNER_ID,
                "find the report",
                List.of(new RagPublishedVersion(publishedVersion.getId(), 1)),
                List.of(OBJECT_ID),
                TOP_K,
                "document"
        );
    }


    @Test
    void shouldForwardEmptyPublishedVersionsForInsufficientEvidenceAnswer() {

        RagAnswerResponse expectedAnswer = new RagAnswerResponse(
                "There is insufficient evidence in the indexed documents.",
                false,
                List.of(),
                false
        );

        when(indexVersionRepository.findAllPublishedForActiveObjects(
                OWNER_ID,
                DocumentIndexStatus.PUBLISHED,
                ObjectStatus.ACTIVE
        )).thenReturn(List.of());

        when(ragClient.answer(
                OWNER_ID,
                "find something",
                List.of(),
                null,
                TOP_K,
                null
        )).thenReturn(expectedAnswer);

        RagAnswerResponse response = retrievalService.answer(
                OWNER_ID,
                "find something",
                null,
                TOP_K,
                null
        );

        assertSame(expectedAnswer, response);
        assertFalse(response.hasSufficientEvidence());
        assertTrue(response.sources().isEmpty());

        verify(ragClient).answer(
                OWNER_ID,
                "find something",
                List.of(),
                null,
                TOP_K,
                null
        );
    }


    @Test
    void shouldNotQueryRepositoryForEmptyAnswerObjectSelection() {

        RagAnswerResponse expectedAnswer = new RagAnswerResponse(
                "There is insufficient evidence.",
                false,
                List.of(),
                false
        );

        when(ragClient.answer(
                OWNER_ID,
                "find something",
                List.of(),
                List.of(),
                TOP_K,
                null
        )).thenReturn(expectedAnswer);

        RagAnswerResponse response = retrievalService.answer(
                OWNER_ID,
                "find something",
                List.of(),
                TOP_K,
                null
        );

        assertSame(expectedAnswer, response);

        verifyNoInteractions(indexVersionRepository);

        verify(ragClient).answer(
                OWNER_ID,
                "find something",
                List.of(),
                List.of(),
                TOP_K,
                null
        );
    }


    @Test
    void shouldDeduplicateAnswerObjectIds() {

        when(indexVersionRepository
                .findAllPublishedForActiveObjectsByObjectIds(
                        OWNER_ID,
                        List.of(OBJECT_ID),
                        DocumentIndexStatus.PUBLISHED,
                        ObjectStatus.ACTIVE
                ))
                .thenReturn(List.of(publishedVersion));

        when(ragClient.answer(
                OWNER_ID,
                "find something",
                List.of(new RagPublishedVersion(publishedVersion.getId(), 1)),
                List.of(OBJECT_ID),
                TOP_K,
                null
        )).thenReturn(new RagAnswerResponse(
                "Found relevant information.",
                true,
                List.of(),
                false
        ));

        retrievalService.answer(
                OWNER_ID,
                "find something",
                List.of(OBJECT_ID, OBJECT_ID),
                TOP_K,
                null
        );

        verify(ragClient).answer(
                OWNER_ID,
                "find something",
                List.of(new RagPublishedVersion(publishedVersion.getId(), 1)),
                List.of(OBJECT_ID),
                TOP_K,
                null
        );
    }


    @Test
    void shouldRejectQuestionLongerThan8000Characters() {

        assertThrows(
                IllegalArgumentException.class,
                () -> retrievalService.answer(
                        OWNER_ID,
                        "a".repeat(8001),
                        null,
                        TOP_K,
                        null
                )
        );

        verifyNoInteractions(indexVersionRepository);
        verifyNoInteractions(ragClient);
    }


    @Test
    void shouldRejectBlankAnswerQuestion() {

        assertThrows(
                IllegalArgumentException.class,
                () -> retrievalService.answer(
                        OWNER_ID,
                        "   ",
                        null,
                        TOP_K,
                        null
                )
        );

        verifyNoInteractions(indexVersionRepository);
        verifyNoInteractions(ragClient);
    }


    @Test
    void shouldRejectNullAnswerOwner() {

        assertThrows(
                IllegalArgumentException.class,
                () -> retrievalService.answer(
                        null,
                        "find something",
                        null,
                        TOP_K,
                        null
                )
        );

        verifyNoInteractions(indexVersionRepository);
        verifyNoInteractions(ragClient);
    }


    @Test
    void shouldRejectInvalidAnswerTopK() {

        assertThrows(
                IllegalArgumentException.class,
                () -> retrievalService.answer(
                        OWNER_ID,
                        "find something",
                        null,
                        101,
                        null
                )
        );

        verifyNoInteractions(indexVersionRepository);
        verifyNoInteractions(ragClient);
    }


    @Test
    void shouldRejectNullAnswerObjectIds() {

        assertThrows(
                IllegalArgumentException.class,
                () -> retrievalService.answer(
                        OWNER_ID,
                        "find something",
                        java.util.Arrays.asList(OBJECT_ID, null),
                        TOP_K,
                        null
                )
        );

        verifyNoInteractions(indexVersionRepository);
        verifyNoInteractions(ragClient);
    }
}