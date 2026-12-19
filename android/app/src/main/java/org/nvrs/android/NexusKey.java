package org.nvrs.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.TextView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.ProviderException;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Shared by Settings and first-time Nexus downloads. Never prefill a saved secret. */
final class NexusKey extends LinearLayout {
    private final EditText input;
    private final TextView account, status;

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("nexus", Context.MODE_PRIVATE);
    }

    private static final String ALIAS = "nvrs.nexus.v1";
    private static final String ENCRYPTED = "apiKeyGcmV1";
    private static final String LEGACY = "apiKey";
    private static final String CIPHER = "AES/GCM/NoPadding";

    private static SecretKey storageKey(boolean create) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey key = (SecretKey) store.getKey(ALIAS, null);
        if (key != null || !create) return key;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return generator.generateKey();
    }

    private static void encrypt(SharedPreferences prefs, String value) throws GeneralSecurityException, IOException {
        Cipher cipher = Cipher.getInstance(CIPHER);
        cipher.init(Cipher.ENCRYPT_MODE, storageKey(true)); // Keystore generates a fresh IV per write.
        byte[] sealed = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
        Base64.Encoder encoder = Base64.getEncoder();
        String record = encoder.encodeToString(cipher.getIV()) + ":" + encoder.encodeToString(sealed);
        prefs.edit().putString(ENCRYPTED, record).remove(LEGACY).apply();
    }

    static String saved(Context context) {
        SharedPreferences prefs = prefs(context);
        String record = prefs.getString(ENCRYPTED, null);
        try {
            if (record == null) {
                String legacy = prefs.getString(LEGACY, "");
                if (!valid(legacy)) return "";
                encrypt(prefs, legacy);
                return legacy;
            }
            String[] parts = record.split(":", 2);
            if (parts.length != 2) return "";
            SecretKey key = storageKey(false);
            if (key == null) return "";
            Base64.Decoder decoder = Base64.getDecoder();
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, decoder.decode(parts[0])));
            String value = new String(cipher.doFinal(decoder.decode(parts[1])), StandardCharsets.UTF_8);
            return valid(value) ? value : "";
        } catch (GeneralSecurityException | IOException | ProviderException | IllegalArgumentException e) {
            // Never use unauthenticated data or fall back to plaintext.
            return "";
        }
    }

    boolean hasStoredKey() {
        boolean readable = !saved(getContext()).isEmpty();
        status.setText(readable ? "✓ Saved" : "Key unreadable");
        // Keep Forget available even if migration failed or the Keystore key was lost.
        SharedPreferences prefs = prefs(getContext());
        return readable || prefs.contains(ENCRYPTED) || prefs.contains(LEGACY);
    }

    static void forget(Context context) {
        prefs(context).edit().remove(ENCRYPTED).remove(LEGACY).apply();
    }

    private static boolean valid(String value) { return value.matches("[!-~]{1,2048}"); }

    NexusKey(Activity activity) {
        super(activity);
        setOrientation(VERTICAL);
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        addView(header, new LayoutParams(-1, -2));
        TextView title = new TextView(activity);
        title.setText("Personal API key");
        title.setTextSize(Page.LABEL_SP);
        title.setTextColor(Page.AMBER_BODY);
        header.addView(title, new LayoutParams(0, -2, 1));
        status = new TextView(activity);
        status.setTextSize(Page.LABEL_SP);
        status.setTextColor(Page.AMBER_BRIGHT);
        status.setText("✓ Saved");
        status.setVisibility(GONE);
        header.addView(status);
        account = new TextView(activity);
        account.setText("Get key ↗");
        account.setContentDescription("Get personal API key on Nexus Mods");
        account.setTextSize(Page.LABEL_SP);
        account.setTextColor(Page.AMBER);
        account.setGravity(Gravity.CENTER_VERTICAL);
        account.setMinHeight(Page.dp(activity, 48));
        account.setPadding(Page.dp(activity, 12), 0, 0, 0);
        account.setFocusable(true);
        account.setOnClickListener(v -> {
            try {
                activity.startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://www.nexusmods.com/users/myaccount?tab=api")));
            } catch (android.content.ActivityNotFoundException e) {
                Toast.makeText(activity, "Open Nexus Mods → Account → API Keys in a browser.", Toast.LENGTH_LONG).show();
            }
        });
        header.addView(account);
        input = new EditText(activity);
        input.setHint("Paste your API key");
        input.setTextSize(Page.INPUT_SP);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setSaveEnabled(false);
        Page.styleInput(activity, input);
        addView(input, new LayoutParams(-1, -2));
    }

    void setEditing(boolean editing, boolean hasKey) {
        status.setVisibility(!editing && hasKey ? VISIBLE : GONE);
        account.setVisibility(editing ? VISIBLE : GONE);
        if (editing) {
            input.setVisibility(VISIBLE);
            input.requestFocus();
        } else {
            if (input.hasFocus()) {
                InputMethodManager keyboard = getContext().getSystemService(InputMethodManager.class);
                if (keyboard != null) keyboard.hideSoftInputFromWindow(input.getWindowToken(), 0);
                input.clearFocus();
            }
            input.setError(null);
            input.setText("");
            input.setVisibility(GONE);
        }
    }

    String validatedInput() {
        String value = input.getText().toString().trim();
        if (!valid(value)) {
            input.setError("Paste your Nexus API key.");
            return null;
        }
        return value;
    }

    /** Returns null on invalid input or encryption failure, leaving the previous key untouched. */
    String save() {
        String value = validatedInput();
        if (value == null) return null;
        try {
            encrypt(prefs(getContext()), value);
            return value;
        } catch (GeneralSecurityException | IOException | ProviderException | IllegalArgumentException e) {
            input.setError("Could not encrypt the Nexus key. Try again.");
            return null;
        }
    }
}
