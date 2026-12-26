package studio.otherstuff.ambulando.app.web;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;

/** One instance per active document. Dispatch off the UI thread, never expose as JavascriptInterface. */
final class QuickDataBridge {
    /** One document and actor per instance. Online writes require a server receipt.
     * Ownership and revision checks must also be enforced by the backing store. */
    interface Store {
        JSONObject get(String key) throws Exception;
        JSONArray list(String collection) throws Exception;
        JSONObject set(String key, Object value, long expectedVersion) throws Exception;
        JSONObject add(String collection, JSONObject data) throws Exception;
        JSONObject response(String collection, String id) throws Exception;
        JSONObject changeOwn(String collection, String id, long version, JSONObject patchOrNull) throws Exception;
    }

    static final class Conflict extends Exception {}
    private final Store store;
    private final String actor;

    QuickDataBridge(Store store, String actor) {
        if (actor == null || actor.trim().isEmpty()) throw new IllegalArgumentException();
        this.store = store;
        this.actor = actor;
    }

    private static String name(JSONObject req, String key) throws Exception {
        Object value = req.get(key);
        if (!(value instanceof String) || !value.toString().matches("[a-zA-Z0-9_.:-]{1,128}"))
            throw new IllegalArgumentException();
        return (String)value;
    }

    private static long number(JSONObject req, String key, long minimum) throws Exception {
        Object value = req.get(key);
        if (!(value instanceof Integer || value instanceof Long)) throw new IllegalArgumentException();
        long n = ((Number)value).longValue();
        if (n < minimum || n > 9007199254740991L) throw new IllegalArgumentException();
        return n;
    }

    private static void fields(JSONObject req, String... allowed) {
        Set<String> keys = new HashSet<>(Arrays.asList(allowed));
        keys.add("seq");
        keys.add("op");
        for (Iterator<String> it = req.keys(); it.hasNext(); )
            if (!keys.contains(it.next())) throw new IllegalArgumentException();
    }

    private Object execute(JSONObject req) throws Exception {
        String op = name(req, "op");
        switch (op) {
            case "get":
                fields(req, "key");
                return store.get(name(req, "key"));
            case "set":
                fields(req, "key", "version", "data");
                return store.set(name(req, "key"), req.get("data"), number(req, "version", 0));
            case "list":
                fields(req, "collection");
                return store.list(req.has("collection") ? name(req, "collection") : null);
            case "add":
                fields(req, "collection", "data");
                return store.add(name(req, "collection"), req.getJSONObject("data"));
            case "update":
            case "delete":
                boolean update = op.equals("update");
                if (update) fields(req, "collection", "id", "version", "data");
                else fields(req, "collection", "id", "version");
                String collection = name(req, "collection");
                String id = name(req, "id");
                long version = number(req, "version", 1);
                JSONObject row = store.response(collection, id);
                if (row == null || !actor.equals(row.get("createdBy")) || !id.equals(row.get("id")))
                    throw new SecurityException();
                if (number(row, "version", 1) != version) throw new Conflict();
                return store.changeOwn(collection, id, version, update ? req.getJSONObject("data") : null);
            default: throw new IllegalArgumentException();
        }
    }

    String handle(String body) {
        long seq = 0;
        try {
            if (body.length() > 65536) throw new IllegalArgumentException();
            JSONObject req = new JSONObject(body);
            seq = number(req, "seq", 1);
            Object result = execute(req);
            return new JSONObject().put("seq", seq)
                    .put("result", result == null ? JSONObject.NULL : result).toString();
        } catch (Conflict e) {
            return "{\"seq\":" + seq + ",\"error\":\"conflict\"}";
        } catch (Exception | StackOverflowError e) {
            return "{\"seq\":" + seq + ",\"error\":\"Quick Data request rejected\"}";
        }
    }
}
