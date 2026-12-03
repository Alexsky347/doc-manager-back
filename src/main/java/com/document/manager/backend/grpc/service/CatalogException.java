package com.document.manager.backend.grpc.service;

import java.io.Serial;

/**
 * A request the catalog refuses (name already used, folder moved into itself...). The
 * message is meant for the user. Thrown inside a transaction, it rolls it back.
 */
public class CatalogException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public CatalogException(final String message) {
        super(message);
    }
}
