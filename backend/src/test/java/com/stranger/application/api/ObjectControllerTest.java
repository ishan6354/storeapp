package com.stranger.application.api;

import com.stranger.application.authentication.domain.UserRole;
import com.stranger.application.authentication.security.StoreAppUserPrincipal;
import com.stranger.application.exception.ObjectDeletionPendingException;
import com.stranger.application.service.ObjectService;

import com.stranger.application.web.DownloadResourceCleanupInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;

import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.service.records.ObjectDownload;
import com.stranger.application.storage.DeleteOnCloseResource;
import com.stranger.application.storage.TemporaryDirectoryLease;

import org.springframework.http.HttpHeaders;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

@ExtendWith(MockitoExtension.class)
class ObjectControllerTest {

    @Mock
    private ObjectService objectService;

    private MockMvc mockMvc;

    private UUID objectId;
    private UUID ownerId;

    @BeforeEach
    void setUp() {

        objectId = UUID.randomUUID();
        ownerId = UUID.randomUUID();

        // Create the authenticated user principal used by the controller.
        StoreAppUserPrincipal principal = new StoreAppUserPrincipal(
                ownerId,
                "test@example.com",
                null,
                UserRole.USER,
                true
        );

        /*
         * Configure the security context so that
         * @AuthenticationPrincipal receives our test principal.
         */
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        principal,
                        null,
                        principal.getAuthorities()
                )
        );

        /*
         * Create a lightweight MVC environment containing the real
         * ObjectController and Spring Security's principal resolver.
         */
        mockMvc = MockMvcBuilders
                .standaloneSetup(new ObjectController(objectService))
                .setCustomArgumentResolvers(
                        new AuthenticationPrincipalArgumentResolver()
                )
                // Register the real request-completion cleanup interceptor.
                .addInterceptors(
                        new DownloadResourceCleanupInterceptor()
                )
                .build();
    }

    @AfterEach
    void tearDown() {

        // Prevent authentication from leaking into another test.
        SecurityContextHolder.clearContext();
    }

    @Test
    void shouldReturnAcceptedWhenDistributedDeletionIsPending()
            throws Exception {

        // Simulate a storage-node failure during distributed deletion.
        doThrow(
                new ObjectDeletionPendingException(
                        objectId,
                        new IOException("Storage node is unavailable.")
                )
        ).when(objectService).delete(objectId, ownerId);

        // Send an actual MVC DELETE request.
        mockMvc.perform(
                        delete("/api/objects/{objectId}", objectId)
                )

                // Pending deletion must return HTTP 202.
                .andExpect(status().isAccepted())

                // The response must not contain a response body.
                .andExpect(content().string(""));

        // Verify that the authenticated user's deletion was requested.
        verify(objectService).delete(objectId, ownerId);
    }

    @Test
    void shouldReturnNoContentWhenDeletionCompletes()
            throws Exception {

        // Mockito's default behaviour is successful completion for this
        // void method when no exception has been configured.
        mockMvc.perform(
                        delete("/api/objects/{objectId}", objectId)
                )

                // Successfully completed deletion must return HTTP 204.
                .andExpect(status().isNoContent())

                // No response body should be returned.
                .andExpect(content().string(""));

        verify(objectService).delete(objectId, ownerId);
    }

    @Test
    void shouldCleanAuthenticatedDistributedDownloadWhenRangeIsUnsatisfiable()
            throws Exception {

        byte[] fileContent =
                "authenticated distributed file".getBytes(StandardCharsets.UTF_8);

        Path temporaryDirectory =
                Files.createTempDirectory("storapp-download-");

        Path assembledFile =
                temporaryDirectory.resolve("object.bin");

        Files.write(assembledFile, fileContent);

        Path leaseFile = temporaryDirectory.resolveSibling(
                temporaryDirectory.getFileName() + ".lease"
        );

        TemporaryDirectoryLease lease =
                TemporaryDirectoryLease.acquire(temporaryDirectory);

        AtomicBoolean streamOpened = new AtomicBoolean(false);

        DeleteOnCloseResource resource = new DeleteOnCloseResource(
                assembledFile,
                temporaryDirectory,
                lease
        ) {
            @Override
            public InputStream getInputStream() throws IOException {

                streamOpened.set(true);

                // Let the request-completion interceptor perform cleanup.
                return Files.newInputStream(assembledFile);
            }
        };

        try {

            StoredObject metadata = mock(StoredObject.class);

            when(metadata.getContentType())
                    .thenReturn("application/octet-stream");

            when(metadata.getOriginalFilename())
                    .thenReturn("distributed-file.bin");

            when(metadata.getSizeBytes())
                    .thenReturn((long) fileContent.length);

            when(objectService.download(objectId, ownerId))
                    .thenReturn(new ObjectDownload(metadata, resource));

            mockMvc.perform(
                            get("/api/objects/{objectId}", objectId)
                                    .header(
                                            HttpHeaders.RANGE,
                                            "bytes=1000-2000"
                                    )
                    )
                    .andExpect(status().isRequestedRangeNotSatisfiable());

            assertTrue(
                    streamOpened.get(),
                    "Spring should open the resource during response processing."
            );

            assertFalse(
                    Files.exists(temporaryDirectory),
                    "The temporary download directory should be deleted."
            );

            assertFalse(
                    Files.exists(leaseFile),
                    "The temporary directory lease file should be deleted."
            );

            verify(objectService).download(objectId, ownerId);

        } finally {

            // Prevent temporary test data from remaining after a failed assertion.
            if (Files.exists(temporaryDirectory)
                    || Files.exists(leaseFile)) {

                resource.cleanup();
            }
        }
    }
}