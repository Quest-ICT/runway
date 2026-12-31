package mx.quest.runway.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** The length limit is ours; everything else must read as the library does, since files are also written by hand. */
class YamlSettingsTest {

    @ParameterizedTest
    @ValueSource(strings = {"---\n", "a:\n", "a: ~\n", "a: null\n", "a: ''\n", "a: yes\n", "a: True\n", "a: 010\n", "a: 1e3\n",
            "a: 1:30\n", "a: 1\na: 2\n", "- a\n-\n- ~\n", "a: &x {b: 1}\nc: *x\n", "%YAML 1.1\n---\na: yes\n",
            "a: |\n  x\n  y\n", "a: 2026-01-01\n", "a: 0.0.0.0\n"})
    void aDocumentReadsAsBefore(String document) throws Exception {
        byte[] bytes = document.getBytes(StandardCharsets.UTF_8);
        assertThat(Yaml.read(new ByteArrayInputStream(bytes), JsonNode.class))
                .isEqualTo(YAMLMapper.builder().build().readValue(bytes, JsonNode.class));
    }
}
