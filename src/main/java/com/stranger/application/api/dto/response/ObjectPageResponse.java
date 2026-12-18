package com.stranger.application.api.dto.response;

import com.stranger.application.domain.StoredObject;
import org.springframework.data.domain.Page;

import java.util.List;

public record ObjectPageResponse(
        List<ObjectResponse> content,
        int page,
        int size,
        long totalElements,
        int totalPages,
        boolean first,
        boolean last
) {

    public static ObjectPageResponse from(Page<StoredObject> objects) {

        List<ObjectResponse> content = objects
                .getContent()
                .stream()
                .map(ObjectResponse::from)
                .toList();

        return new ObjectPageResponse(
                content,
                objects.getNumber(),
                objects.getSize(),
                objects.getTotalElements(),
                objects.getTotalPages(),
                objects.isFirst(),
                objects.isLast()
        );
    }
}