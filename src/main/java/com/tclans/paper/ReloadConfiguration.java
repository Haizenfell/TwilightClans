package com.tclans.paper;

import com.tclans.TwilightClans;
import com.tclans.domain.Clan;
import com.tclans.domain.ClanPermission;
import com.tclans.domain.ClanSettings;
import com.tclans.integration.ClaimBoundaryStyles;
import com.tclans.sync.NetworkSync;
import com.twilight.claims.api.BoundaryStyle;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** Candidate-only loading and validation. No live objects are changed by these methods. */
public final class ReloadConfiguration {
    private static final List<String> RESTART_PREFIXES = List.of(
            "database.", "redis.", "workers.", "cache.", "integrations.huskhomes.");
    private static final Set<String> RESTART_KEYS = Set.of(
            "sync.reconcile-seconds", "sync.presence-lifetime-seconds");

    private ReloadConfiguration() {}

    /** Unlike loadConfiguration, load propagates malformed YAML instead of logging and accepting it. */
    public static YamlConfiguration load(TwilightClans plugin) throws IOException, InvalidConfigurationException {
        YamlConfiguration candidate = new YamlConfiguration();
        String yaml=Files.readString(plugin.getDataFolder().toPath().resolve("config.yml"),StandardCharsets.UTF_8);
        candidate.loadFromString(yaml);
        preserveDisabledMessages(candidate,yaml);
        YamlConfiguration defaults = new YamlConfiguration();
        try (InputStream resource = plugin.getResource("config.yml")) {
            if (resource == null) throw new IOException("Bundled config.yml is missing");
            try (var input = new InputStreamReader(resource, StandardCharsets.UTF_8)) {
                defaults.load(input);
            }
        }
        // Existing config files override bundled messages. Update only their stock shield in memory.
        ConfigurationSection messages = candidate.getConfigurationSection("messages");
        if (messages != null) {
            for (var entry : messages.getValues(false).entrySet()) {
                if (entry.getValue() instanceof String template) {
                    String path = "messages." + entry.getKey();
                    String updated = Texts.updateLegacyShield(template, defaults.getString(path));
                    if (!template.equals(updated)) candidate.set(path, updated);
                }
            }
        }
        // An explicit role collection is complete, as at initial startup. Do not resurrect deleted templates.
        if (candidate.isConfigurationSection("roles")) defaults.set("roles", null);
        candidate.setDefaults(defaults);
        candidate.options().copyDefaults(true);
        return candidate;
    }

    /** Bukkit drops null map values; retain explicit message opt-outs before applying bundled defaults. */
    private static void preserveDisabledMessages(YamlConfiguration candidate,String yaml) {
        // SafeConstructor retains nulls/merges without constructing arbitrary tagged application objects.
        Object document=new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
        if(!(document instanceof Map<?,?> root)||!(root.get("messages") instanceof Map<?,?> messages))return;
        for(var message:messages.entrySet()){
            if(!(message.getKey() instanceof String name))continue;
            String path="messages."+name;
            if(message.getValue()==null){
                if(name.equals("errors")||name.equals("confirmation-seconds")||name.equals("input-seconds"))throw invalid(path);
                candidate.set(path,name.equals("help")?List.of():"");
            }else if(name.equals("errors")&&message.getValue() instanceof Map<?,?> errors){
                for(var error:errors.entrySet())
                    if(error.getKey() instanceof String code&&error.getValue()==null)candidate.set(path+"."+code,"");
            }
        }
    }

    /** Extracts the immutable domain settings used by one service generation. */
    public static ClanSettings settings(FileConfiguration config) {
        ConfigurationSection game = section(config, "game");
        Map<String, String> values = new HashMap<>();
        game.getValues(false).forEach((key, value) -> values.put(key, String.valueOf(value)));
        ConfigurationSection templates = section(config, "roles");
        List<Clan.Role> roles = new ArrayList<>();
        if (templates.getKeys(false).size() > 64) throw invalid("roles");
        for (String id : templates.getKeys(false)) {
            String path = "roles." + id;
            ConfigurationSection role = section(config, path);
            if (!id.matches("[a-z0-9_-]{1,32}")) throw invalid(path);
            String name = string(config, path + ".name", false);
            if (name.length() > 32) throw invalid(path + ".name");
            int priority = integer(config, path + ".priority", -100000, 100000);
            Set<ClanPermission> permissions = EnumSet.noneOf(ClanPermission.class);
            for (String permission : strings(config, path + ".permissions", false)) {
                if (permission.equals("*")) permissions.addAll(EnumSet.allOf(ClanPermission.class));
                else {
                    try { permissions.add(ClanPermission.valueOf(permission)); }
                    catch (IllegalArgumentException failure) { throw invalid(path + ".permissions"); }
                }
            }
            roles.add(new Clan.Role(id, name, priority, permissions, id.equals("owner")));
        }
        Clan.Role owner = roles.stream().filter(Clan.Role::owner).findFirst().orElseThrow(() -> invalid("roles.owner"));
        if (roles.stream().anyMatch(role -> !role.owner() && role.priority() >= owner.priority())) throw invalid("roles");
        try { return new ClanSettings(values, roles); }
        catch (RuntimeException failure) { throw invalid("game / roles"); }
    }

