FROM golang:1.25-alpine AS build
ENV CGO_ENABLED=0
RUN go install github.com/minio/mc@RELEASE.2025-08-13T08-35-41Z
RUN go install github.com/minio/minio@RELEASE.2025-10-15T17-29-55Z

FROM alpine:3.22
COPY --from=build /go/bin/minio /go/bin/mc /usr/local/bin/
ENTRYPOINT ["minio"]
