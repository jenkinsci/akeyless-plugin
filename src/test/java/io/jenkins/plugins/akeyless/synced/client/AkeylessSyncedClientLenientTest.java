package io.jenkins.plugins.akeyless.synced.client;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import io.akeyless.client.model.Auth;
import io.jenkins.plugins.akeyless.FakeAkeylessServer;
import io.jenkins.plugins.akeyless.synced.auth.SyncedAuthMethod;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Synced credentials client against a local server returning fields the SDK does not know. */
class AkeylessSyncedClientLenientTest {

    private static final String UNKNOWN =
            "\"item_general_info\":{\"tool_permissions_hash\":\"abc\"}," + "\"field_from_the_future\":1";

    private FakeAkeylessServer server;
    private AkeylessSyncedClient client;

    @BeforeEach
    void start() throws Exception {
        server = new FakeAkeylessServer()
                .json(
                        "/auth",
                        "{\"token\":\"t-123\",\"creds\":{\"field_from_the_future\":1},\"tool_permissions_hash\":\"abc\"}");
        SyncedAuthMethod auth = new SyncedAuthMethod() {
            @Override
            public Auth buildAuth(String accessId) {
                return new Auth();
            }

            @Override
            public boolean isConfigured(String accessId) {
                return true;
            }
        };
        client = new AkeylessSyncedClient(server.url(), "p-abc", auth);
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void getItemTagsParsesTagsFromAResponseWithUnknownFields() {
        server.json(
                "/describe-item",
                "{\"item_name\":\"/a/x\",\"item_type\":\"STATIC_SECRET\","
                        + "\"item_tags\":[\"jenkins:credentials:type=usernamePassword\","
                        + "\"jenkins:credentials:username=bob\"]," + UNKNOWN + "}");

        Map<String, String> tags = client.getItemTags("/a/x");

        assertThat(tags.size(), is(2));
        assertThat(tags.get("jenkins:credentials:type"), is("usernamePassword"));
        assertThat(tags.get("jenkins:credentials:username"), is("bob"));
    }

    @Test
    void getItemTagsIsEmptyWhenTheItemHasNoTags() {
        server.json("/describe-item", "{\"item_name\":\"/a/x\",\"item_type\":\"STATIC_SECRET\"," + UNKNOWN + "}");

        assertThat(client.getItemTags("/a/x").isEmpty(), is(true));
    }

    @Test
    void getSecretValueChoosesTheFetchApiFromTheItemType() throws Exception {
        server.json("/describe-item", "{\"item_name\":\"/a/x\",\"item_type\":\"DYNAMIC_SECRET\"," + UNKNOWN + "}")
                .json("/get-dynamic-secret-value", "{\"username\":\"u\",\"password\":\"p\"}");

        client.getSecretValue("/a/x");

        assertThat(server.callCount("/get-dynamic-secret-value"), is(1L));
        assertThat(server.callCount("/get-secret-value"), is(0L));
    }

    @Test
    void folderWalkFollowsPaginationAndSubfoldersAndStopsWhenHasNextIsFalse() throws Exception {
        Gson gson = new Gson();
        server.route("/list-items", "application/json", body -> {
            Map<String, Object> req = gson.fromJson(body, new TypeToken<Map<String, Object>>() {}.getType());
            String path = String.valueOf(req.get("path"));
            String page = String.valueOf(req.get("pagination-token"));
            if ("/root".equals(path) && !"p2".equals(page)) {
                return "{\"items\":[{\"item_name\":\"/root/a\"," + UNKNOWN + "}],\"folders\":[\"/root/sub\"],"
                        + "\"next_page\":\"p2\",\"has_next\":true}";
            }
            if ("/root".equals(path)) {
                // next_page is still set here, but has_next=false must end the walk
                return "{\"items\":[{\"item_name\":\"/root/b\"}],\"next_page\":\"p3\",\"has_next\":false}";
            }
            return "{\"items\":[{\"item_name\":\"/root/sub/c\"}],\"has_next\":false}";
        });

        List<String> paths = client.listSecretItemPathsRecursive("/root");

        assertThat(paths.toString(), is("[/root/a, /root/b, /root/sub/c]"));
        // /root twice (two pages) + /root/sub once: no extra request after has_next=false
        assertThat(server.callCount("/list-items"), is(3L));
    }
}
