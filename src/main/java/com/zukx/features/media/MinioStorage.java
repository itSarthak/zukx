package com.zukx.features.media;

import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

@ApplicationScoped
class MinioStorage {
  @ConfigProperty(name = "zukx.storage.endpoint")
  Optional<URI> endpoint;

  @ConfigProperty(name = "zukx.storage.access-key")
  Optional<String> accessKey;

  @ConfigProperty(name = "zukx.storage.secret-key")
  Optional<String> secretKey;

  @ConfigProperty(name = "zukx.storage.bucket")
  Optional<String> bucket;

  private S3Client client;

  private synchronized S3Client client() {
    if (client == null) {
      client =
          S3Client.builder()
              .endpointOverride(endpoint.orElseThrow())
              .region(Region.US_EAST_1)
              .forcePathStyle(true)
              .credentialsProvider(
                  StaticCredentialsProvider.create(
                      AwsBasicCredentials.create(accessKey.orElseThrow(), secretKey.orElseThrow())))
              .httpClientBuilder(
                  UrlConnectionHttpClient.builder()
                      .connectionTimeout(Duration.ofSeconds(5))
                      .socketTimeout(Duration.ofSeconds(15)))
              .build();
    }
    return client;
  }

  void store(String key, Path path, String mime) {
    client()
        .putObject(
            request -> request.bucket(bucket.orElseThrow()).key(key).contentType(mime),
            RequestBody.fromFile(path));
  }

  InputStream open(String key) {
    return client().getObject(request -> request.bucket(bucket.orElseThrow()).key(key));
  }

  void remove(String key) {
    client().deleteObject(request -> request.bucket(bucket.orElseThrow()).key(key));
  }

  @PreDestroy
  synchronized void close() {
    if (client != null) {
      client.close();
    }
  }
}
