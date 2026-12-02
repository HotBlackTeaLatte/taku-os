package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Manages incremental registration and removal of the built-in "taku-credits" Magpie fallback
 * provider without overwriting existing BYOK providers, ChatGPT subscriptions, or scene bindings.
 */
final class TakuCreditsCatalog {
    static final String PROVIDER_ID = "taku-credits";
    static final String PROVIDER_NAME = "Taku Credits";
    static final String RELAY_CHAT_URL = "http://127.0.0.1:3426/openai/v1";
    static final String RELAY_ANTHROPIC_URL = "http://127.0.0.1:3426/claude";
    static final String RELAY_DECIDE_URL = "http://127.0.0.1:3426/decide";

    static final Set<String> LEGACY_RESPONSES_AND_CHAT_MODELS = unmodifiableSet(
            "gpt-5.5",
            "gpt-5.6-luna",
            "gpt-5.6-terra",
            "gpt-5.6-sol",
            "glm-5.2");

    static final Set<String> LEGACY_CHAT_ONLY_MODELS = unmodifiableSet(
            "glm-5.3",
            "deepseek/deepseek-v4-pro",
            "deepseek/deepseek-v4-flash",
            "moonshotai/kimi-k2.7-code");

    static final Set<String> LEGACY_CHAT_AND_MESSAGES_MODELS = unmodifiableSet(
            "claude-opus-4-8",
            "claude-opus-4-7",
            "claude-opus-4-6",
            "claude-sonnet-4-6",
            "claude-opus-4-5",
            "claude-sonnet-4-5",
            "claude-haiku-4-5-20251001");

    static final Set<String> ALL_LEGACY_ALLOWED_MODELS = buildAllAllowed();

    private TakuCreditsCatalog() {}

    static boolean isLegacyAllowedModel(String modelId) {
        return modelId != null && ALL_LEGACY_ALLOWED_MODELS.contains(modelId);
    }

    static boolean supportsResponsesProtocol(String modelId) {
        return modelId != null && LEGACY_RESPONSES_AND_CHAT_MODELS.contains(modelId);
    }

    static boolean supportsMessagesProtocol(String modelId) {
        return modelId != null
                && ("glm-5.2".equals(modelId) || LEGACY_CHAT_AND_MESSAGES_MODELS.contains(modelId));
    }

    /**
     * Adds or replaces taku-credits in the unified configuration and its relay token in the
     * credential file. Runs under the MagpieSettings lock with MagpieSettings' own migration, file
     * and projection code, so it never races a BYOK or Jev write and never invents a bare
     * configuration in front of an unmigrated install. Settings is authoritative: once the
     * configuration is written, a failed projection is retried by MagpieSettings, not undone.
     */
    static void registerProvider(
            SystemAiSettings.Store store,
            File source,
            File secretFile,
            String relayToken) throws Exception {
        if (relayToken == null || relayToken.trim().isEmpty()) {
            throw new IllegalArgumentException("Relay token must not be blank");
        }
        synchronized (MagpieSettings.class) {
            MagpieSettings.migrate(store, source, secretFile);
            String snapshot = store.get(SystemAiSettings.CONFIG);
            if (snapshot == null) throw new IOException("missing unified configuration");
            JSONObject config = new JSONObject(snapshot);
            JSONArray providers = optArray(config, "providers");
            JSONObject models = optObject(config, "models");

            // Preserve unrelated BYOK providers and write relay token only to taku-credentials.json.
            JSONArray updatedProviders = new JSONArray();
            for (int i = 0; i < providers.length(); i++) {
                JSONObject existing = providers.getJSONObject(i);
                if (!PROVIDER_ID.equals(existing.optString("id"))) {
                    updatedProviders.put(existing);
                }
            }
            updatedProviders.put(buildPublicProviderMetadata());

            JSONArray modelArray = new JSONArray();
            for (String modelId : ALL_LEGACY_ALLOWED_MODELS) {
                modelArray.put(modelId);
            }
            models.put(PROVIDER_ID, modelArray);

            // Credentials before the reference that names them, as MagpieSettings.migrate does.
            JSONObject secrets = MagpieSettings.file(secretFile);
            secrets.put(PROVIDER_ID, new JSONObject().put("key", relayToken.trim()));
            MagpieSettings.save(secretFile, secrets);

            config.put("providers", updatedProviders)
                    .put("models", models)
                    .put("updated_at", System.currentTimeMillis())
                    .put("updated_by", "taku");
            if (!snapshot.equals(store.get(SystemAiSettings.CONFIG))) {
                throw new IOException("configuration changed during Taku Credits update");
            }
            store.put(SystemAiSettings.CONFIG, config.toString());
            project(store, source, secretFile);
        }
    }

