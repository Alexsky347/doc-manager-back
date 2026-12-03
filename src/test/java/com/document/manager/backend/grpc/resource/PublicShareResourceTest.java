package com.document.manager.backend.grpc.resource;

import com.document.manager.backend.grpc.entity.FileEntity;
import com.document.manager.backend.grpc.entity.FolderEntity;
import com.document.manager.backend.grpc.entity.ShareLinkEntity;
import com.document.manager.backend.grpc.service.FileCatalog;
import com.document.manager.backend.grpc.service.ShareCatalog;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * Share links opened without an account, over HTTP. Presigned URLs are computed locally:
 * no storage is needed. Paths are relative to the HTTP root path (/api).
 */
@QuarkusTest
class PublicShareResourceTest {

    @Inject
    FileCatalog files;

    @Inject
    ShareCatalog shares;

    @BeforeEach
    void cleanDatabase() {
        QuarkusTransaction.requiringNew().run(() -> {
            ShareLinkEntity.deleteAll();
            FileEntity.deleteAll();
            FolderEntity.deleteAll();
        });
    }

    private String shareNewFile(final String filename, final String password) {
        final FileEntity file = this.files.createPending("alice", null, filename, 10, "application/pdf");
        this.files.activate(file.getId());
        return this.shares.create("alice", file.getId(), null, password).getToken();
    }

    @Test
    void unknownLinksAreNotFound() {
        given().when().get("/public/shares/unknown-token").then().statusCode(404);
        given().contentType(ContentType.JSON).body("{}")
                .when().post("/public/shares/unknown-token/access").then().statusCode(404);
    }

    @Test
    void aLinkShowsItsFileWithoutAnAccount() {
        final String token = this.shareNewFile("report.pdf", null);

        given().when().get("/public/shares/" + token).then()
                .statusCode(200)
                .body("filename", equalTo("report.pdf"))
                .body("size", equalTo(10))
                .body("previewable", equalTo(true))
                .body("passwordRequired", equalTo(false))
                .body("expiresAt", nullValue());

        given().contentType(ContentType.JSON).body("{\"inline\":false}")
                .when().post("/public/shares/" + token + "/access").then()
                .statusCode(200)
                .body("url", containsString("/file-uploads/alice/"))
                .body("url", containsString("attachment"));
    }

    @Test
    void aPasswordProtectedLinkNeedsThePassword() {
        final String token = this.shareNewFile("secret.pdf", "s3cret-pass");

        given().when().get("/public/shares/" + token).then()
                .statusCode(200)
                .body("passwordRequired", equalTo(true))
                .body("filename", nullValue())
                .body("size", nullValue())
                .body(not(containsString("secret.pdf")));
        given().contentType(ContentType.JSON).body("{\"password\":\"wrong\"}")
                .when().post("/public/shares/" + token + "/unlock").then()
                .statusCode(403)
                .body(not(containsString("secret.pdf")));
        given().contentType(ContentType.JSON).body("{\"password\":\"s3cret-pass\"}")
                .when().post("/public/shares/" + token + "/unlock").then()
                .statusCode(200)
                .body("filename", equalTo("secret.pdf"))
                .body("size", equalTo(10))
                .body("previewable", equalTo(true));
        given().contentType(ContentType.JSON).body("{\"password\":\"wrong\"}")
                .when().post("/public/shares/" + token + "/access").then()
                .statusCode(403)
                .body(not(containsString("s3cret-pass")));
        given().contentType(ContentType.JSON).body("{\"password\":\"s3cret-pass\",\"inline\":true}")
                .when().post("/public/shares/" + token + "/access").then()
                .statusCode(200)
                .body("url", containsString("inline"));
    }
}
