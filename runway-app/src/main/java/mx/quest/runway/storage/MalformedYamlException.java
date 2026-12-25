package mx.quest.runway.storage;

import java.io.IOException;

/**
 * A stored file that could be read but does not hold what it should: malformed YAML, or a value its type does not
 * know. Told apart from any other {@link IOException} because saving over such a file repairs it (after
 * {@link YamlStore#setAside}), while saving over one that could not be read at all would lose content nobody saw.
 */
public class MalformedYamlException extends IOException {

    public MalformedYamlException(String message) {
        super(message);
    }
}
