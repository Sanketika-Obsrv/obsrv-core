package org.sunbird.obsrv.iceberg;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.MountableFile;

import java.util.Map;

enum TestWarehouse {
    GARAGE("s3", 3900) {
        @Override
        GenericContainer<?> container() {
            return new GenericContainer<>("dxflrs/garage:v2.6.0")
                    .withCopyFileToContainer(MountableFile.forClasspathResource("garage.toml"), "/etc/garage.toml")
                    .withCommand("/garage", "server", "--single-node", "--default-bucket")
                    .withEnv("GARAGE_RPC_SECRET", "11".repeat(32))
                    .withEnv("GARAGE_DEFAULT_BUCKET", BUCKET)
                    .withEnv("GARAGE_DEFAULT_ACCESS_KEY", ACCESS_KEY)
                    .withEnv("GARAGE_DEFAULT_SECRET_KEY", SECRET_KEY)
                    .withExposedPorts(port, 3903)
                    .waitingFor(Wait.forHttp("/health").forPort(3903));
        }

        @Override
        Map<String, String> properties(String endpoint) {
            return Map.of("s3.endpoint", endpoint, "client.region", "garage", "s3.path-style-access", "true",
                    "s3.checksum-enabled", "true", "s3.access-key-id", ACCESS_KEY, "s3.secret-access-key", SECRET_KEY);
        }
    },
    GCS("gs", 4443) {
        @Override
        GenericContainer<?> container() {
            // The emulator creates one bucket per directory under /data at startup.
            return new GenericContainer<>("fsouza/fake-gcs-server:1.54.0")
                    .withCopyToContainer(Transferable.of("fixture"), "/data/" + BUCKET + "/seed")
                    .withCommand("-scheme", "http")
                    .withExposedPorts(port)
                    .waitingFor(Wait.forHttp("/storage/v1/b/" + BUCKET).forPort(port));
        }

        @Override
        Map<String, String> properties(String endpoint) {
            return Map.of("gcs.service.host", endpoint, "gcs.project-id", "obsrv-e2e", "gcs.no-auth", "true");
        }
    };

    private static final String BUCKET = "obsrv-e2e";
    private static final String ACCESS_KEY = "GK" + "12".repeat(16);
    private static final String SECRET_KEY = "34".repeat(32);
    final String location;
    final int port;

    TestWarehouse(String scheme, int port) {
        this.location = scheme + "://" + BUCKET + "/warehouse";
        this.port = port;
    }

    abstract GenericContainer<?> container();
    abstract Map<String, String> properties(String endpoint);
}
