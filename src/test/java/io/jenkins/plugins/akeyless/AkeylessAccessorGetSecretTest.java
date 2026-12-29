package io.jenkins.plugins.akeyless;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import hudson.util.Secret;
import io.akeyless.client.ApiClient;
import io.akeyless.client.api.V2Api;
import io.akeyless.client.model.Auth;
import io.jenkins.plugins.akeyless.credentials.CredentialsPayload;
import io.jenkins.plugins.akeyless.model.AkeylessPKIIssuer;
import io.jenkins.plugins.akeyless.model.AkeylessSSHIssuer;
import io.jenkins.plugins.akeyless.model.AkeylessSecret;
import java.util.Collections;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link AkeylessAccessor#getSecret} against a local server whose responses contain fields the SDK does not know
 * (the {@code tool_permissions_hash} situation). Also pins which fetch API is chosen per {@code item_type}.
 */
class AkeylessAccessorGetSecretTest {

    private static final String UNKNOWN = "\"tool_permissions_hash\":\"abc\",\"field_from_the_future\":1";

    private FakeAkeylessServer server;
    private AkeylessAccessor accessor;

    @BeforeEach
    void start() throws Exception {
        server = new FakeAkeylessServer();
        ApiClient client = new ApiClient();
        client.setBasePath(server.url());
        accessor = new AkeylessAccessor(new V2Api(client), null);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private static String describe(String itemType) {
        return "{\"item_name\":\"/a/x\",\"item_type\":\"" + itemType + "\",\"item_general_info\":{" + UNKNOWN + "},"
                + UNKNOWN + "}";
    }

    private static AkeylessSecret secret() {
        return new AkeylessSecret("/a/x", Collections.emptyList());
    }

    @Test
    void staticSecretUsesGetSecretValue() {
        server.json("/describe-item", describe("STATIC_SECRET")).json("/get-secret-value", "{\"/a/x\":\"hello\"}");

        Map<String, Object> values = accessor.getSecret("tkn", secret());

        assertThat(values.get("/a/x"), is("hello"));
        assertThat(server.calls().toString(), is("[/describe-item, /get-secret-value]"));
    }

    @Test
    void dynamicSecretUsesGetDynamicSecretValue() {
        server.json("/describe-item", describe("DYNAMIC_SECRET"))
                .json("/get-dynamic-secret-value", "{\"username\":\"u\",\"password\":\"p\"}");

        Map<String, Object> values = accessor.getSecret("tkn", secret());

        assertThat(values.get("username"), is("u"));
        assertThat(server.calls().toString(), is("[/describe-item, /get-dynamic-secret-value]"));
    }

    @Test
    void certificateKeepsTheSameKeysAndIgnoresUnknownFields() {
        server.json("/describe-item", describe("CERTIFICATE"))
                .json(
                        "/get-certificate-value",
                        "{\"certificate_pem\":\"CERT\",\"private_key_pem\":\"KEY\",\"encoded_certificate\":\"ENC\","
                                + UNKNOWN + "}");

        Map<String, Object> values = accessor.getSecret("tkn", secret());

        assertThat(values.get("certificatePem"), is("CERT"));
        assertThat(values.get("privateKeyPem"), is("KEY"));
        assertThat(values.get("encodedCertificate"), is("ENC"));
        assertThat(server.calls().toString(), is("[/describe-item, /get-certificate-value]"));
    }

    @Test
    void sshCertIssuerReturnsDataAndIgnoresUnknownFields() {
        server.json("/describe-item", describe("SSH_CERT_ISSUER"))
                .json("/get-ssh-certificate", "{\"data\":\"SSH-CERT\",\"path\":\"/a/x\"," + UNKNOWN + "}");
        AkeylessSSHIssuer issuer = new AkeylessSSHIssuer("/a/x", "n", "user", "ssh-rsa AAA", 3600, null);

        Map<String, Object> values = accessor.getSecret("tkn", issuer);

        assertThat(values.get("data"), is("SSH-CERT"));
        assertThat(server.calls().toString(), is("[/describe-item, /get-ssh-certificate]"));
    }

    @Test
    void pkiCertIssuerReturnsDataAndIgnoresUnknownFields() {
        server.json("/describe-item", describe("PKI_CERT_ISSUER"))
                .json("/get-pki-certificate", "{\"data\":\"PKI-CERT\",\"cert_item_id\":7," + UNKNOWN + "}");
        AkeylessPKIIssuer issuer = new AkeylessPKIIssuer("/a/x", "n", "user", "PUBLIC KEY", "csr", 3600, null);

        Map<String, Object> values = accessor.getSecret("tkn", issuer);

        assertThat(values.get("data"), is("PKI-CERT"));
        assertThat(server.calls().toString(), is("[/describe-item, /get-pki-certificate]"));
    }

    @Test
    void unsupportedItemTypeIsReported() {
        server.json("/describe-item", describe("CLASSIC_KEY"));

        AkeylessPluginException e =
                assertThrows(AkeylessPluginException.class, () -> accessor.getSecret("t", secret()));

        assertThat(e.getMessage(), is("Wrong or not supported item type: CLASSIC_KEY"));
    }

    @Test
    void missingItemTypeIsReported() {
        server.json("/describe-item", "{\"item_name\":\"/a/x\"," + UNKNOWN + "}");

        AkeylessPluginException e =
                assertThrows(AkeylessPluginException.class, () -> accessor.getSecret("t", secret()));

        assertThat(e.getMessage(), is("Could not determine the item type of /a/x in Akeyless."));
        assertThat(server.callCount("/get-secret-value"), is(0L));
    }

    @Test
    void nonJsonAnswerGetsTheDescribeItemError() {
        server.route("/describe-item", "application/json", body -> "<html>Please log in</html>");

        AkeylessPluginException e =
                assertThrows(AkeylessPluginException.class, () -> accessor.getSecret("t", secret()));

        assertThat(e.getMessage().startsWith("Failed to describe item: "), is(true));
        assertThat(e.getMessage().contains("Unexpected response from Akeyless"), is(true));
        assertThat(e.getMessage().contains("JsonSyntaxException"), is(false));
    }

    private static CredentialsPayload payloadWithAuth() {
        CredentialsPayload payload = new CredentialsPayload();
        payload.setAuth(new Auth());
        return payload;
    }

    @Test
    void authenticateIgnoresUnknownFieldsInTheAuthResponse() {
        server.json("/auth", "{\"token\":\"t-1\",\"creds\":{\"field_from_the_future\":1}," + UNKNOWN + "}");

        String token = AkeylessAccessor.authenticate(accessor.getApi(), payloadWithAuth());

        assertThat(token, is("t-1"));
    }

    @Test
    void authenticateReusesAnExistingTokenWithoutCallingAuth() {
        CredentialsPayload payload = payloadWithAuth();
        payload.setToken(Secret.fromString("existing-token"));

        String token = AkeylessAccessor.authenticate(accessor.getApi(), payload);

        assertThat(token, is("existing-token"));
        assertThat(server.callCount("/auth"), is(0L));
    }

    @Test
    void authenticateReportsAResponseWithoutAToken() {
        server.json("/auth", "{\"field_from_the_future\":1}");

        AkeylessPluginException e = assertThrows(
                AkeylessPluginException.class,
                () -> AkeylessAccessor.authenticate(accessor.getApi(), payloadWithAuth()));

        assertThat(e.getMessage().startsWith("Authentication failed: "), is(true));
        assertThat(e.getMessage().contains("did not contain a token"), is(true));
    }

    @Test
    void authenticateShowsTheNetworkReasonWhenTheGatewayIsUnreachable() {
        server.close(); // nothing listens on the port anymore

        AkeylessPluginException e = assertThrows(
                AkeylessPluginException.class,
                () -> AkeylessAccessor.authenticate(accessor.getApi(), payloadWithAuth()));

        assertThat(e.getMessage().startsWith("Authentication failed: java.net."), is(true));
        assertThat(e.getMessage().contains("Gateway URL"), is(true));
        assertThat(e.getMessage().contains("null"), is(false));
    }
}
