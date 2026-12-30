package com.stranger.application.storage;

// Response returned by a storage node's detailed health endpoint.
import com.stranger.application.api.dto.response.StorageNodeHealthResponse;

// Response containing metadata about a successfully stored chunk.
import com.stranger.application.api.dto.response.StoredChunkResponse;

// Configuration containing storage-node addresses and identifiers.
import com.stranger.application.config.StorageNodeProperties;

// Specific exception for a chunk that does not exist on a node.
import com.stranger.application.exception.ChunkMissingOnNodeException;

// Specific exception for an object that has been permanently deleted
// on a storage node.
import com.stranger.application.exception.ObjectDeletedOnStorageNodeException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.UUID;


/**
 * Handles HTTP communication between the coordinator and storage nodes.
 *
 * WHY THIS CLASS EXISTS
 *
 * StoreApp distributes object chunks across multiple storage nodes.
 *
 * The coordinator must communicate with those nodes to:
 *
 * - Check their health and readiness.
 * - Upload object chunks.
 * - Download object chunks.
 * - Delete individual chunks.
 * - Delete all data belonging to an object.
 *
 * Instead of allowing every service to construct HTTP requests
 * independently, this class centralizes all storage-node communication.
 *
 *
 * HTTP CLIENT CONFIGURATION
 *
 * This class creates separate reusable Spring RestClients for storage transfers and health checks.
 *
 * Its underlying Java HTTP client uses:
 *
 * Storage transfers:
 * - 5-second connection timeout.
 * - 2-minute response timeout.
 *
 * Health checks:
 * - 2-second connection timeout.
 * - 3-second response timeout.
 *
 * The connection timeout controls how long the client waits
 * to establish a connection.
 *
 * The read timeout controls how long the client waits for
 * response data.
 *
 *
 * STREAMING
 *
 * Chunk transfers use Spring Resource and OutputStream abstractions.
 *
 * This allows large chunks to be transferred without requiring
 * the entire chunk to be loaded into application memory.
 *
 *
 * ERROR HANDLING
 *
 * Different HTTP failures have different meanings.
 *
 * For example:
 *
 * - HTTP 404 while downloading a chunk means the requested
 *   chunk is missing on that storage node.
 *
 * - HTTP 410 means the object has been permanently deleted
 *   on that storage node.
 *
 * - Other unsuccessful responses are propagated as HTTP-client
 *   exceptions or IOExceptions, depending on the operation.
 *
 * Higher-level services decide how to recover from those failures.
 */
@Service
public class StorageNodeClient {

    /*
     * Reusable HTTP client for communicating with storage nodes.
     *
     * RestClient handles:
     *
     * - Creating HTTP requests.
     * - Setting request headers.
     * - Sending request bodies.
     * - Receiving responses.
     * - Converting JSON responses into Java objects.
     */
    private final RestClient restClient;

    /* Dedicated short-timeout client for node health checks. */
    private final RestClient healthRestClient;


    /**
     * Creates the HTTP client used for all storage-node requests.
     *
     * Spring supplies a preconfigured RestClient.Builder.
     *
     * We customize its underlying HTTP request factory to configure
     * connection and response timeouts.
     *
     * @param builder Spring-managed RestClient builder
     */
    private static final String NODE_AUTH_HEADER =
            "X-StoreApp-Node-Token";


    public StorageNodeClient(
            RestClient.Builder builder,
            @Value("${storeapp.node.shared-token}") String sharedToken
    ) {

        // Require a configured secret before the coordinator starts.
        if (!StringUtils.hasText(sharedToken)) {
            throw new IllegalStateException(
                    "Storage-node shared token must be configured."
            );
        }

        // ========================================================
        // STORAGE TRANSFER HTTP CLIENT
        // ========================================================

        /*
         * Preserve the existing HTTP configuration.
         *
         * Large chunk uploads and downloads may require
         * substantially longer response times.
         */
        HttpClient storageHttpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        JdkClientHttpRequestFactory storageRequestFactory =
                new JdkClientHttpRequestFactory(storageHttpClient);

        storageRequestFactory.setReadTimeout(Duration.ofMinutes(2));

        this.restClient = builder.clone()
                .requestFactory(storageRequestFactory)
                .defaultHeader(NODE_AUTH_HEADER, sharedToken)
                .build();


        // ========================================================
        // DEDICATED HEALTH-CHECK HTTP CLIENT
        // ========================================================

        /*
         * Health checks must fail quickly.
         *
         * They must not inherit the long timeout required
         * for transferring large storage chunks.
         */
        HttpClient healthHttpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();

        JdkClientHttpRequestFactory healthRequestFactory =
                new JdkClientHttpRequestFactory(healthHttpClient);

        healthRequestFactory.setReadTimeout(Duration.ofSeconds(3));

        this.healthRestClient = builder.clone()
                .requestFactory(healthRequestFactory)
                .defaultHeader(NODE_AUTH_HEADER, sharedToken)
                .build();
    }

