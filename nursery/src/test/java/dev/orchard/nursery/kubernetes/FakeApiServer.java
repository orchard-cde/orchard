package dev.orchard.nursery.kubernetes;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.orchard.vine.FakeExecServer;
import io.kubernetes.client.openapi.JSON;
import io.kubernetes.client.openapi.models.V1PodStatus;
import mockwebserver3.MockResponse;
import mockwebserver3.RecordedRequest;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Enough of an API server for the provider: create, read, list, replace and delete of objects, kept by
 * name whatever their namespace, finalizers that keep a deleted object, events selected by their
 * involved object, and exec into a pod, answered by {@link #shell}.
 */
final class FakeApiServer implements AutoCloseable {

    /** One exec: the pod, the command line {@code PodCommandRunner} was given, and its standard input. */
    record Exec(String namespace, String pod, String command, String stdin, long timeoutSeconds) {
    }

    /** How that command ends. */
    record Result(int exitCode, String stdout) {
    }

    /** How {@code PodCommandRunner} wraps a command that is fed standard input. */
    private static final Pattern FED = Pattern.compile(
        "head -c (\\d+) \\| \\{ /bin/sh -c '(.*)'; status=\\$\\?; cat >/dev/null; exit \\$status; }",
        Pattern.DOTALL);

    /** What the pods' processes do; every exec succeeds silently by default. */
    volatile Function<Exec, Result> shell = exec -> new Result(0, "");

    private final FakeExecServer server = new FakeExecServer();
    /** Keyed by {@code <resource>/<name>}. */
    private final Map<String, JsonObject> objects = new LinkedHashMap<>();
    /** The body of the latest create of each resource, as it arrived. */
    private final Map<String, JsonObject> created = new LinkedHashMap<>();

    /** {@code first} may answer a request itself; null leaves it to this server. */
    void start(Function<RecordedRequest, MockResponse> first) throws IOException {
        // A command that is fed runs once all of its input has arrived.
        server.onOpen = exec -> {
            if (!fed(exec).matches()) {
                run(exec);
            }
        };
        server.onStdin = exec -> {
            Matcher fed = fed(exec);
            if (fed.matches() && exec.received.size() == Integer.parseInt(fed.group(1))) {
                run(exec);
            }
        };
        server.start(request -> {
            MockResponse answer = first.apply(request);
            return answer != null ? answer : handle(request);
        });
    }

    Path kubeconfig(Path directory) throws IOException {
        return server.kubeconfig(directory);
    }

    @Override
    public void close() {
        server.close();
    }

    static MockResponse status(int code, String message) {
        return json(code, "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"code\":" + code
            + ",\"message\":\"" + message + "\"}");
    }

    private static MockResponse json(int code, String body) {
        return new MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build();
    }

    /** Paths are {@code /api/v1/namespaces/<namespace>/<resource>[/<name>]}. */
    private synchronized MockResponse handle(RecordedRequest request) {
        String[] path = request.getUrl().encodedPath().split("/");
        String resource = path[5];
        if (path.length > 7 && path[7].equals("exec")) {
            return exists("pods/" + path[6]) ? server.exec(request) : status(404, "no pod " + path[6]);
        }
        String key = resource + "/" + (path.length > 6 ? path[6] : "");
        switch (request.getMethod()) {
            case "POST" -> {
                JsonObject object = JsonParser.parseString(request.getBody().utf8()).getAsJsonObject();
                created.put(resource, object.deepCopy());
                JsonObject metadata = object.getAsJsonObject("metadata");
                metadata.addProperty("uid", UUID.randomUUID().toString());
                if (objects.putIfAbsent(resource + "/" + metadata.get("name").getAsString(), object) != null) {
                    return status(409, "already exists");
                }
                return json(201, object.toString());
            }
            case "GET" -> {
                if (path.length > 6) {
                    JsonObject object = objects.get(key);
                    return object == null ? status(404, "not found") : json(200, object.toString());
                }
                return json(200, list(resource, request.getUrl().queryParameter("fieldSelector")).toString());
            }
            case "DELETE" -> {
                JsonObject object = objects.get(key);
                if (object == null) {
                    return status(404, "not found");
                }
                if (object.getAsJsonObject("metadata").has("finalizers")) {
                    object.getAsJsonObject("metadata").addProperty("deletionTimestamp", "2026-12-23T10:00:00Z");
                } else {
                    objects.remove(key);
                }
                return json(200, object.toString());
            }
            case "PUT" -> {
                if (!objects.containsKey(key)) {
                    return status(404, "not found");
                }
                JsonObject object = JsonParser.parseString(request.getBody().utf8()).getAsJsonObject();
                objects.put(key, object);
                return json(200, object.toString());
            }
            default -> {
                return status(405, "not supported");
            }
        }
    }

    private synchronized boolean exists(String key) {
        return objects.containsKey(key);
    }

    /** The command is the last argument of the runner's watchdog. */
    private static Matcher fed(FakeExecServer.Exec exec) {
        return FED.matcher(exec.argv.getLast());
    }

    private void run(FakeExecServer.Exec exec) {
        String[] path = exec.path.split("/");
        Matcher fed = fed(exec);
        String command = fed.matches() ? fed.group(2).replace("'\\''", "'") : exec.argv.getLast();
        Result result = shell.apply(
            new Exec(path[4], path[6], command, exec.received.toString(StandardCharsets.UTF_8),
                Long.parseLong(exec.argv.get(exec.argv.size() - 2))));
        exec.out(result.stdout());
        exec.exit(result.exitCode());
    }

    private JsonObject list(String resource, String fieldSelector) {
        List<String[]> terms = new ArrayList<>();
        if (fieldSelector != null) {
            for (String term : URLDecoder.decode(fieldSelector, StandardCharsets.UTF_8).split(",")) {
                terms.add(term.split("[.=]", 3));
            }
        }
        JsonArray items = new JsonArray();
        objects.forEach((key, object) -> {
            if (key.startsWith(resource + "/") && terms.stream().allMatch(
                    term -> object.getAsJsonObject(term[0]).get(term[1]).getAsString().equals(term[2]))) {
                items.add(object);
            }
        });
        JsonObject list = new JsonObject();
        list.add("items", items);
        return list;
    }

    synchronized <T> T read(String resource, String name, Class<T> type) {
        JsonObject object = objects.get(resource + "/" + name);
        return object == null ? null : JSON.getGson().fromJson(object, type);
    }

    synchronized JsonObject created(String resource) {
        return created.get(resource);
    }

    synchronized void put(String resource, String name, Object object) {
        objects.put(resource + "/" + name, JSON.getGson().toJsonTree(object).getAsJsonObject());
    }

    synchronized void remove(String resource, String name) {
        objects.remove(resource + "/" + name);
    }

    /** Gives the object a finalizer, so that deleting it only marks it. */
    synchronized void hold(String resource, String name) {
        JsonArray finalizers = new JsonArray();
        finalizers.add("test/hold");
        objects.get(resource + "/" + name).getAsJsonObject("metadata").add("finalizers", finalizers);
    }

    /** What the kubelet does: a pod that has no status yet gets one. */
    synchronized void giveNewPodsStatus(V1PodStatus status) {
        objects.forEach((key, pod) -> {
            if (key.startsWith("pods/") && !pod.has("status")) {
                pod.add("status", JSON.getGson().toJsonTree(status));
            }
        });
    }

    synchronized void event(String kind, String name, String reason, String message) {
        objects.put("events/event-" + objects.size(), JsonParser.parseString("""
            {"metadata":{"name":"e","creationTimestamp":"2026-12-23T10:00:00Z"},
             "involvedObject":{"kind":"%s","name":"%s"},"reason":"%s","message":"%s",
             "lastTimestamp":"2026-12-23T10:00:00Z","eventTime":"2026-12-23T10:00:00.000001Z"}"""
            .formatted(kind, name, reason, message)).getAsJsonObject());
    }
}
