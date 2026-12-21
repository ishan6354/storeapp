package com.stranger.application.storage;

import com.stranger.application.api.dto.response.StorageNodeHealthResponse;
import com.stranger.application.api.dto.response.StoredChunkResponse;
import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.exception.ChunkMissingOnNodeException;
import com.stranger.application.exception.ObjectDeletedOnStorageNodeException;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.UUID;

@Service
public class StorageNodeClient {

    private final RestClient restClient;

    public StorageNodeClient(RestClient.Builder builder) {

        // Configure the underlying Java HTTP client.
        // Connection attempts will time out after five seconds.
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        // Configure the timeout for receiving data from a node.
        JdkClientHttpRequestFactory requestFactory =
                new JdkClientHttpRequestFactory(httpClient);

        requestFactory.setReadTimeout(Duration.ofMinutes(2));

        // Build one reusable RestClient using Spring Boot's
        // preconfigured builder and our custom HTTP request factory.
        this.restClient = builder
                .requestFactory(requestFactory)
                .build();
    }

    public StorageNodeHealthResponse checkHealth(
            StorageNodeProperties.Node node
    ) {

        // Construct the health endpoint for the selected storage node.
        String baseUrl = node.baseUrl().replaceAll("/+$", "");

        String healthUrl = baseUrl + "/internal/v1/health";

        // Send an HTTP GET request and deserialize the JSON response.
        return restClient.get()
                .uri(healthUrl)
                .retrieve()
                .body(StorageNodeHealthResponse.class);
    }

    public boolean checkReadiness(
            StorageNodeProperties.Node node
    ) {

        // Construct the readiness endpoint of the storage node.
        String baseUrl = node.baseUrl().replaceAll("/+$", "");

        URI readinessUri = URI.create(baseUrl + "/readyz");

        // A 2xx response means the storage node is ready.
        // A 503 response means it is alive but cannot receive traffic.
        // Other unsuccessful responses are also treated as not ready.
        return restClient.get()
                .uri(readinessUri)
                .exchange((request, response) ->
                        response.getStatusCode().is2xxSuccessful()
                );
    }

    public StoredChunkResponse storeChunk(
            StorageNodeProperties.Node node,
            UUID objectId,
            int chunkNumber,
            Resource chunk
    ) {

        // Construct the storage-node endpoint.
        URI uri = getChunkUri(node, objectId, chunkNumber);

        // Configure the headers for the multipart file.
        HttpHeaders fileHeaders = new HttpHeaders();

        fileHeaders.setContentType(MediaType.APPLICATION_OCTET_STREAM);

        // Use the resource filename, or generate one if unavailable.
        String filename = chunk.getFilename();

        if (filename == null) {
            filename = "chunk-" + chunkNumber + ".bin";
        }

        fileHeaders.setContentDisposition(
                ContentDisposition.formData()
                        .name("file")
                        .filename(filename)
                        .build()
        );

        // Wrap the actual chunk as a multipart file section.
        HttpEntity<Resource> filePart = new HttpEntity<>(
                chunk,
                fileHeaders
        );

        MultiValueMap<String, Object> multipartBody =
                new LinkedMultiValueMap<>();

        multipartBody.add("file", filePart);


        StoredChunkResponse response = restClient.put()
                .uri(uri)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(multipartBody)
                .retrieve()

                // Detect attempts to write into an already deleted object.
                .onStatus(
                        status -> status.value() == 410,
                        (request, responseEntity) -> {
                            throw new ObjectDeletedOnStorageNodeException(
                                    node.id(),
                                    objectId
                            );
                        }
                )

                .body(StoredChunkResponse.class);

        // Ensure the node actually returned its chunk metadata.
        if (response == null) {
            throw new IllegalStateException(
                    "Storage node returned an empty response."
            );
        }

        return response;
    }

    public void copyChunkTo(
            StorageNodeProperties.Node node,
            UUID objectId,
            int chunkNumber,
            OutputStream destination
    ) throws IOException {

        // Construct the GET endpoint.
        URI uri = getChunkUri(node, objectId, chunkNumber);

        // Execute the GET request and process the response as a stream.
        restClient.get()
                .uri(uri)
                .exchange((request, response) -> {

                    int status = response.getStatusCode().value();

                    // The storage node has permanently tombstoned this object.
                    if (status == 410) {
                        throw new ObjectDeletedOnStorageNodeException(
                                node.id(),
                                objectId
                        );
                    }

                    // The node responded successfully, but the requested chunk is missing.
                    if (status == 404) {
                        throw new ChunkMissingOnNodeException(
                                node.id(),
                                objectId,
                                chunkNumber
                        );
                    }

                    // Other unsuccessful responses indicate a node-side request failure.
                    if (!response.getStatusCode().is2xxSuccessful()) {
                        throw new IOException(
                                "Storage node " + node.id()
                                        + " returned HTTP status " + status
                        );
                    }

                    // Stream the chunk directly to the supplied destination.
                    try (var inputStream = response.getBody()) {
                        inputStream.transferTo(destination);
                    }

                    return null;
                });
    }

    public void deleteChunk(
            StorageNodeProperties.Node node,
            UUID objectId,
            int chunkNumber
    ) {

        // Construct the DELETE endpoint.
        URI uri = getChunkUri(node, objectId, chunkNumber);

        // Request deletion from the storage node.
        restClient.delete()
                .uri(uri)
                .retrieve()
                .toBodilessEntity();
    }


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

        // Request deletion of all physical data belonging to this object.
        // An unsuccessful HTTP response will propagate as an exception.
        restClient.delete()
                .uri(uri)
                .retrieve()
                .toBodilessEntity();
    }

    private URI getChunkUri(
            StorageNodeProperties.Node node,
            UUID objectId,
            int chunkNumber
    ) {

        // Remove trailing slashes from the configured node URL.
        String baseUrl = node.baseUrl().replaceAll("/+$", "");

        return URI.create(
                baseUrl
                        + "/internal/v1/objects/"
                        + objectId
                        + "/chunks/"
                        + chunkNumber
        );
    }
}