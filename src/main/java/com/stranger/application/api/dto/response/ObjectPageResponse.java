package com.stranger.application.api.dto.response;

// Database entity representing an individual stored object.
import com.stranger.application.domain.StoredObject;

// Spring Data pagination abstraction.
import org.springframework.data.domain.Page;

import java.util.List;


/**
 * Represents a paginated collection of objects returned by the REST API.
 *
 * WHY THIS CLASS EXISTS
 *
 * When a client requests a list of objects, StoreApp does not return
 * the entire object collection at once.
 *
 * Instead, ObjectService retrieves one page of results using
 * Spring Data's Page<StoredObject>.
 *
 * This class converts that internal Page into a response structure
 * suitable for API clients.
 *
 *
 * EXAMPLE REQUEST
 *
 * GET /api/objects?page=0&size=20
 *
 *
 * RESPONSE STRUCTURE
 *
 * content:
 * Objects included in the current page.
 *
 * page:
 * Zero-based index of the current page.
 *
 * size:
 * Maximum number of objects requested per page.
 *
 * totalElements:
 * Total number of matching objects across all pages.
 *
 * totalPages:
 * Total number of pages available.
 *
 * first:
 * True when the current page is the first page.
 *
 * last:
 * True when the current page is the last page.
 *
 *
 * CONVERSION
 *
 * The from() factory method performs two operations:
 *
 * 1. Converts every StoredObject into an ObjectResponse.
 * 2. Copies the pagination information from Spring's Page.
 *
 * The API therefore exposes ObjectResponse objects rather than
 * exposing the internal JPA entities directly.
 *
 *
 * WHY THIS IS A RECORD
 *
 * This class only carries response data.
 *
 * Java records automatically generate:
 *
 * - A constructor.
 * - Accessor methods for all components.
 * - equals().
 * - hashCode().
 * - toString().
 *
 * @param content objects included in the current page
 * @param page zero-based current page number
 * @param size maximum number of objects per page
 * @param totalElements total number of matching objects
 * @param totalPages total number of available pages
 * @param first whether this is the first page
 * @param last whether this is the last page
 */
public record ObjectPageResponse(

        // API representations of the objects on the current page.
        List<ObjectResponse> content,

        // Zero-based index of the current page.
        int page,

        // Maximum number of objects requested per page.
        int size,

        // Total number of objects matching the query.
        long totalElements,

        // Total number of pages available.
        int totalPages,

        // Indicates whether the current page is the first page.
        boolean first,

        // Indicates whether the current page is the last page.
        boolean last

) {


    // ============================================================
    // CONVERT SPRING PAGE INTO API RESPONSE
    // ============================================================

    /**
     * Converts Spring Data's Page of StoredObject entities
     * into the API's ObjectPageResponse.
     *
     * PROCESS
     *
     * 1. Retrieve the objects belonging to the current page.
     * 2. Convert each StoredObject into an ObjectResponse.
     * 3. Copy the pagination information from the original Page.
     * 4. Construct the final API response.
     *
     * @param objects paginated result returned by ObjectService
     * @return API response containing objects and pagination information
     */
    public static ObjectPageResponse from(Page<StoredObject> objects) {

        /*
         * STEP 1: Retrieve the objects on the current page.
         *
         * This does not retrieve all objects in the database.
         * It only retrieves the objects included in this Page.
         *
         * STEP 2: Convert every database entity into an API response.
         */
        List<ObjectResponse> content = objects
                .getContent()
                .stream()
                .map(ObjectResponse::from)
                .toList();


        /*
         * STEP 3: Construct the paginated API response.
         *
         * The object content comes from the converted list.
         *
         * The remaining values describe the pagination state
         * supplied by Spring Data.
         */
        return new ObjectPageResponse(

                // Converted objects belonging to this page.
                content,

                // Current zero-based page number.
                objects.getNumber(),

                // Requested page size.
                objects.getSize(),

                // Total matching objects across every page.
                objects.getTotalElements(),

                // Total number of available pages.
                objects.getTotalPages(),

                // Whether this is the first page.
                objects.isFirst(),

                // Whether this is the last page.
                objects.isLast()
        );
    }
}