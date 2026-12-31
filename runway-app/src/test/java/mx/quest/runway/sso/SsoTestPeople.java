package mx.quest.runway.sso;

import java.util.Map;

import tools.jackson.databind.ObjectMapper;

/** Makes proven people for tests of other packages; the kernel makes them only from a checked token. */
public final class SsoTestPeople {

    private SsoTestPeople() {
    }

    public static ProvenIdentity person(String issuer, String subject) {
        return new ProvenIdentity(issuer, subject, new ObjectMapper().valueToTree(Map.of("sub", subject)));
    }
}
