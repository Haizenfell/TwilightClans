package com.tclans.integration;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.twilight.claims.api.BoundaryStyle;
import org.bukkit.configuration.ConfigurationSection;

import java.util.Map;

/** Server-configured block states shared with TwilightClaims. */
public final class ClaimBoundaryStyles {
    public static final String KEY = "claim.boundary-style";
    private static final Gson JSON = new Gson();
    private ClaimBoundaryStyles() {}

    public static BoundaryStyle fromConfig(ConfigurationSection section) {
        String corner = block(section, "corner", "SHROOMLIGHT");
        String edge = block(section, "edge", "CINNABAR");
        return new BoundaryStyle(corner, edge,
                block(section, "selected-corner", corner),
                block(section, "error-corner", corner),
                block(section, "error-edge", edge));
    }

    public static String metadata(BoundaryStyle style) { return JSON.toJson(style); }

    public static BoundaryStyle fromMetadata(Map<String,String> metadata) {
        String encoded = metadata.get(KEY);
        if (encoded == null) return null; // Existing regions keep TClaim's default until style is explicitly stored.
        if (encoded.length() > 2048) throw new IllegalArgumentException("Claim boundary style is oversized");
        JsonObject object = JsonParser.parseString(encoded).getAsJsonObject();
        String corner = block(object, "corner", null);
        String edge = block(object, "edge", null);
        return new BoundaryStyle(corner, edge, block(object, "selectedCorner", corner),
                block(object, "errorCorner", corner), block(object, "errorEdge", edge));
    }

    private static String block(ConfigurationSection section, String key, String fallback) {
        String value = section == null ? fallback : section.getString(key, fallback);
        try {
            return BoundaryStyle.blockData(value);
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Invalid claim boundary block at " + key + ": " + value, failure);
        }
    }
    private static String block(JsonObject object, String key, String fallback) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : fallback;
    }
}
