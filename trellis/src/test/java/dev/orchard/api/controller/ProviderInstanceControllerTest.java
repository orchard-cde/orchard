package dev.orchard.api.controller;

import dev.orchard.api.service.ProviderInstanceService;
import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ProviderInstanceController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import({ProviderInstanceController.class, GlobalExceptionHandler.class})
class ProviderInstanceControllerTest {

    private static final String BASE = "/api/nursery/providers";
    private static final String VALID_BODY = "{\"name\":\"x\",\"type\":\"container\",\"config\":{}}";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ProviderInstanceService service;

    private final UUID cultivatorId = UUID.randomUUID();
    private final UUID id = UUID.randomUUID();

    private ProviderInstance instance(String name) {
        Instant now = Instant.parse("2026-12-01T00:00:00Z");
        return new ProviderInstance(id, name, ProviderType.CONTAINER, Map.of("k", "v"), now, now);
    }

    @Test
    void list_200_json() throws Exception {
        when(service.list()).thenReturn(List.of(instance("a")));

        mockMvc.perform(get(BASE).requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$", hasSize(1)))
            .andExpect(jsonPath("$[0].id").value(id.toString()))
            .andExpect(jsonPath("$[0].name").value("a"))
            .andExpect(jsonPath("$[0].type").value("container"))
            .andExpect(jsonPath("$[0].config.k").value("v"));
    }

    @Test
    void get_200_keepsNullLeafInConfig() throws Exception {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("workspaceRoot", "/tmp/plots");
        config.put("engineUrl", null);
        Instant now = Instant.parse("2026-12-01T00:00:00Z");
        when(service.get(id))
            .thenReturn(new ProviderInstance(id, "a", ProviderType.CONTAINER, config, now, now));

        mockMvc.perform(get(BASE + "/" + id).requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.config", hasKey("engineUrl")))
            .andExpect(jsonPath("$.config.workspaceRoot").value("/tmp/plots"));
    }

    @Test
    void get_404_whenServiceThrowsNoSuchElement() throws Exception {
        when(service.get(id)).thenThrow(new NoSuchElementException("Provider instance not found: " + id));

        mockMvc.perform(get(BASE + "/" + id).requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.message").value("Provider instance not found: " + id));
    }

    @Test
    void create_201_withLocation() throws Exception {
        when(service.create(eq("x"), eq("container"), any())).thenReturn(instance("x"));

        mockMvc.perform(post(BASE)
                .requestAttr("cultivatorId", cultivatorId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(VALID_BODY))
            .andExpect(status().isCreated())
            .andExpect(header().string("Location", BASE + "/" + id))
            .andExpect(jsonPath("$.id").value(id.toString()))
            .andExpect(jsonPath("$.type").value("container"));
    }

    @Test
    void create_400_blankName() throws Exception {
        mockMvc.perform(post(BASE)
                .requestAttr("cultivatorId", cultivatorId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\" \",\"type\":\"container\",\"config\":{}}"))
            .andExpect(status().isBadRequest());

        verifyNoInteractions(service);
    }

    @Test
    void create_400_nullConfig() throws Exception {
        mockMvc.perform(post(BASE)
                .requestAttr("cultivatorId", cultivatorId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"x\",\"type\":\"container\",\"config\":null}"))
            .andExpect(status().isBadRequest());

        verifyNoInteractions(service);
    }

    @Test
    void create_400_whenServiceThrowsIllegalArgument() throws Exception {
        when(service.create(any(), any(), any()))
            .thenThrow(new IllegalArgumentException("Unknown provider type 'nope'"));

        mockMvc.perform(post(BASE)
                .requestAttr("cultivatorId", cultivatorId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(VALID_BODY))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.message").value("Unknown provider type 'nope'"));
    }

    @Test
    void create_409_whenServiceThrowsIllegalState() throws Exception {
        when(service.create(any(), any(), any()))
            .thenThrow(new IllegalStateException("Provider instance named 'x' already exists"));

        mockMvc.perform(post(BASE)
                .requestAttr("cultivatorId", cultivatorId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(VALID_BODY))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.message").value("Provider instance named 'x' already exists"));
    }

    @Test
    void update_200() throws Exception {
        when(service.update(eq(id), eq("x"), eq("container"), any())).thenReturn(instance("x"));

        mockMvc.perform(put(BASE + "/" + id)
                .requestAttr("cultivatorId", cultivatorId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(VALID_BODY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(id.toString()))
            .andExpect(jsonPath("$.type").value("container"));

        verify(service).update(eq(id), eq("x"), eq("container"), any());
    }

    @Test
    void delete_204() throws Exception {
        mockMvc.perform(delete(BASE + "/" + id).requestAttr("cultivatorId", cultivatorId))
            .andExpect(status().isNoContent());

        verify(service).delete(id);
    }

    static Stream<Arguments> routes() {
        UUID anyId = UUID.randomUUID();
        return Stream.of(
            Arguments.of("GET list", get(BASE)),
            Arguments.of("GET one", get(BASE + "/" + anyId)),
            Arguments.of("POST", post(BASE).contentType(MediaType.APPLICATION_JSON).content(VALID_BODY)),
            Arguments.of("PUT", put(BASE + "/" + anyId).contentType(MediaType.APPLICATION_JSON).content(VALID_BODY)),
            Arguments.of("DELETE", delete(BASE + "/" + anyId)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("routes")
    void everyEndpoint_401_withoutCultivatorId(String label, MockHttpServletRequestBuilder request) throws Exception {
        mockMvc.perform(request).andExpect(status().isUnauthorized());

        verifyNoInteractions(service);
    }
}
