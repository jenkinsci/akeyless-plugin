package io.jenkins.plugins.akeyless;

import com.google.gson.reflect.TypeToken;
import io.akeyless.client.ApiException;
import io.akeyless.client.ApiResponse;
import io.akeyless.client.api.V2Api;
import io.akeyless.client.model.DescribeItem;
import io.akeyless.client.model.ListItems;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import okhttp3.Call;

/**
 * {@code describe-item} and {@code list-items} calls that tolerate unknown response fields.
 *
 * <p>The generated {@code akeyless-java} models validate responses strictly: any field the SDK does not know
 * (for example a new field in {@code item_general_info}) makes deserialization fail with
 * {@code IllegalArgumentException: The field ... is not defined in the ItemGeneralInfo properties}. Every new
 * backend field would therefore break the plugin until the SDK is bumped and the plugin released.
 *
 * <p>The plugin only needs a handful of top level item attributes, so these calls read the response as a generic
 * JSON map and extract just those.
 */
public final class LenientItems {

    private static final Type MAP_TYPE = new TypeToken<Map<String, Object>>() {}.getType();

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

    private static Map<String, Object> execute(V2Api api, Call call) throws ApiException {
        ApiResponse<Map<String, Object>> response = api.getApiClient().execute(call, MAP_TYPE);
        return response == null ? null : response.getData();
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
