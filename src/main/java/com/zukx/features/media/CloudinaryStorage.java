package com.zukx.features.media;

import com.cloudinary.Cloudinary;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
class CloudinaryStorage {
  @ConfigProperty(name = "zukx.storage.cloud-name")
  Optional<String> name;

  @ConfigProperty(name = "zukx.storage.cloud-key")
  Optional<String> apiKey;

  @ConfigProperty(name = "zukx.storage.cloud-secret")
  Optional<String> secret;

  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  private Cloudinary client() {
    return new Cloudinary(
        Map.of(
            "cloud_name",
            name.orElseThrow(),
            "api_key",
            apiKey.orElseThrow(),
            "api_secret",
            secret.orElseThrow(),
            "secure",
            true));
  }

  void store(String key, Path path, String mime) throws IOException {
    var result =
        client()
            .uploader()
            .upload(
                path.toFile(),
                Map.of(
                    "public_id",
                    key,
                    "type",
                    "authenticated",
                    "overwrite",
                    false,
                    "format",
                    ImageValidation.format(mime)));
    if (!key.equals(result.get("public_id")) || !"authenticated".equals(result.get("type"))) {
      throw new IOException("Unexpected storage metadata");
    }
  }

  InputStream open(String key, String mime) throws Exception {
    String signed =
        client()
            .privateDownload(
                key,
                ImageValidation.format(mime),
                Map.of(
                    "type",
                    "authenticated",
                    "resource_type",
                    "image",
                    "expires_at",
                    Instant.now().plusSeconds(45).getEpochSecond()));
    var request =
        HttpRequest.newBuilder(URI.create(signed)).timeout(Duration.ofSeconds(15)).GET().build();
    var response = http.send(request, BodyHandlers.ofInputStream());
    if (response.statusCode() != 200) {
      response.body().close();
      throw new IOException("Media unavailable");
    }
    return response.body();
  }

  void remove(String key) throws IOException {
    client().uploader().destroy(key, Map.of("type", "authenticated"));
  }

  @PreDestroy
  void close() {
    http.close();
  }
}
