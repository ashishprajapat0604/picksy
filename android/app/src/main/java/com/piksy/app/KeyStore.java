package com.piksy.app;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

/** Provider keys are encrypted with a non-exportable Android Keystore key. */
final class KeyStore {
    private static final String ALIAS = "piksy.provider";
    private static final String[] PROVIDERS = {
            "GEMINI_API_KEY", "DEEPGRAM_API_KEY", "GROQ_API_KEY", "OPENROUTER_API_KEY"
    };
    private static SecretKey key() throws Exception {
        java.security.KeyStore store = java.security.KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(ALIAS)) {
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
            generator.generateKey();
        }
        return (SecretKey) store.getKey(ALIAS, null);
    }
    static synchronized void save(Context context, String value) throws Exception {
        updateAll(context, new JSONObject().put("GROQ_API_KEY", value).toString());
    }
    /** Patch known providers; omitted providers are preserved and an empty value clears one key. */
    static synchronized void updateAll(Context context, String values) throws Exception {
        JSONObject patch = new JSONObject(values);
        JSONObject merged = new JSONObject(readAll(context));
        for (String provider : PROVIDERS) {
            if (patch.has(provider)) merged.put(provider, patch.optString(provider, "").trim());
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        boolean saved = context.getSharedPreferences("keys", 0).edit()
                .putString("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                .putString("key", Base64.encodeToString(cipher.doFinal(merged.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)), Base64.NO_WRAP))
                .commit();
        if (!saved) throw new java.io.IOException("Could not save provider keys.");
    }
    static synchronized String read(Context context) throws Exception {
        return new JSONObject(readAll(context)).optString("GROQ_API_KEY", "");
    }
    static synchronized String readAll(Context context) throws Exception {
        android.content.SharedPreferences prefs = context.getSharedPreferences("keys", 0);
        String encrypted = prefs.getString("key", "");
        JSONObject values = new JSONObject();
        for (String provider : PROVIDERS) values.put(provider, "");
        if (encrypted.isEmpty()) return values.toString();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128,
                Base64.decode(prefs.getString("iv", ""), Base64.NO_WRAP)));
        String plaintext = new String(cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)), java.nio.charset.StandardCharsets.UTF_8);
        // Migrate the first Android version's single Groq secret without losing it.
        if (!plaintext.startsWith("{")) values.put("GROQ_API_KEY", plaintext);
        else {
            JSONObject stored = new JSONObject(plaintext);
            for (String provider : PROVIDERS) values.put(provider, stored.optString(provider, ""));
        }
        return values.toString();
    }
}