    /** Invoke on Paper's main thread because block-state validation uses Bukkit's registry. */
    public static BoundaryStyle validate(TwilightClans plugin, FileConfiguration candidate) {
        for (String path : List.of("debug", "database", "workers", "cache", "redis", "sync", "game", "roles",
                "harvest", "pvp", "integrations", "integrations.claims", "integrations.claims.boundaries",
                "integrations.claims.world-whitelist", "integrations.huskhomes", "integrations.playerpoints",
                "messages", "messages.errors")) section(candidate, path);
        String requestedId = string(candidate, "server-id", true).strip();
        if (requestedId.length() > 128 || requestedId.indexOf('\n') >= 0 || requestedId.indexOf('\r') >= 0) throw invalid("server-id");
        if (candidate.contains("server-name")) {
            if (string(candidate, "server-name", false).length() > 128) throw invalid("server-name");
        }
        for (String path : List.of("debug.enabled", "pvp.fail-closed", "integrations.claims.enabled",
                "integrations.claims.world-whitelist.enabled", "integrations.huskhomes.enabled",
                "integrations.huskhomes.require-cross-server", "integrations.playerpoints.enabled")) bool(candidate, path);
        if (candidate.contains("game.area-purchase-enabled")) bool(candidate, "game.area-purchase-enabled");
        if (!string(candidate, "database.url", false).startsWith("jdbc:mariadb:")) throw invalid("database.url");
        string(candidate, "database.username", false);
        string(candidate, "database.password", true);
        for (String path : List.of("database.pool-size", "workers.threads", "workers.queue-capacity", "cache.max-clans"))
            integer(candidate, path, 1, Integer.MAX_VALUE);
        string(candidate, "redis.uri", false);
        string(candidate, "redis.stream", false);
        int heartbeat = integer(candidate, "redis.heartbeat-seconds", 1, Integer.MAX_VALUE);
        int stale = integer(candidate, "redis.stale-seconds", 1, Integer.MAX_VALUE);
        int retention = integer(candidate, "redis.retention-days", 1, Integer.MAX_VALUE);
        int batch = integer(candidate, "redis.batch-size", 1, 512);
        long entries = number(candidate, "redis.max-stream-entries", 1000, Long.MAX_VALUE);
        int socketTimeout = integer(candidate, "redis.socket-timeout-millis", 6000, 30000);
        int reconcile = integer(candidate, "sync.reconcile-seconds", 10, Integer.MAX_VALUE);
        try {
            new NetworkSync.Config(candidate.getString("redis.uri"), candidate.getString("redis.stream"), plugin.nodeId(),
                    Duration.ofSeconds(heartbeat), Duration.ofSeconds(stale), Duration.ofSeconds(reconcile),
                    Duration.ofDays(retention), batch, entries, socketTimeout);
        } catch (RuntimeException failure) { throw invalid("redis / sync.reconcile-seconds"); }
        for (String path : List.of("sync.presence-seconds", "sync.harvest-flush-seconds", "sync.inactivity-check-seconds"))
            integer(candidate, path, 1, Integer.MAX_VALUE);
        integer(candidate, "sync.presence-lifetime-seconds", 10, 300);
        number(candidate, "sync.claim-recovery-seconds", 1, Long.MAX_VALUE / 20);
        for (String path : List.of("game.max-members", "game.name-length", "game.tag-length", "game.creation-cost", "game.tag-cost", "game.area-price"))
            integer(candidate, path, 1, Integer.MAX_VALUE);
        for (String path : List.of("game.base-area", "game.area-increment", "game.invite-seconds", "game.inactive-days", "game.antifarm-reset-hours"))
            number(candidate, path, 1, Long.MAX_VALUE);
        number(candidate, "game.invite-cooldown-seconds", 0, Long.MAX_VALUE);
        for (String path : List.of("game.starting-xp", "game.pvp-xp", "game.harvest-xp")) {
            Object value = candidate.get(path);
            if (!(value instanceof String) && !(value instanceof Number)) throw invalid(path);
        }
        string(candidate, "game.antifarm-minutes", false);
        settings(candidate); // Also checks XP precision, capacity, cooldowns and arithmetic overflow.
        for (String path : List.of("harvest.worlds", "pvp.worlds", "integrations.claims.world-whitelist.worlds")) strings(candidate, path, false);
        for (String name : strings(candidate, "harvest.crops", false)) {
            try {
                Material material = Material.valueOf(name);
                if (!material.isBlock() || material.isAir()) throw invalid("harvest.crops");
            } catch (IllegalArgumentException failure) { throw invalid("harvest.crops"); }
        }
        integer(candidate, "integrations.claims.default-radius", 0, 29_999_983);
        for (String key : List.of("corner", "edge", "selected-corner", "error-corner", "error-edge"))
            string(candidate, "integrations.claims.boundaries." + key, false);
        ConfigurationSection messages = section(candidate, "messages");
        for (String key : messages.getKeys(false)) {
            String path = "messages." + key;
            if (key.equals("help")) strings(candidate, path, true);
            else if (key.equals("confirmation-seconds") || key.equals("input-seconds")) integer(candidate, path, 1, 300);
            else if (key.equals("errors")) {
                ConfigurationSection errors = section(candidate, path);
                for (String code : errors.getKeys(false)) string(candidate, path + "." + code, true);
            } else string(candidate, path, true);
        }
        BoundaryStyle style;
        try { style = ClaimBoundaryStyles.fromConfig(candidate.getConfigurationSection("integrations.claims.boundaries")); }
        catch (RuntimeException failure) { throw invalid("integrations.claims.boundaries"); }
        Set<String> changed = new TreeSet<>();
        if (!requestedId.isEmpty() && !requestedId.equals(plugin.nodeId())) changed.add("server-id");
        ConfigurationSection active = plugin.getConfig();
        Set<String> keys = new LinkedHashSet<>(active.getKeys(true));
        keys.addAll(candidate.getKeys(true));
        for (String path : keys) {
            if (active.isConfigurationSection(path) || candidate.isConfigurationSection(path)) continue;
            if ((RESTART_KEYS.contains(path) || RESTART_PREFIXES.stream().anyMatch(path::startsWith))
                    && !Objects.equals(active.get(path), candidate.get(path))) changed.add(path);
        }
        if (!changed.isEmpty()) throw new RestartRequiredException(List.copyOf(changed));
        return style;
    }

