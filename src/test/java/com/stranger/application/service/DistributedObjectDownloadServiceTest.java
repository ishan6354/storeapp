package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ObjectChunk;
import com.stranger.application.domain.ObjectChunkReplica;
import com.stranger.application.domain.StorageMode;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.storage.StorageNodeClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.core.io.Resource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DistributedObjectDownloadServiceTest {

    private static final int CHUNK_NUMBER = 1;

    // Both payloads have the same size but different checksums.
    private static final byte[] VALID_CONTENT =
            "valid object bytes".getBytes(StandardCharsets.UTF_8);

    private static final byte[] CORRUPT_CONTENT =
            "wrong object bytes".getBytes(StandardCharsets.UTF_8);

    @Mock
    private ObjectChunkRepository chunkRepository;

    @Mock
    private ObjectChunkReplicaRepository replicaRepository;

    @Mock
    private StorageNodeClient storageNodeClient;

    @Mock
    private StorageNodeHealthMonitor healthMonitor;

    private DistributedObjectDownloadService downloadService;

    private StorageNodeProperties nodeProperties;

    private StorageNodeProperties.Node healthyNode;

    private StorageNodeProperties.Node unhealthyNode;

    private StoredObject storedObject;

    private ObjectChunkReplica healthyReplica;

    private ObjectChunkReplica unhealthyReplica;

    @BeforeEach
    void setUp() throws NoSuchAlgorithmException {

        // Configure two storage nodes.
        unhealthyNode = new StorageNodeProperties.Node(
                "storage-node-1",
                "http://localhost:8081"
        );

        healthyNode = new StorageNodeProperties.Node(
                "storage-node-2",
                "http://localhost:8082"
        );

        nodeProperties = new StorageNodeProperties(
                List.of(unhealthyNode, healthyNode),
                2
        );

        downloadService = new DistributedObjectDownloadService(
                chunkRepository,
                replicaRepository,
                storageNodeClient,
                nodeProperties,
                healthMonitor
        );

        // Calculate the expected SHA-256 checksum.
        String checksum = sha256(VALID_CONTENT);

        // Create an active distributed object.
        storedObject = new StoredObject(
                "download-test.bin",
                "application/octet-stream",
                VALID_CONTENT.length,
                UUID.randomUUID(),
                StorageMode.DISTRIBUTED
        );

        storedObject.markDistributedActive(checksum);

        UUID objectId = storedObject.getId();

        // Create the logical chunk metadata.
        ObjectChunk chunk = new ObjectChunk(
                objectId,
                CHUNK_NUMBER,
                VALID_CONTENT.length,
                checksum
        );

        // Create two physical replicas.
        healthyReplica = new ObjectChunkReplica(
                objectId,
                CHUNK_NUMBER,
                healthyNode.id()
        );

        unhealthyReplica = new ObjectChunkReplica(
                objectId,
                CHUNK_NUMBER,
                unhealthyNode.id()
        );

        healthyReplica.markAvailable();
        unhealthyReplica.markAvailable();

        // Return the logical chunk.
        when(chunkRepository
                .findAllById_ObjectIdOrderById_ChunkNumberAsc(objectId))
                .thenReturn(List.of(chunk));

        /*
         * Deliberately return the unhealthy replica first.
         *
         * The download service must use health information
         * to reorder these candidates.
         */
        when(replicaRepository
                .findAllById_ObjectIdAndId_ChunkNumber(
                        objectId,
                        CHUNK_NUMBER
                ))
                .thenReturn(List.of(
                        unhealthyReplica,
                        healthyReplica
                ));

        // Only the second node is currently healthy.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of(healthyNode));
    }

    @Test
    void shouldPreferHealthyReplicaOverUnhealthyReplica()
            throws IOException {

        // The healthy node can successfully provide the chunk.
        mockSuccessfulDownload(healthyNode, VALID_CONTENT);

        byte[] downloadedContent = downloadObject();

        assertArrayEquals(VALID_CONTENT, downloadedContent);

        // The healthy node must be contacted.
        verify(storageNodeClient).copyChunkTo(
                eq(healthyNode),
                eq(storedObject.getId()),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );

        // The unhealthy node must not be contacted unnecessarily.
        verify(storageNodeClient, never()).copyChunkTo(
                eq(unhealthyNode),
                eq(storedObject.getId()),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );
    }

    @Test
    void shouldUseUnhealthyReplicaWhenHealthyReplicaFails()
            throws IOException {

        // Simulate a connection failure on the healthy node.
        doThrow(new IOException("Healthy node connection failed"))
                .when(storageNodeClient)
                .copyChunkTo(
                        eq(healthyNode),
                        eq(storedObject.getId()),
                        eq(CHUNK_NUMBER),
                        any(OutputStream.class)
                );

        // The unhealthy node still contains a valid copy.
        mockSuccessfulDownload(unhealthyNode, VALID_CONTENT);

        byte[] downloadedContent = downloadObject();

        assertArrayEquals(VALID_CONTENT, downloadedContent);

        // Verify the healthy node was attempted before the fallback.
        InOrder order = inOrder(storageNodeClient);

        order.verify(storageNodeClient).copyChunkTo(
                eq(healthyNode),
                eq(storedObject.getId()),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );

        order.verify(storageNodeClient).copyChunkTo(
                eq(unhealthyNode),
                eq(storedObject.getId()),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );
    }

    @Test
    void shouldUseAnotherReplicaWhenHealthyReplicaContainsCorruptData()
            throws IOException {

        // The healthy node responds, but its content is corrupted.
        mockSuccessfulDownload(healthyNode, CORRUPT_CONTENT);

        // The fallback node contains the correct content.
        mockSuccessfulDownload(unhealthyNode, VALID_CONTENT);

        byte[] downloadedContent = downloadObject();

        // The final reconstructed object must contain valid data.
        assertArrayEquals(VALID_CONTENT, downloadedContent);

        // Verify the corrupted replica was checked first.
        InOrder order = inOrder(storageNodeClient);

        order.verify(storageNodeClient).copyChunkTo(
                eq(healthyNode),
                eq(storedObject.getId()),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );

        // Verify the fallback supplied the valid content.
        order.verify(storageNodeClient).copyChunkTo(
                eq(unhealthyNode),
                eq(storedObject.getId()),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );
    }

    /*
     * Configure a storage node to write the supplied content
     * directly into the destination stream.
     */
    private void mockSuccessfulDownload(
            StorageNodeProperties.Node node,
            byte[] content
    ) throws IOException {

        doAnswer(invocation -> {

            OutputStream destination = invocation.getArgument(3);

            destination.write(content);

            return null;

        }).when(storageNodeClient).copyChunkTo(
                eq(node),
                eq(storedObject.getId()),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );
    }

    /*
     * Execute the complete download and read the returned Resource.
     *
     * Closing the stream also allows DeleteOnCloseResource
     * to clean up its temporary files.
     */
    private byte[] downloadObject() throws IOException {

        Resource resource = downloadService.download(storedObject);

        try (InputStream input = resource.getInputStream()) {
            return input.readAllBytes();
        }
    }

    // Calculate the SHA-256 checksum used by the object metadata.
    private static String sha256(byte[] content)
            throws NoSuchAlgorithmException {

        MessageDigest digest = MessageDigest.getInstance("SHA-256");

        return HexFormat.of().formatHex(digest.digest(content));
    }
}