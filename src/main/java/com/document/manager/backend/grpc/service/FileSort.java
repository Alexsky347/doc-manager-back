package com.document.manager.backend.grpc.service;

import com.document.manager.backend.grpc.entity.FileEntity;
import io.quarkus.panache.common.Sort;

/**
 * Order of a file list. Every order ends with the id, so that pages can follow each other
 * from a cursor (keyset pagination) without gaps or duplicates.
 */
public enum FileSort {
    NEWEST("createdAt", false),
    OLDEST("createdAt", true),
    NAME("filename", true),
    NAME_DESC("filename", false),
    LARGEST("size", false),
    SMALLEST("size", true);

    private final String field;
    private final boolean ascending;

    FileSort(final String field, final boolean ascending) {
        this.field = field;
        this.ascending = ascending;
    }

    /**
     * Order named by a request ("newest", "name", "largest"...); newest for anything else.
     */
    public static FileSort fromRequest(final String value) {
        if (value == null) {
            return NEWEST;
        }
        for (final FileSort sort : values()) {
            if (sort.name().equalsIgnoreCase(value)) {
                return sort;
            }
        }
        return NEWEST;
    }

    Sort toSort() {
        final Sort.Direction direction = this.ascending ? Sort.Direction.Ascending : Sort.Direction.Descending;
        return Sort.by(this.field, direction).and("id", direction);
    }

    /**
     * JPQL condition for the rows after the cursor, with parameters :cursorValue and :cursorId.
     */
    String afterCursor() {
        final String operator = this.ascending ? ">" : "<";
        return "(" + this.field + " " + operator + " :cursorValue or (" + this.field + " = :cursorValue and id "
                + operator + " :cursorId))";
    }

    Object cursorValue(final FileEntity cursor) {
        return switch (this) {
            case NEWEST, OLDEST -> cursor.getCreatedAt();
            case NAME, NAME_DESC -> cursor.getFilename();
            case LARGEST, SMALLEST -> cursor.getSize();
        };
    }
}