    // 1. CHECK STORAGE-NODE HEALTH
    // ============================================================

    /**
     * Retrieves detailed health information from a storage node.
     *
     * HTTP ENDPOINT:
     *
     * GET /internal/v1/health
     *
     * The storage node returns information such as:
     *
     * - Its configured node ID.
     * - Application health status.
     * - Whether its storage filesystem is writable.
     * - Whether sufficient storage space remains.
     * - Available storage capacity.
     *
     * The JSON response is converted into StorageNodeHealthResponse.
     *
     * StorageNodeHealthMonitor evaluates the returned information.
     *
     * @param node configured storage node to check
     * @return detailed health information returned by the node
     */
    public StorageNodeHealthResponse checkHealth(
            StorageNodeProperties.Node node
    ) {

        // Remove trailing slashes so the endpoint is constructed correctly.
        String baseUrl = node.baseUrl().replaceAll("/+$", "");


        // Construct the detailed health endpoint.
        String healthUrl = baseUrl + "/internal/v1/health";


        // Send the GET request and convert the JSON response into a Java record.
        return healthRestClient.get()
                .uri(healthUrl)
                .retrieve()
                .body(StorageNodeHealthResponse.class);
    }


    // ============================================================
    // 2. CHECK STORAGE-NODE READINESS
    // ============================================================

    /**
     * Checks whether a storage node is ready to receive requests.
     *
     * HTTP ENDPOINT:
     *
     * GET /readyz
     *
     * This is separate from the detailed health endpoint.
     *
     * A node might be running but temporarily unable to accept
     * application traffic.
     *
     * Therefore, StoreApp checks readiness independently.
     *
     * A successful 2xx response means the node is ready.
     * Any other HTTP status means it is not ready.
     *
     * @param node configured storage node to check
     * @return true when the node responds with a successful HTTP status
     */
    public boolean checkReadiness(
            StorageNodeProperties.Node node
    ) {

        // Remove trailing slashes from the configured base URL.
        String baseUrl = node.baseUrl().replaceAll("/+$", "");


        // Construct the readiness endpoint.
        URI readinessUri = URI.create(baseUrl + "/readyz");


        /*
         * Execute the GET request.
         *
         * exchange() gives us access to the HTTP response without
         * requiring a response body.
         *
         * The monitor only needs to know whether the response
         * indicates readiness.
         */
        return healthRestClient.get()
                .uri(readinessUri)
                .exchange((request, response) ->

                        // Treat every successful 2xx status as ready.
                        response.getStatusCode().is2xxSuccessful()

                );
    }


    // ============================================================
    // 3. STORE A CHUNK ON A STORAGE NODE
    // ============================================================

