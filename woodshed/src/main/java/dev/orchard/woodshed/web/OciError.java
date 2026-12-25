package dev.orchard.woodshed.web;

import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Writes the OCI distribution error body. */
final class OciError {

    enum Code { BLOB_UNKNOWN, MANIFEST_UNKNOWN, NAME_UNKNOWN, UNSUPPORTED }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private OciError() {
    }

    static void write(HttpServletResponse response, int status, Code code, String message) throws IOException {
        byte[] body = JSON.writeValueAsBytes(
                Map.of("errors", List.of(new Entry(code.name(), message))));
        response.setStatus(status);
        response.setContentType("application/json");
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }

    private record Entry(String code, String message) {
    }
}
