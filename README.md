# ZUKX backend

Use JDK 21, Docker Compose, and the Maven wrapper. Enable the tracked hook
with `git config core.hooksPath .githooks` and run
`./mvnw -B checkstyle:check spotless:check` for the same lint and format checks
as the hook. To format Java, use `./mvnw -B spotless:apply`.

See `.env.example` for the runtime settings. Add a random service signing
key to the ignored `.env` and use that same key in the frontend. Keep the
exact Google redirect URI registered for your frontend origin.

Start local infrastructure, initialize the private bucket, and run Quarkus:

```sh
docker compose up --build -d --wait postgres minio
docker compose run --rm minio-init
./mvnw quarkus:dev
```

Run the integration checks with isolated Compose services:

```sh
docker compose -p zukx-test --profile test up --build -d --wait postgres-test minio-test
docker compose -p zukx-test --profile test run --rm minio-test-init
./mvnw -B verify -Pintegration
docker compose -p zukx-test --profile test down
```

Run teardown separately if a preceding command fails. Use the linked root
technical README in the planning workspace for runtime settings and provider
provisioning. Keep deployment values in the environment, outside the image
build context. Build the service image with `docker build -t zukx-backend .`.

Compose builds the local MinIO image and bucket initializer from pinned MinIO
and `mc` source releases. The first build downloads and compiles the Go modules.
Development uses named volumes. The integration services use temporary storage
and start with empty data after teardown.
Development PostgreSQL listens on `127.0.0.1:25432`. Set
`ZUKX_DEV_POSTGRES_PORT` in both terminals if you need a different port.

Commit verified increments locally. Add the owner-supplied remote URL when
available and push only when requested. If hosted on GitHub, use standard
Linux CI runners within the owner's included allowance and set paid overage to
zero. Run the same checks locally when hosted capacity is unavailable.

See [local validation](docs/local-validation.md) and
`scripts/benchmark-author-publishing.sql` for PostgreSQL wall/tag query plans
and concurrent draft contention measurements against the Compose test database.
