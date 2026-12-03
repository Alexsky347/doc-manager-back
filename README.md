# gRPC File Management Backend

A Java 25 / Quarkus backend for secure file management using gRPC and RustFS (S3-compatible). Supports file upload and download, listing, search, filtering, pagination, and statistics. File contents never go through the backend: the browser uploads and downloads them directly with presigned URLs, and the bucket stays private. File metadata (names, owners, trash) is in PostgreSQL; objects uploaded before it existed are imported at start-up. Designed for integration with modern web or mobile frontends.

## Features
- User-based file storage (RustFS, any S3-compatible storage works)
- gRPC API for file operations:
  - Upload and download through presigned URLs (up to 5 GiB), delete, rename
  - List files with search, filter, pagination, and cursor
  - Folders: create, rename, move (files and folders), breadcrumb; search and type filters look into every folder
  - Trash: deleted files can be restored for 30 days (`TRASH_RETENTION`), then are deleted for good
  - Public share links: open a file without an account at `/s/<token>`, optional expiry and password, revocable
  - Admin role: storage used by each user
  - File statistics (counts by type, search-aware)
- One Compose file for the local environment (PostgreSQL, Keycloak, RustFS, Envoy)
- JVM or native (GraalVM/Mandrel) container images, built from sources
- Error handling and security roles

## Prerequisites
- Podman (or Docker) with Compose
- Java 25 to run `./gradlew` on the host (optional: the images build inside containers)
- [grpcurl](https://github.com/fullstorydev/grpcurl) or compatible gRPC client for testing

## Setup & Running

### 1. Configuration
```sh
./dev.sh init   # creates .env with random secrets (git-ignored)
```
Every setting is read from `.env`, see `.env.example`. The realm import creates a `demo` user (role `user`) and a `demo-admin` user (roles `user` and `admin`), both with the password `DEMO_USER_PASSWORD`.

The realm is imported only when Keycloak starts on an empty database: after changing `realm-export.json`, run `./dev.sh down -v` (deletes all local data) or apply the change in the admin console.

The frontend signs in with the Authorization Code flow + PKCE (public client `doc-manager-front`, no password grant): the browser must reach Keycloak at `KEYCLOAK_PUBLIC_URL`. Brute-force protection is on.

### 2a. Infrastructure in containers, backend on the host (development)
```sh
./dev.sh up            # PostgreSQL, Keycloak, RustFS, Envoy
./gradlew quarkusDev   # reads .env too
```

### 2b. Whole stack in containers
Needs `../doc-manager-front` next to this repository.
```sh
./dev.sh full                                   # JVM image
BACKEND_DOCKERFILE=Dockerfile.native ./dev.sh full   # native image (long build, ~6.5 GB RAM; starts in 0.1 s, ~25 MB)
```
Then open http://localhost:3000.

| Service | URL |
|---|---|
| Frontend (full stack) | http://localhost:3000 |
| Backend (HTTP + gRPC) | http://localhost:8080 |
| Envoy (gRPC-web) | http://localhost:8081 |
| Keycloak | http://localhost:8090 (admin / `KEYCLOAK_ADMIN_PASSWORD`) |
| RustFS API / console | http://localhost:9010 / http://localhost:9011 |
| PostgreSQL | localhost:5432 |

`./dev.sh status`, `./dev.sh logs [service]`, `./dev.sh down` (`down -v` also deletes the data).

### 3. Test the API
Use [grpcurl](https://github.com/fullstorydev/grpcurl) or your frontend:
```sh
grpcurl -plaintext -H "authorization: Bearer $TOKEN" -d '{"filename":"test.txt","size":5,"content_type":"text/plain"}' localhost:8080 com.document.manager.backend.grpc.file_info.FileService/CreateUploadUrl
# then: curl -X PUT -H "Content-Type: text/plain" --data-binary @test.txt "<upload_url>"
```

## gRPC API Overview

See `src/main/proto/fileinfo.proto` for full details. Main endpoints:

- `CreateUploadUrl(CreateUploadUrlRequest)`: presigned PUT URL for a new file (name, size and type are signed); the browser then PUTs the file to it
- `GetDownloadUrl(GetDownloadUrlRequest)`: presigned GET URL, inline or as an attachment
- `DeleteFile(FileDeleteRequest)`: Delete by UUID
- `RenameFile(FileRenameRequest)`: Rename by UUID
- `ListUserFiles(ListUserFilesRequest)`: List files with search, filter, pagination, and has_more
- `GetFileCounts(GetFileCountsRequest)`: Get file counts by type, with optional search

### Example: ListUserFilesRequest
```protobuf
message ListUserFilesRequest {
  string search = 2;   // Filename search
  string filter = 3;   // "all", "images", "documents"
  string last_uuid = 4; // Cursor for pagination
  int32 limit = 5;     // Page size (default: 20)
}
```

### Example: GetFileCountsRequest
```protobuf
message GetFileCountsRequest {
  string search = 1; // Optional search filter
}
```

## Development & Testing
- Proto files: `src/main/proto/`
- Java code: `src/main/java/com/document/manager/backend/`
- To regenerate gRPC stubs after proto changes:
  ```sh
  ./gradlew clean build
  ```
- Run tests:
  ```sh
  ./gradlew test
  ```
  `FileCatalogTest` starts a throwaway PostgreSQL with Testcontainers (Docker or Podman needed). Database schema: Flyway migrations in `src/main/resources/db/migration`, applied at start-up.
- Container files: `src/main/docker/` (Dockerfiles, Keycloak realm, Envoy, PostgreSQL init)

## License
MIT