    static void unregisterProvider(
            SystemAiSettings.Store store,
            File source,
            File secretFile) throws Exception {
        synchronized (MagpieSettings.class) {
            String snapshot = store.get(SystemAiSettings.CONFIG);
            if (snapshot == null || snapshot.trim().isEmpty()) {
                removeSecretEntry(secretFile);
                return;
            }
            JSONObject config = new JSONObject(snapshot);
            JSONArray providers = optArray(config, "providers");
            JSONArray updatedProviders = new JSONArray();
            boolean changed = false;
            for (int i = 0; i < providers.length(); i++) {
                JSONObject existing = providers.getJSONObject(i);
                if (PROVIDER_ID.equals(existing.optString("id"))) {
                    changed = true;
                } else {
                    updatedProviders.put(existing);
                }
            }
            JSONObject models = optObject(config, "models");
            if (models.has(PROVIDER_ID)) {
                models.remove(PROVIDER_ID);
                changed = true;
            }
            if (changed) {
                // The reference goes before its credential, so a projection never misses it.
                config.put("providers", updatedProviders)
                        .put("models", models)
                        .put("updated_at", System.currentTimeMillis())
                        .put("updated_by", "taku");
                store.put(SystemAiSettings.CONFIG, config.toString());
            }
            boolean secretRemoved = removeSecretEntry(secretFile);
            if (changed || secretRemoved) project(store, source, secretFile);
        }
    }

    /** True when a taku-credits relay credential survived a broker restart. */
    static boolean isPersisted(File secretFile) throws Exception {
        synchronized (MagpieSettings.class) {
            return MagpieSettings.file(secretFile).has(PROVIDER_ID);
        }
    }

    private static void project(SystemAiSettings.Store store, File source, File secretFile) {
        try {
            MagpieSettings.sync(store, source, secretFile);
        } catch (Exception retry) {
            System.err.println("Taku Credits projection: " + retry.getMessage());
            if (MagpieSettings.handler != null) MagpieSettings.schedule();
        }
    }

    private static JSONObject buildPublicProviderMetadata() throws Exception {
        return new JSONObject()
                .put("id", PROVIDER_ID)
                .put("name", PROVIDER_NAME)
                .put("chat", RELAY_CHAT_URL)
                .put("anthropic", RELAY_ANTHROPIC_URL)
                .put("decide", RELAY_DECIDE_URL)
                .put("credentialRef", PROVIDER_ID);
    }

    private static boolean removeSecretEntry(File secretFile) throws Exception {
        if (!secretFile.exists()) return false;
        JSONObject secrets = MagpieSettings.file(secretFile);
        if (!secrets.has(PROVIDER_ID)) return false;
        secrets.remove(PROVIDER_ID);
        MagpieSettings.save(secretFile, secrets);
        return true;
    }

    private static JSONArray optArray(JSONObject obj, String key) {
        JSONArray value = obj.optJSONArray(key);
        return value != null ? value : new JSONArray();
    }

    private static JSONObject optObject(JSONObject obj, String key) {
        JSONObject value = obj.optJSONObject(key);
        return value != null ? value : new JSONObject();
    }

    private static Set<String> unmodifiableSet(String... values) {
        Set<String> set = new LinkedHashSet<>();
        Collections.addAll(set, values);
        return Collections.unmodifiableSet(set);
    }

    private static Set<String> buildAllAllowed() {
        Set<String> all = new LinkedHashSet<>();
        all.addAll(LEGACY_RESPONSES_AND_CHAT_MODELS);
        all.addAll(LEGACY_CHAT_ONLY_MODELS);
        all.addAll(LEGACY_CHAT_AND_MESSAGES_MODELS);
        return Collections.unmodifiableSet(all);
    }
}