    /**
     * Uploads one object chunk to a storage node.
     *
     * HTTP ENDPOINT:
     *
     * PUT /internal/v1/objects/{objectId}/chunks/{chunkNumber}
     *
     * REQUEST FORMAT:
     *
     * multipart/form-data
     *
     * The multipart request contains one field:
     *
     * file = actual chunk contents
     *
     *
     * PROCESS
     *
     * 1. Construct the chunk endpoint.
     * 2. Create HTTP headers for the file section.
     * 3. Attach the chunk as a multipart resource.
     * 4. Send the HTTP PUT request.
     * 5. Convert the response JSON into StoredChunkResponse.
     * 6. Reject an empty response.
     *
     * IMPORTANT:
     *
     * This method only confirms what the storage node reports.
     *
     * Higher-level services must independently verify the returned
     * size and checksum before marking the replica AVAILABLE.
     *
     * @param node destination storage node
     * @param objectId ID of the object containing the chunk
     * @param chunkNumber sequential chunk number
     * @param chunk actual chunk contents
     * @return metadata reported by the destination storage node
     */
    public StoredChunkResponse storeChunk(
            StorageNodeProperties.Node node,
            UUID objectId,
            int chunkNumber,
            Resource chunk
    ) {

        // STEP 1: Construct the destination chunk endpoint.
        URI uri = getChunkUri(
                node,
                objectId,
                chunkNumber
        );


        // STEP 2: Prepare HTTP headers for the multipart file section.
        HttpHeaders fileHeaders = new HttpHeaders();


        // The uploaded chunk is binary data.
        fileHeaders.setContentType(MediaType.APPLICATION_OCTET_STREAM);


        /*
         * A multipart file section should have a filename.
         *
         * Resource.getFilename() may return null for some Resource
         * implementations.
         *
         * Provide a predictable fallback filename in that situation.
         */
        String filename = chunk.getFilename();

        if (filename == null) {

            filename = "chunk-" + chunkNumber + ".bin";
        }


        // Tell the receiving server that this multipart section is called "file".
        fileHeaders.setContentDisposition(
                ContentDisposition.formData()
                        .name("file")
                        .filename(filename)
                        .build()
        );


        // STEP 3: Wrap the actual chunk and its headers into one HTTP entity.
        HttpEntity<Resource> filePart = new HttpEntity<>(
                chunk,
                fileHeaders
        );


        /*
         * A multipart request can contain multiple named sections.
         *
         * LinkedMultiValueMap stores those sections under their
         * corresponding form-field names.
         */
        MultiValueMap<String, Object> multipartBody =
                new LinkedMultiValueMap<>();


        // Add the chunk under the multipart field named "file".
        multipartBody.add("file", filePart);


        // STEP 4: Send the multipart PUT request.
        StoredChunkResponse response = restClient.put()
                .uri(uri)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(multipartBody)
                .retrieve()


                /*
                 * HTTP 410 means the storage node has already
                 * permanently deleted this object.
                 *
                 * Convert that HTTP response into a domain-specific
                 * exception so higher-level services can handle it.
                 */
                .onStatus(
                        status -> status.value() == 410,
                        (request, responseEntity) -> {

                            throw new ObjectDeletedOnStorageNodeException(
                                    node.id(),
                                    objectId
                            );
                        }
                )

                // Convert the successful JSON response into Java metadata.
                .body(StoredChunkResponse.class);


        /*
         * A successful HTTP response must contain chunk metadata.
         *
         * Without that information, higher-level services cannot
         * verify the stored chunk.
         */
        if (response == null) {

            throw new IllegalStateException(
                    "Storage node returned an empty response."
            );
        }


        // Return the storage node's reported metadata to the caller.
        return response;
    }


    // ============================================================
    // 4. DOWNLOAD A CHUNK INTO AN OUTPUT STREAM
    // ============================================================

    /**
     * Downloads a chunk from a storage node and streams it
     * directly into the supplied OutputStream.
     *
     * HTTP ENDPOINT:
     *
     * GET /internal/v1/objects/{objectId}/chunks/{chunkNumber}
     *
     * WHY ACCEPT AN OutputStream?
     *
     * The caller decides where the downloaded bytes should go.
     *
     * Examples:
     *
     * - A temporary file during distributed object download.
     * - A temporary file during replica repair.
     * - A digest stream during replica verification.
     *
     * This avoids loading the entire chunk into memory.
     *
     *
     * SPECIAL HTTP RESPONSES
     *
     * 404:
     * The requested chunk does not exist on this storage node.
     *
     * 410:
     * The object has been permanently deleted on this storage node.
     *
     * Other unsuccessful statuses:
     * The storage node could not complete the requested operation.
     *
     * @param node source storage node
     * @param objectId ID of the object containing the chunk
     * @param chunkNumber sequential chunk number
     * @param destination output stream receiving the downloaded bytes
     * @throws IOException if the transfer fails or the node
     *         returns an unsuccessful HTTP response
     */
    public void copyChunkTo(
            StorageNodeProperties.Node node,
            UUID objectId,
            int chunkNumber,
            OutputStream destination
    ) throws IOException {

        // STEP 1: Construct the chunk download endpoint.
        URI uri = getChunkUri(
                node,
                objectId,
                chunkNumber
        );


        /*
         * STEP 2: Execute the GET request.
         *
         * exchange() gives us direct access to the HTTP response.
         *
         * This is useful because we need to inspect specific status
         * codes before streaming the response body.
         */
        restClient.get()
                .uri(uri)
                .exchange((request, response) -> {

                    int status = response.getStatusCode().value();


                    /*
                     * HTTP 410 means the object is permanently deleted.
                     *
                     * The caller may need to update replica metadata
                     * rather than treating this as a temporary network error.
                     */
                    if (status == 410) {

                        throw new ObjectDeletedOnStorageNodeException(
                                node.id(),
                                objectId
                        );
                    }


                    /*
                     * HTTP 404 means the storage node does not contain
                     * the requested chunk.
                     *
                     * This is different from an unavailable node:
                     * the node responded, but the chunk was missing.
                     */
                    if (status == 404) {

                        throw new ChunkMissingOnNodeException(
                                node.id(),
                                objectId,
                                chunkNumber
                        );
                    }


                    /*
                     * Handle every other unsuccessful response.
                     *
                     * The caller receives an IOException containing
                     * the storage node ID and HTTP status.
                     */
                    if (!response.getStatusCode().is2xxSuccessful()) {

                        throw new IOException(
                                "Storage node " + node.id()
                                        + " returned HTTP status " + status
                        );
                    }


                    /*
                     * STEP 3: Stream the response body.
                     *
                     * The input stream represents the chunk bytes
                     * received over HTTP.
                     *
                     * transferTo() copies those bytes directly into
                     * the caller-provided output stream.
                     *
                     * try-with-resources automatically closes
                     * the HTTP response input stream.
                     *
                     * The destination stream belongs to the caller,
                     * so this method does not close it.
                     */
                    try (var inputStream = response.getBody()) {

                        inputStream.transferTo(destination);
                    }


                    // The caller does not need an HTTP response body result.
                    return null;
                });
    }


