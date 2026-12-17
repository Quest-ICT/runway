package mx.quest.runway.api;

import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Locale;
import org.springdoc.webmvc.api.OpenApiWebMvcResource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves the OpenAPI description as YAML at {@code /__api/v1/app/openapi.yaml}, beside the JSON at
 * {@code …/openapi.json}. springdoc's own YAML path is the JSON path plus {@code .yaml}
 * ({@code openapi.json.yaml}), which nobody would guess; this alias asks springdoc for the same document.
 */
@Hidden
@RestController
public class ApiDescriptionYamlController {

    private final ObjectProvider<OpenApiWebMvcResource> springdoc;

    /** A provider, because springdoc registers its resource only in a servlet web application. */
    public ApiDescriptionYamlController(ObjectProvider<OpenApiWebMvcResource> springdoc) {
        this.springdoc = springdoc;
    }

    @GetMapping(value = ApiPaths.APP + "/openapi.yaml", produces = "application/yaml")
    public ResponseEntity<byte[]> yaml(HttpServletRequest request, Locale locale) throws Exception {
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .contentType(MediaType.parseMediaType("application/yaml;charset=UTF-8"))
                .body(springdoc.getObject().openapiYaml(request, ApiDescriptionConfig.JSON_PATH, locale));
    }
}
