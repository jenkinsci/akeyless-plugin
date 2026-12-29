package io.jenkins.plugins.akeyless;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import io.akeyless.client.ApiClient;
import io.akeyless.client.ApiException;
import io.akeyless.client.api.V2Api;
import io.akeyless.client.model.DescribeItem;
import io.akeyless.client.model.ListItems;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Regression test for "The field X in the JSON string is not defined in the ItemGeneralInfo properties": the
 * backend adds a field the bundled SDK does not know yet, and the plugin must keep working.
 */
class LenientItemsTest {

    // "tool_permissions_hash" is the field that broke customers; "field_from_the_future" is guaranteed to never be
    // in the SDK, so the strict-call assertion below stays valid after future SDK bumps.
    private static final String DESCRIBE_ITEM_RESPONSE = "{"
            + "\"item_name\":\"/a/static\","
            + "\"item_type\":\"STATIC_SECRET\","
            + "\"item_sub_type\":\"generic\","
            + "\"item_tags\":[\"jenkins:credentials:type=string\"],"
            + "\"item_general_info\":{\"tool_permissions_hash\":\"abc123\",\"field_from_the_future\":true},"
            + "\"field_from_the_future\":42"
            + "}";

    private static final String LIST_ITEMS_RESPONSE = "{"
            + "\"items\":[{\"item_name\":\"/a/one\",\"item_type\":\"STATIC_SECRET\","
            + "\"item_general_info\":{\"field_from_the_future\":1}},"
            + "{\"item_name\":\"/a/two\",\"item_type\":\"DYNAMIC_SECRET\"}],"
            + "\"folders\":[\"/a/sub\"],"
            + "\"next_page\":\"tok\","
            + "\"has_next\":true"
            + "}";

    private HttpServer server;
    private V2Api api;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/describe-item", ex -> respond(ex, DESCRIBE_ITEM_RESPONSE));
        server.createContext("/list-items", ex -> respond(ex, LIST_ITEMS_RESPONSE));
        server.start();

        ApiClient client = new ApiClient();
        client.setBasePath("http://127.0.0.1:" + server.getAddress().getPort());
        api = new V2Api(client);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, String json) throws java.io.IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    @Test
    void strictSdkCallRejectsUnknownFields() {
        // documents the underlying problem, so the lenient path stays justified
        assertThrows(RuntimeException.class, () -> api.describeItem(new DescribeItem().name("/a/static")));
    }

    @Test
    void describeItemIgnoresUnknownFields() throws ApiException {
        LenientItems.ItemSummary item = LenientItems.describeItem(api, new DescribeItem().name("/a/static"));

        assertThat(item.getItemName(), is("/a/static"));
        assertThat(item.getItemType(), is("STATIC_SECRET"));
        assertThat(item.getItemSubType(), is("generic"));
        assertThat(item.getItemTags().size(), is(1));
        assertThat(item.getItemTags().get(0), is("jenkins:credentials:type=string"));
    }

    @Test
    void listItemsIgnoresUnknownFields() throws ApiException {
        LenientItems.ItemsPage page = LenientItems.listItems(api, new ListItems().path("/a"));

        assertThat(page.getItems().size(), is(2));
        assertThat(page.getItems().get(0).getItemName(), is("/a/one"));
        assertThat(page.getItems().get(1).getItemType(), is("DYNAMIC_SECRET"));
        assertThat(page.getItems().get(1).getItemTags().isEmpty(), is(true));
        assertThat(page.getFolders().get(0), is("/a/sub"));
        assertThat(page.getNextPage(), is("tok"));
        assertThat(page.hasNext(), is(true));
    }
}