    public static final class RestartRequiredException extends IllegalArgumentException {
        private final List<String> keys;
        public RestartRequiredException(List<String> keys) {
            super("Restart required for: " + String.join(", ", keys));
            this.keys = List.copyOf(keys);
        }
        public List<String> keys() { return keys; }
    }

    private static ConfigurationSection section(ConfigurationSection config, String path) {
        ConfigurationSection section = config.getConfigurationSection(path);
        if (section == null) throw invalid(path);
        return section;
    }
    private static String string(ConfigurationSection config, String path, boolean emptyAllowed) {
        Object value = config.get(path);
        if (!(value instanceof String text) || !emptyAllowed && text.isBlank()) throw invalid(path);
        return text;
    }
    private static void bool(ConfigurationSection config, String path) {
        if (!(config.get(path) instanceof Boolean)) throw invalid(path);
    }
    private static List<String> strings(ConfigurationSection config, String path, boolean emptyEntriesAllowed) {
        Object value = config.get(path);
        if (!(value instanceof List<?> list)) throw invalid(path);
        List<String> values = new ArrayList<>();
        for (Object entry : list) {
            if (!(entry instanceof String text) || !emptyEntriesAllowed && text.isBlank()) throw invalid(path);
            values.add(text);
        }
        return List.copyOf(values);
    }
    private static int integer(ConfigurationSection config, String path, int minimum, int maximum) {
        return (int) number(config, path, minimum, maximum);
    }
    private static long number(ConfigurationSection config, String path, long minimum, long maximum) {
        Object value = config.get(path);
        long result;
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) result = ((Number) value).longValue();
        else if (value instanceof BigInteger big && big.bitLength() < 64) result = big.longValue();
        else throw invalid(path);
        if (result < minimum || result > maximum) throw invalid(path);
        return result;
    }
    private static IllegalArgumentException invalid(String path) {
        return new IllegalArgumentException("Invalid configuration at " + path);
    }
}