    // ============================================================
    // 5. DELETE ONE CHUNK
    // ============================================================

    /**
     * Deletes one physical chunk from a storage node.
     *
     * HTTP ENDPOINT:
     *
     * DELETE /internal/v1/objects/{objectId}/chunks/{chunkNumber}
     *
     * Used by:
     *
     * - CorruptReplicaCleanupService.
     * - ExcessReplicaCleanupService.
     *
     * This method removes physical data only.
     *
     * The calling service is responsible for updating PostgreSQL
     * metadata after physical deletion succeeds.
     *
     * @param node storage node containing the replica
     * @param objectId ID of the object
     * @param chunkNumber chunk to delete
     */
    public void deleteChunk(
            StorageNodeProperties.Node node,
            UUID objectId,
            int chunkNumber
    ) {

        // Construct the chunk-specific DELETE endpoint.
        URI uri = getChunkUri(
                node,
                objectId,
                chunkNumber
        );


        // Send the deletion request.
        //
        // An unsuccessful HTTP response is propagated as an exception.
        restClient.delete()
                .uri(uri)
                .retrieve()
                .toBodilessEntity();
    }


    // ============================================================
    // 6. DELETE ALL DATA BELONGING TO AN OBJECT
    // ============================================================

    /**
     * Deletes all physical data belonging to an object
     * from one storage node.
     *
     * HTTP ENDPOINT:
     *
     * DELETE /internal/v1/objects/{objectId}
     *
     * This differs from deleteChunk():
     *
     * deleteChunk() removes one specific chunk.
     *
     * deleteObject() asks the storage node to remove all data
     * associated with the specified object.
     *
     * DistributedObjectDeletionService calls this method for
     * every configured storage node.
     *
     * @param node storage node where the object should be deleted
     * @param objectId ID of the object to delete
     */
    public void deleteObject(
            StorageNodeProperties.Node node,
            UUID objectId
    ) {

        // Remove trailing slashes from the configured node URL.
        String baseUrl = node.baseUrl().replaceAll("/+$", "");


        // Construct the object-wide deletion endpoint.
        URI uri = URI.create(
                baseUrl + "/internal/v1/objects/" + objectId
        );


        /*
         * Send the DELETE request.
         *
         * This endpoint removes all physical chunks belonging
         * to the object on the selected storage node.
         *
         * An unsuccessful HTTP response propagates as an exception.
         */
        restClient.delete()
                .uri(uri)
                .retrieve()
                .toBodilessEntity();
    }


    // ============================================================
    // 7. CONSTRUCT A CHUNK ENDPOINT
    // ============================================================

    /**
     * Constructs the URI used to access one chunk on a storage node.
     *
     * Example:
     *
     * Base URL:
     * http://localhost:8081
     *
     * Object ID:
     * f804e261-25ac-4fd5-aec5-a30edfbf28f2
     *
     * Chunk number:
     * 1
     *
     * Result:
     * http://localhost:8081/internal/v1/objects/
     * f804e261-25ac-4fd5-aec5-a30edfbf28f2/chunks/1
     *
     * Keeping URI construction in one method ensures that uploading,
     * downloading and deleting chunks use the same endpoint structure.
     *
     * This is a private helper because only StorageNodeClient
     * needs to construct these URIs.
     *
     * @param node storage node being contacted
     * @param objectId ID of the object
     * @param chunkNumber sequential chunk number
     * @return complete URI of the chunk endpoint
     */
    private URI getChunkUri(
            StorageNodeProperties.Node node,
            UUID objectId,
            int chunkNumber
    ) {

        // Remove trailing slashes to avoid malformed URLs.
        String baseUrl = node.baseUrl().replaceAll("/+$", "");


        // Construct and return the complete chunk endpoint.
        return URI.create(
                baseUrl
                        + "/internal/v1/objects/"
                        + objectId
                        + "/chunks/"
                        + chunkNumber
        );
    }
}