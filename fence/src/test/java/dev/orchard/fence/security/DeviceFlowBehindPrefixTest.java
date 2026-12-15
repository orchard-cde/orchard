package dev.orchard.fence.security;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.request.header.forwarded.strategy=framework",
                "server.request.header.forwarded.use-prefix=true"})
@ActiveProfiles("standalone")
class DeviceFlowBehindPrefixTest {

    private static final String PREFIX_HEADER = "X-Forwarded-Prefix";
    private static final String PREFIX = "/auth";

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Test
    void activationFormPostsInsideThePrefix() throws Exception {
        HttpResponse<String> response = send(get("/activate"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("action=\"/auth/oauth2/device_verification\"");
    }

    @Test
    void activationFormEscapesThePrefix() throws Exception {
        HttpResponse<String> response = httpClient.send(
                get("/activate").header(PREFIX_HEADER, "/a\"b").build(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .doesNotContain("action=\"/a\"b")
                .contains("action=\"/a&quot;b/oauth2/device_verification\"");
    }

    @Test
    void activationWithCodeRedirectsInsideThePrefix() throws Exception {
        HttpResponse<String> response = send(get("/activate?user_code=ABCD-EFGH"));

        assertRedirectTo(response, "/auth/oauth2/device_verification", "user_code=ABCD-EFGH");
    }

    @Test
    void approvedAndErrorRedirectsStayInsideThePrefix() throws Exception {
        HttpResponse<String> authorization = send(HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/oauth2/device_authorization"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("client_id=trowel-cli")));
        String userCode = JsonPath.read(authorization.body(), "$.user_code");

        assertRedirectTo(send(verification(userCode)), "/auth/activate/approved", null);
        assertRedirectTo(send(verification("NOPE-NOPE")), "/auth/activate", "error");
    }

    private HttpRequest.Builder get(String pathAndQuery) {
        return HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + pathAndQuery)).GET();
    }

    private HttpRequest.Builder verification(String userCode) {
        return HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/oauth2/device_verification"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("user_code=" + userCode));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return httpClient.send(request.header(PREFIX_HEADER, PREFIX).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertRedirectTo(HttpResponse<String> response, String path, String query) {
        assertThat(response.statusCode()).as("status").isBetween(300, 399);
        URI location = URI.create(response.headers().firstValue("Location").orElseThrow());
        assertThat(location.getRawPath()).as("Location %s (status %d)", location, response.statusCode()).isEqualTo(path);
        assertThat(location.getRawQuery()).as("Location %s (status %d)", location, response.statusCode()).isEqualTo(query);
    }
}
