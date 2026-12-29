package io.jenkins.plugins.akeyless;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import io.akeyless.client.ApiException;
import io.akeyless.client.ApiResponse;
import io.akeyless.client.api.V2Api;
import io.akeyless.client.model.Auth;
import io.akeyless.client.model.DescribeItem;
import io.akeyless.client.model.GetCertificateValue;
import io.akeyless.client.model.GetCertificateValueOutput;
import io.akeyless.client.model.GetPKICertificate;
import io.akeyless.client.model.GetSSHCertificate;
import io.akeyless.client.model.ListItems;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import okhttp3.Call;

/**
 * Item and certificate calls that tolerate unknown response fields.
 *
 * <p>The generated {@code akeyless-java} models validate responses strictly: any field the SDK does not know
 * (for example a new field in {@code item_general_info}) makes deserialization fail with
 * {@code IllegalArgumentException: The field ... is not defined in the ItemGeneralInfo properties}. Every new
 * backend field would therefore break the plugin until the SDK is bumped and the plugin released.
 *
 * <p>The plugin only needs a handful of attributes, so these calls read the response as a generic JSON map and
 * extract just those.
 */
public final class LenientItems {

    private static final Type MAP_TYPE = new TypeToken<Map<String, Object>>() {}.getType();

    // Plain Gson (not the SDK's strictly validating one): ignores unknown properties.
    private static final Gson PLAIN_GSON = new Gson();

    private LenientItems() {}

    /** The subset of an Akeyless item that the plugin uses. */
    public static final class ItemSummary {
        private final String itemName;
        private final String itemType;
        private final String itemSubType;
        private final List<String> itemTags;

        ItemSummary(String itemName, String itemType, String itemSubType, List<String> itemTags) {
            this.itemName = itemName;
            this.itemType = itemType;
            this.itemSubType = itemSubType;
            this.itemTags = itemTags;
        }

        public String getItemName() {
            return itemName;
        }

        public String getItemType() {
            return itemType;
        }

        public String getItemSubType() {
            return itemSubType;
        }

        public List<String> getItemTags() {
            return itemTags;
        }
    }

    /** One page of a {@code list-items} response. */
    public static final class ItemsPage {
        private final List<ItemSummary> items;
        private final List<String> folders;
        private final String nextPage;
        private final boolean hasNext;

        ItemsPage(List<ItemSummary> items, List<String> folders, String nextPage, boolean hasNext) {
            this.items = items;
            this.folders = folders;
            this.nextPage = nextPage;
            this.hasNext = hasNext;
        }

        public List<ItemSummary> getItems() {
            return items;
        }

        public List<String> getFolders() {
            return folders;
        }

        public String getNextPage() {
            return nextPage;
        }

        public boolean hasNext() {
            return hasNext;
        }
    }

    /** @return the item summary, or {@code null} when the response has no body. */
    public static ItemSummary describeItem(V2Api api, DescribeItem body) throws ApiException {
        Map<String, Object> raw = execute(api, api.describeItemCall(body, null));
        return raw == null ? null : toSummary(raw);
    }

    public static ItemsPage listItems(V2Api api, ListItems body) throws ApiException {
        Map<String, Object> raw = execute(api, api.listItemsCall(body, null));
        if (raw == null) {
            return new ItemsPage(Collections.emptyList(), Collections.emptyList(), null, false);
        }
        List<ItemSummary> items = new ArrayList<>();
        if (raw.get("items") instanceof List) {
            for (Object o : (List<?>) raw.get("items")) {
                if (o instanceof Map) {
                    items.add(toSummary(castMap(o)));
                }
            }
        }
        return new ItemsPage(
                items,
                toStringList(raw.get("folders")),
                asString(raw.get("next_page")),
                Boolean.TRUE.equals(raw.get("has_next")));
    }

    /**
     * Same as {@link V2Api#getCertificateValue}, but unknown response fields are ignored. The returned model has
     * the same properties as before, so callers keep seeing the same keys.
     */
    public static GetCertificateValueOutput getCertificateValue(V2Api api, GetCertificateValue body)
            throws ApiException {
        Map<String, Object> raw = execute(api, api.getCertificateValueCall(body, null));
        if (raw == null) {
            return new GetCertificateValueOutput();
        }
        return PLAIN_GSON.fromJson(PLAIN_GSON.toJsonTree(raw), GetCertificateValueOutput.class);
    }

    /** @return the token of the {@code auth} response (may be {@code null}); other response fields are ignored. */
    public static String authToken(V2Api api, Auth auth) throws ApiException {
        Map<String, Object> raw = execute(api, api.authCall(auth, null));
        return raw == null ? null : asString(raw.get("token"));
    }

    /** @return the {@code data} field of the {@code get-ssh-certificate} response (may be {@code null}). */
    public static String getSSHCertificateData(V2Api api, GetSSHCertificate body) throws ApiException {
        Map<String, Object> raw = execute(api, api.getSSHCertificateCall(body, null));
        return raw == null ? null : asString(raw.get("data"));
    }

    /** @return the {@code data} field of the {@code get-pki-certificate} response (may be {@code null}). */
    public static String getPKICertificateData(V2Api api, GetPKICertificate body) throws ApiException {
        Map<String, Object> raw = execute(api, api.getPKICertificateCall(body, null));
        return raw == null ? null : asString(raw.get("data"));
    }

    private static Map<String, Object> execute(V2Api api, Call call) throws ApiException {
        try {
            ApiResponse<Map<String, Object>> response = api.getApiClient().execute(call, MAP_TYPE);
            return response == null ? null : response.getData();
        } catch (RuntimeException e) {
            // e.g. a 200 that is not JSON (a proxy or login page): report it like any other API failure
            throw new ApiException("Unexpected response from Akeyless, expected JSON: " + e.getMessage());
        }
    }

    static ItemSummary toSummary(Map<String, Object> raw) {
        return new ItemSummary(
                asString(raw.get("item_name")),
                asString(raw.get("item_type")),
                asString(raw.get("item_sub_type")),
                toStringList(raw.get("item_tags")));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return (Map<String, Object>) o;
    }

    private static String asString(Object o) {
        return o == null ? null : o.toString();
    }

    private static List<String> toStringList(Object o) {
        if (!(o instanceof List)) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        for (Object e : (List<?>) o) {
            if (e != null) {
                out.add(e.toString());
            }
        }
        return out;
    }
}
